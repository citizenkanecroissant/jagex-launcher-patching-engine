package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;

/**
 * Makes the new launcher, with the plugins in it, while the old one still shows its update screen. The launcher has just
 * downloaded all pieces of the new version then; see {@link UpdateStep}. Everything is made in a folder of its own, so what is
 * in use does not change. {@link SwapUpdate} puts it in place when the launcher has closed.
 *
 * <p>Without this the launcher closes and shows a small window of its own while it replaces its files, and the player would
 * have to wait for {@link Reapply} there. That is still what happens when anything goes wrong here.
 */
public final class PrepareUpdate {

    /** The launcher waits for us. */
    private static final long MAX_MILLIS = 60_000;

    /**
     * What the launcher tells its own update; see {@code updateEnvironment} in its {@code selfupdate.yaml}. The launcher fills
     * them in itself: when it runs as administrator, our program does not get its environment variables. The dot is for a
     * folder that ends with a backslash, which would be read as part of the quote. The last ones are the arguments that the
     * launcher was started with.
     */
    static final String ARGUMENTS = "\"{env:SU_TARGET_DIR}.\" \"{env:SU_UPDATE_DIR}\" \"{env:SU_METAFILE_PATH}\""
        + " \"{env:SU_REMOTE_DIGEST}\" \"{env:SU_RELAUNCH_EXE}\" {env:SU_RELAUNCH_ARG}";

    /** The {@link #ARGUMENTS}. */
    static final class Update {
        final Path target;
        final Path download;
        final Path metafile;
        final String digest;
        final List<String> start;

        Update(List<String> arguments) {
            if (arguments.size() < 5 || arguments.subList(0, 5).stream().anyMatch(a -> a.length() < 2 || a.contains("{env:"))) {
                throw new IllegalArgumentException("the launcher does not say what it is updating: value "
                    + (arguments.size() < 5 ? arguments.size() : bad(arguments)) + " is missing");
            }
            target = Paths.get(arguments.get(0)).toAbsolutePath().normalize();
            download = Paths.get(arguments.get(1)).toAbsolutePath().normalize();
            metafile = Paths.get(arguments.get(2)).toAbsolutePath().normalize();
            digest = arguments.get(3);
            // The launcher does not fill in what is empty.
            start = arguments.subList(4, arguments.size()).stream().filter(a -> !a.equals("{env:SU_RELAUNCH_ARG}"))
                .collect(Collectors.toList());
        }
    }

    /** Which of the first values is not filled in. Not the values: the last ones can have a login in them. */
    private static int bad(List<String> arguments) {
        int i = 0;
        while (arguments.get(i).length() >= 2 && !arguments.get(i).contains("{env:")) {
            i++;
        }
        return i;
    }

    static final String EXE = "JagexLauncher.exe";
    /** In the launcher's folder, because a file can only be moved in one go on the same disk. */
    static final String FOLDER = "components-next";
    static final String PLAN = "plan.json";
    /** In the folder of the download, which the launcher empties at every start. The launcher closes when this is there. */
    static final String READY = "components-ready";

    private PrepareUpdate() {}

    /** Returns 0 when the launcher can close: {@link SwapUpdate} is then waiting for that. */
    public static int run(List<String> arguments) {
        Thread limit = Reapply.limit("prepare", MAX_MILLIS);
        Path home = ComponentManager.defaultHome();
        Path components = home.resolve("components");
        Reapply.logTo(components, Reapply.LOG, true);
        System.out.println("prepare: " + LocalDateTime.now().withNano(0) + "  engine " + SelfUpdate.currentVersion());
        // The launcher has downloaded its new version.
        UpdateScreen screen = new UpdateScreen(components).settle().launcherState(UpdateScreen.OK);
        screen.show("Adding your plugins to the new launcher...");
        Path next = null;
        try {
            Update update = new Update(arguments);
            Files.deleteIfExists(update.download.resolve(READY));
            next = update.target.resolve(FOLDER);
            SwapUpdate.delete(next);
            prepare(home, components, update, next, screen);
            screen.stayFor(UpdateScreen.RESULT_MILLIS);
            // Stopping now could leave that program behind, while the launcher replaces its files itself. It has its own limit.
            limit.interrupt();
            startSwap(home, update.download, arguments);
            System.out.println("prepare: done");
            return 0;
        } catch (Exception | LinkageError e) {
            System.out.println("prepare: not possible (" + e + "); the launcher replaces its files itself");
            if (next != null) {
                SwapUpdate.delete(next);
            }
            return 1;
        }
    }

