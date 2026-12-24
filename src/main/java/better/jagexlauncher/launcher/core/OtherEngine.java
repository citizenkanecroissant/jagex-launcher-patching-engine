package better.jagexlauncher.launcher.core;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.Updates;

/**
 * Lets a newer engine do the work. After a launcher update that is one that was just downloaded, so it may turn out not to
 * work: then everything is put back as it was, and this engine does it. For an installer or uninstaller with an older
 * engine it is the one that is in use already.
 */
public final class OtherEngine {

    /** With the 60 seconds of {@link Reapply}, this leaves enough time to do the work ourselves. */
    private static final int MAX_SECONDS = 30;

    private OtherEngine() {}

    /** Runs the same command, with the same plugins, on {@code engine}, and returns its exit code. */
    public static int run(Path engine, List<String> args) throws Exception {
        Path running = SelfUpdate.runningJar().toAbsolutePath().normalize();
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(p -> Paths.get(p).toAbsolutePath().normalize().equals(running) ? engine.toString() : p)
            .collect(Collectors.joining(File.pathSeparator));
        return new ProcessBuilder(command("java.exe", classpath, args)).inheritIO().start().waitFor();
    }

    /**
     * Adds the components to {@code exe} with the engine that was just downloaded.
     *
     * @return the ids that failed, or null when that engine did not work; everything is then as it was before
     */
    static List<String> reapply(Path engine, Path exe, Path components) throws Exception {
        Path result = components.resolve("pending").resolve("result");
        Files.deleteIfExists(result);
        Snapshot before = new Snapshot(components, exe);
        Process process = null;
        String problem;
        try {
            List<String> command = command("javaw.exe", engine.toString(), List.of("reapply", exe.toString()));
            command.add(1, "-D" + ComponentLock.HELD + "=true");
            process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor((long) MAX_SECONDS * Reapply.TIME_FACTOR, TimeUnit.SECONDS)) {
                problem = "it took too long";
            } else if (!Files.isRegularFile(result)) {
                problem = "it stopped with code " + process.exitValue();
            } else {
                List<String> failed = Files.readAllLines(result, StandardCharsets.UTF_8);
                Files.delete(result);
                return failed;
            }
        } catch (IOException e) {
            problem = e.toString();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
        System.out.println("reapply: the new engine did not work (" + problem + "); using the current one");
        before.restore();
        return null;
    }

    /** For the engine that {@link #reapply} started: tells that it did its work. */
    static void report(Path components, List<String> failed) throws IOException {
        if (Boolean.getBoolean(ComponentLock.HELD)) {
            Files.createDirectories(components.resolve("pending"));
            Files.write(components.resolve("pending").resolve("result"), failed, StandardCharsets.UTF_8);
        }
    }

    static List<String> command(String program, String classpath, List<String> args) {
        Path java = Paths.get(System.getProperty("java.home"), "bin", program);
        List<String> command = new ArrayList<>();
        command.add(ShortPath.of(java).toString());
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("betterjagexlauncher.")) {
                command.add("-D" + name + "=" + ShortPath.ofText(System.getProperty(name)));
            }
        }
        command.addAll(List.of("-cp", Arrays.stream(classpath.split(File.pathSeparator)).map(ShortPath::ofText)
            .collect(Collectors.joining(File.pathSeparator)), "better.jagexlauncher.launcher.LauncherPatcher"));
        args.forEach(argument -> command.add(ShortPath.ofText(argument)));
        return command;
    }

    /** The launcher and our own files, to go back to. The stock copies are not in it: those are only ever added. */
    static final class Snapshot {
        /** In use while this runs, or only there to read. */
        private static final List<String> NOT_OURS = List.of("lock", Reapply.LOG, CheckUpdates.LOCK, CheckUpdates.LOG,
            SwapUpdate.TRIED, UpdateScreen.FILE, UpdateScreen.PART, UpdateNotice.FILE, UpdateNotice.PART);

        private final Path components;
        private final Path exe;
        private final byte[] launcher;
        private final Map<Path, byte[]> files = new LinkedHashMap<>();

        Snapshot(Path components, Path exe) throws IOException {
            this.components = components;
            this.exe = exe;
            this.launcher = Files.readAllBytes(exe);
            for (Path file : list(components)) {
                files.put(file, Files.readAllBytes(file));
            }
        }

        static List<Path> list(Path components) throws IOException {
            List<Path> out = new ArrayList<>();
            for (String folder : List.of("", "jars", "rules", "pending")) {
                Path dir = components.resolve(folder);
                if (Files.isDirectory(dir)) {
                    try (Stream<Path> in = Files.list(dir)) {
                        in.filter(f -> Files.isRegularFile(f) && !NOT_OURS.contains(f.getFileName().toString()))
                            .forEach(out::add);
                    }
                }
            }
            return out;
        }

        void restore() throws Exception {
            for (Path file : list(components)) {
                if (!files.containsKey(file)) {
                    Files.deleteIfExists(file);
                }
            }
            for (Map.Entry<Path, byte[]> file : files.entrySet()) {
                // Our own jar cannot be written while it runs, but then it has not changed either.
                if (!Files.isRegularFile(file.getKey())
                        || !Arrays.equals(file.getValue(), Files.readAllBytes(file.getKey()))) {
                    Updates.store(file.getKey(), file.getValue());
                }
            }
            if (!Files.isRegularFile(exe) || !Arrays.equals(launcher, Files.readAllBytes(exe))) {
                PatchOps.replace(exe, launcher);
            }
        }
    }
}
