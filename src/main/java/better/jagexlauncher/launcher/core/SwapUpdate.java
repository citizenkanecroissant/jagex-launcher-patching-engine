package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import better.jagexlauncher.launcher.core.channel.Updates;

/**
 * Puts the launcher that {@link PrepareUpdate} made in place of the old one, and starts it. This runs without a window, from
 * just before the launcher closes. When anything fails, everything is put back and the old launcher starts. It then updates
 * again, and because of {@link #TRIED} it replaces its files itself that time.
 */
public final class SwapUpdate {

    /** The version that is being put in place. It stays when that did not work, or when the PC was switched off. */
    static final String TRIED = "swap-tried";

    private static final long MAX_SECONDS = 30;
    /** Then what still runs of the launcher is stopped. Its own update does the same after 2 seconds. */
    private static final long CLOSE_SECONDS = 5;
    /** How long to keep trying to put everything back. A virus scanner can hold a new file for some seconds. */
    static long backSeconds = 30;

    private interface Action {
        void run() throws Exception;
    }

    private final Path components;
    private final Path target;
    private final Path next;
    private final Path exe;
    private final Path download;
    private final Path metafile;
    private final List<String> start;
    /** How to go back, the last change first. */
    private final Deque<Action> undo = new ArrayDeque<>();
    private int moved;

    SwapUpdate(Path components, PrepareUpdate.Update update) {
        this.components = components;
        target = update.target;
        next = target.resolve(PrepareUpdate.FOLDER);
        exe = target.resolve(PrepareUpdate.EXE);
        download = update.download;
        metafile = update.metafile;
        start = update.start;
    }

    /** @param arguments those of {@link PrepareUpdate} */
    public static int run(List<String> arguments) {
        Path home = ComponentManager.defaultHome();
        Path components = home.resolve("components");
        Reapply.logTo(components, Reapply.LOG, true);
        try (ComponentLock lock = ComponentLock.take(home, 10)) {
            return new SwapUpdate(components, new PrepareUpdate.Update(arguments)).swap();
        } catch (Exception | LinkageError e) {
            System.out.println("swap: failed (" + e + ")");
            return 1;
        }
    }

    private int swap() throws Exception {
        Map<String, Object> plan = Json.object(Files.readString(next.resolve(PrepareUpdate.PLAN)));
        List<String> files = strings(plan.get("files"));
        List<String> obsolete = strings(plan.get("obsolete"));
        Map<?, ?> before = (Map<?, ?>) plan.get("before");
        if (!before.equals(ownChecksums())) {
            throw new IllegalStateException("something else has changed the plugins");
        }
        Path ready = download.resolve(PrepareUpdate.READY);
        Files.write(ready, new byte[0]);
        List<Path> inUse = new ArrayList<>(List.of(exe));
        for (String name : files) {
            inUse.add(PrepareUpdate.inside(target, name));
        }
        for (String name : obsolete) {
            inUse.add(PrepareUpdate.inside(target, name));
        }
        long since = System.nanoTime();
        boolean closed = waitUntilClosed(inUse);
        if (!closed && !isFree(exe)) {
            System.out.println("swap: the launcher does not close; nothing was changed");
            Files.deleteIfExists(ready);
            delete(next);
            return 1;
        }
        long closedAfter = millisSince(since);
        since = System.nanoTime();
        Files.write(components.resolve(TRIED), Bytes.sha256Hex(Files.readAllBytes(download.resolve("self-update.json")))
            .getBytes(StandardCharsets.UTF_8));
        int result = 0;
        try {
            if (!closed) {
                throw new IOException("a file of the launcher is still in use");
            }
            replace(files, obsolete, before);
            UpdateScreen.clear(components);
            startLauncher();
            System.out.println("swap: done; the launcher closed after " + closedAfter + " ms, replacing took "
                + millisSince(since) + " ms");
            Files.deleteIfExists(components.resolve(TRIED));
        } catch (Exception | LinkageError e) {
            System.out.println("swap: failed (" + e + "); putting the old launcher back");
            boolean whole = goBack();
            UpdateScreen.clear(components);
            startLauncher();
            if (!whole) {
                // Some files of the old launcher are only there. The launcher repairs itself with its next update.
                System.out.println("swap: the old files are still in " + next.resolve("old"));
                return 1;
            }
            result = 1;
        }
        delete(next);
        return result;
    }