    private static void prepare(Path home, Path components, Update update, Path next, UpdateScreen screen)
            throws Exception {
        Path target = update.target;
        Path download = update.download;
        Path metafile = update.metafile;
        byte[] list = Files.readAllBytes(download.resolve("self-update.json"));
        String digest = Bytes.sha256Hex(list);
        if (!digest.equalsIgnoreCase(update.digest)) {
            throw new IOException("self-update.json is not the list of this version");
        }
        Path tried = components.resolve(SwapUpdate.TRIED);
        if (Files.isRegularFile(tried) && Files.readString(tried).equals(digest)) {
            throw new IllegalStateException("it did not work for this version before");
        }
        if (!Files.isWritable(target) || !Files.isWritable(metafile.getParent())) {
            throw new IOException("the launcher's folder is not writable");
        }
        Metafile version = new Metafile(list);
        if (version.file(EXE) == null) {
            throw new IOException("the new version has no " + EXE);
        }
        List<Metafile.Entry> changed = unpack(version, target, download, next.resolve("files"));
        List<String> obsolete = Files.isRegularFile(metafile)
            ? new Metafile(Files.readAllBytes(metafile)).files.stream().filter(f -> version.file(f.name) == null)
                .map(f -> f.name).collect(Collectors.toList())
            : List.of();
        for (String name : obsolete) {
            inside(target, name);
        }
        System.out.println("prepare: version " + version.version + ", " + changed.size() + " new files, " + obsolete.size()
            + " that are not used any more");
        ComponentManager manager = new ComponentManager(home);
        screen.versions(manager.versions()).launcher(version.version).show("Adding your plugins to the new launcher...");
        Path newerEngine = manager.pendingEngine();
        Path exe = next.resolve("files").resolve(EXE);
        byte[] stock = Files.readAllBytes(exe);

        Map<String, Object> before = new LinkedHashMap<>();
        Path ownNext = next.resolve("home").resolve("components");
        for (Path file : ownFiles(components)) {
            byte[] data = Files.readAllBytes(file);
            String name = components.relativize(file).toString();
            before.put(name, Bytes.sha256Hex(data));
            Path copy = ownNext.resolve(name);
            Files.createDirectories(copy.getParent());
            Files.write(copy, data);
        }
        // From here on this process works on the copies, and so does a newer engine that it starts.
        Map<String, String> properties = new LinkedHashMap<>();
        for (String name : List.of(ComponentManager.HOME, ComponentManager.LATER_HOME, ComponentLock.HELD)) {
            properties.put(name, System.getProperty(name));
        }
        List<String> failed;
        try {
            System.setProperty(ComponentManager.HOME, next.resolve("home").toString());
            System.setProperty(ComponentManager.LATER_HOME, home.toAbsolutePath().normalize().toString());
            failed = Reapply.apply(next.resolve("home"), ownNext, exe);
        } finally {
            properties.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
        Path otherLog = ownNext.resolve(Reapply.LOG);
        if (Files.isRegularFile(otherLog)) {
            System.out.print(Files.readString(otherLog)); // Of a newer engine.
        }
        if (!failed.isEmpty()) {
            System.out.println("prepare: failed: " + String.join(", ", failed));
        }
        // Our steps go in even when no plugin fits. A newer engine that did not work leaves no copy of itself.
        boolean engineWorks = (failed.isEmpty() || !Arrays.equals(stock, Files.readAllBytes(exe)))
            && (newerEngine == null || Files.isRegularFile(ownNext.resolve(newerEngine.getFileName().toString())));
        screen.results(failed, version.version, engineWorks).show("Restarting the launcher...");
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("files", changed.stream().map(f -> f.name).collect(Collectors.toList()));
        plan.put("obsolete", obsolete);
        plan.put("before", before);
        Files.write(next.resolve(PLAN), Json.write(plan).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes the files of {@code version} that differ from those in {@code target} to {@code to}. Every byte comes from a piece
     * with the right checksum. The exe is always written: that is the stock one, to which the plugins are added.
     */
    private static List<Metafile.Entry> unpack(Metafile version, Path target, Path download, Path to) throws IOException {
        Map<Metafile.Entry, RandomAccessFile> installed = new LinkedHashMap<>();
        List<Metafile.Entry> changed = new ArrayList<>();
        try {
            for (Metafile.Entry file : version.files) {
                Path there = inside(target, file.name);
                if (Files.isRegularFile(there) && Files.size(there) == file.size) {
                    installed.put(file, new RandomAccessFile(there.toFile(), "r"));
                } else {
                    changed.add(file);
                }
            }
            Metafile.Entry exe = version.file(EXE);
            if (!changed.contains(exe)) {
                changed.add(exe);
            }
            for (Metafile.Piece piece : version.pieces) {
                byte[] data = piece(piece, download, installed);
                for (Metafile.Entry file : installed.keySet()) {
                    if (piece.overlaps(file) && !changed.contains(file) && !isThere(piece, data, file, installed.get(file))) {
                        changed.add(file);
                    }
                }
            }
            for (Metafile.Entry file : changed) {
                Path path = inside(to, file.name);
                Files.createDirectories(path.getParent());
                try (OutputStream out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    for (Metafile.Piece piece : version.pieces) {
                        if (piece.overlaps(file)) {
                            int from = (int) Math.max(0, file.start - piece.start);
                            int end = (int) Math.min(piece.size, file.start + file.size - piece.start);
                            out.write(piece(piece, download, installed), from, end - from);
                        }
                    }
                }
                if (Files.size(path) != file.size) {
                    throw new IOException(file.name + " is not complete");
                }
            }
        } finally {
            for (RandomAccessFile file : installed.values()) {
                file.close();
            }
        }
        return changed;
    }

    /** The piece as it was downloaded, or else from the files that are installed. */
    private static byte[] piece(Metafile.Piece piece, Path download, Map<Metafile.Entry, RandomAccessFile> installed)
            throws IOException {
        Path file = download.resolve(piece.path());
        if (Files.isRegularFile(file)) {
            byte[] data = piece.unpack(Files.readAllBytes(file));
            if (data != null) {
                return data;
            }
        }
        byte[] data = new byte[piece.size];
        for (Map.Entry<Metafile.Entry, RandomAccessFile> there : installed.entrySet()) {
            if (piece.overlaps(there.getKey())) {
                read(piece, there.getKey(), there.getValue(), data);
            }
        }
        if (!piece.isRight(data)) {
            throw new IOException(piece.path() + " is missing or damaged");
        }
        return data;
    }

    private static boolean isThere(Metafile.Piece piece, byte[] data, Metafile.Entry file, RandomAccessFile installed)
            throws IOException {
        byte[] there = data.clone();
        read(piece, file, installed, there);
        return Arrays.equals(there, data);
    }

    /** Puts the part of {@code file} that is in this piece at its place in {@code data}. */
    private static void read(Metafile.Piece piece, Metafile.Entry file, RandomAccessFile installed, byte[] data)
            throws IOException {
        long from = Math.max(piece.start, file.start);
        long end = Math.min(piece.start + piece.size, file.start + file.size);
        installed.seek(from - file.start);
        installed.readFully(data, (int) (from - piece.start), (int) (end - from));
    }

    /** {@code name} in {@code folder}. The list comes from the internet, so it must not point anywhere else. */
    static Path inside(Path folder, String name) throws IOException {
        Path file = folder.resolve(name).normalize();
        if (!file.startsWith(folder) || file.equals(folder)) {
            throw new IOException("a file outside the launcher's folder: " + name);
        }
        return file;
    }

    /** Our records, plugins and downloads. Not the stock copies: those are large, and only ever added. */
    static List<Path> ownFiles(Path components) throws IOException {
        List<Path> out = OtherEngine.Snapshot.list(components);
        Path channel = components.resolve("channel");
        if (Files.isDirectory(channel)) {
            try (Stream<Path> files = Files.walk(channel)) {
                files.filter(Files::isRegularFile).forEach(out::add);
            }
        }
        return out;
    }

    /** Starts {@link SwapUpdate}, which must run before the launcher closes: it says so with {@link #READY}. */
    private static void startSwap(Path home, Path download, List<String> arguments) throws Exception {
        List<String> all = new ArrayList<>(List.of("swapUpdate"));
        all.addAll(arguments);
        List<String> command = OtherEngine.command("javaw.exe", SelfUpdate.runningJar().toString(), all);
        Process swap = new ProcessBuilder(command).directory(home.toFile()).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        for (int i = 0; i < 300; i++) {
            if (Files.exists(download.resolve(READY))) {
                return;
            }
            if (swap.waitFor(50, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("the program that replaces the files stopped");
            }
        }
        swap.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        Files.deleteIfExists(download.resolve(READY));
        throw new IllegalStateException("the program that replaces the files did not start");
    }
}
