package better.jagexlauncher.launcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import better.jagexlauncher.launcher.core.PatchOps;

/**
 * Runs {@link ContainerMatrix}, {@link UpdateMatrix} and {@link DownloadMatrix} at the same time, each in a folder and a
 * process of its own, and prints their output one after the other. On a small PC, such as GitHub's, they run one by one:
 * they check time limits, which an overloaded PC does not meet.
 */
public final class LauncherMatrices {

    static final boolean SMALL_PC = Runtime.getRuntime().availableProcessors() < 6;

    private LauncherMatrices() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("usage: LauncherMatrices <launcher> <engine.jar> <java that runs the engine> <src/main/java>"
                + " <target>");
            System.exit(2);
        }
        String launcher = PatchOps.launcher(args[0]).toAbsolutePath().toString(); // Downloaded once, before they start.
        Path target = Path.of(args[4]);
        List<Callable<Process>> programs = List.of(
            () -> start(target.resolve("matrix"), ContainerMatrix.class, launcher),
            () -> start(target.resolve("update-matrix"), UpdateMatrix.class, launcher, args[1], args[2]),
            () -> start(target.resolve("download-matrix"), DownloadMatrix.class, launcher, args[1], args[2], args[3]));
        List<String> names = List.of("matrix", "update-matrix", "download-matrix");
        List<Process> running = new ArrayList<>();
        boolean ok = true;
        long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(30);
        for (int i = 0; i < names.size(); i++) {
            while (running.size() < (SMALL_PC ? i + 1 : programs.size())) {
                running.add(programs.get(running.size()).call());
            }
            Process process = running.get(i);
            boolean finished = process.waitFor(end - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (!finished) {
                process.destroyForcibly().waitFor();
            }
            System.out.print(Files.readString(target.resolve(names.get(i) + ".log")));
            if (!finished || process.exitValue() != 0) {
                System.out.println("[FAIL] " + names.get(i) + (finished ? "" : " took too long"));
                ok = false;
            }
        }
        System.exit(ok ? 0 : 1);
    }

    private static Process start(Path dir, Class<?> program, String... args) throws Exception {
        Files.createDirectories(dir);
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
            program.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
            .redirectOutput(dir.resolveSibling(dir.getFileName() + ".log").toFile()).start();
    }
}