    private void replace(List<String> files, List<String> obsolete, Map<?, ?> before) throws Exception {
        for (String name : files) {
            if (!name.equalsIgnoreCase(PrepareUpdate.EXE)) {
                Path file = PrepareUpdate.inside(target, name);
                moveAway(file);
                Files.createDirectories(file.getParent());
                move(PrepareUpdate.inside(next.resolve("files"), name), file);
            }
        }
        for (String name : obsolete) {
            moveAway(PrepareUpdate.inside(target, name));
        }
        Path ownNext = next.resolve("home").resolve("components");
        List<Path> own = PrepareUpdate.ownFiles(ownNext);
        Path backup = ownNext.resolve("backup");
        if (Files.isDirectory(backup)) {
            try (Stream<Path> copies = Files.list(backup)) {
                copies.forEach(own::add);
            }
        }
        for (Path file : own) {
            write(components.resolve(ownNext.relativize(file).toString()), Files.readAllBytes(file));
        }
        for (Object name : before.keySet()) {
            Path file = components.resolve((String) name);
            if (!Files.exists(ownNext.resolve((String) name))) {
                byte[] old = Files.readAllBytes(file);
                try {
                    Files.delete(file);
                    undo.push(() -> Files.write(file, old));
                } catch (IOException e) {
                    // Our own jar, when a newer engine replaces it. The next update deletes it.
                }
            }
        }
        write(metafile, Files.readAllBytes(download.resolve("self-update.json")));
        // Last, and in one go: there is a whole JagexLauncher.exe at every moment.
        byte[] old = Files.readAllBytes(exe);
        undo.push(() -> PatchOps.replace(exe, old));
        Files.move(next.resolve("files").resolve(PrepareUpdate.EXE), exe, StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
    }

    void moveAway(Path file) throws IOException {
        if (Files.exists(file)) {
            move(file, Files.createDirectories(next.resolve("old")).resolve(String.valueOf(moved++)));
        }
    }

    void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        undo.push(() -> Files.move(to, from, StandardCopyOption.ATOMIC_MOVE));
    }

    private void write(Path file, byte[] data) throws IOException {
        byte[] old = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        if (old != null && java.util.Arrays.equals(old, data)) {
            return;
        }
        Files.createDirectories(file.getParent());
        undo.push(() -> {
            if (old == null) {
                Files.deleteIfExists(file);
            } else {
                put(file, old);
            }
        });
        put(file, data);
    }

    /** The list of plugins must never be half a file. The others are checked, or can be made again. */
    private static void put(Path file, byte[] data) throws IOException {
        if (file.getFileName().toString().equals(ComponentManager.STATE_FILE)) {
            Updates.store(file, data);
        } else {
            Files.write(file, data);
        }
    }

    /** Returns whether everything is back. */
    boolean goBack() throws InterruptedException {
        boolean whole = true;
        long start = System.nanoTime();
        while (!undo.isEmpty()) {
            Action action = undo.pop();
            while (true) {
                try {
                    action.run();
                    break;
                } catch (Exception e) {
                    if (TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) >= backSeconds) {
                        System.out.println("swap: could not put something back (" + e + ")");
                        whole = false;
                        break;
                    }
                    Thread.sleep(100);
                }
            }
        }
        return whole;
    }

    private Map<String, Object> ownChecksums() throws IOException {
        Map<String, Object> out = new java.util.HashMap<>();
        for (Path file : PrepareUpdate.ownFiles(components)) {
            out.put(components.relativize(file).toString(), Bytes.sha256Hex(Files.readAllBytes(file)));
        }
        return out;
    }

    // ---------------------------------------------------------------- the launcher

    private boolean waitUntilClosed(List<Path> files) throws Exception {
        long start = System.nanoTime();
        for (boolean stopped = false; TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < MAX_SECONDS * Reapply.TIME_FACTOR; ) {
            if (files.stream().allMatch(SwapUpdate::isFree)) {
                return true;
            }
            if (!stopped && TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) >= CLOSE_SECONDS) {
                stopped = true;
                ProcessHandle.allProcesses().filter(p -> p.info().command()
                    .map(c -> Paths.get(c).equals(exe)).orElse(false)).forEach(ProcessHandle::destroyForcibly);
            }
            Thread.sleep(50);
        }
        return false;
    }

    private static boolean isFree(Path file) {
        if (!Files.exists(file)) {
            return true;
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** As the launcher's own update does it: the same program, with the arguments that it was started with. */
    private void startLauncher() throws IOException {
        new ProcessBuilder(start).directory(target.toFile()).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    // ---------------------------------------------------------------- tools

    /** Deletes our own folder with a prepared launcher. What cannot be deleted stays until the next update. */
    static void delete(Path folder) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path file : all.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            System.out.println("could not delete " + folder + " (" + e + ")");
        }
    }

    private static List<String> strings(Object list) {
        return ((List<?>) list).stream().map(String.class::cast).collect(Collectors.toList());
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
