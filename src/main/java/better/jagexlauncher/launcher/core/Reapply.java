package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.List;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;

/**
 * Adds the installed components to a launcher that has just replaced its own files, because {@link PrepareUpdate} could not.
 * The launcher waits for it before it starts the new launcher, and shows a small window of its own; see {@link UpdateStep}.
 * {@link CheckUpdates} uses it too. What happened is in {@code components/update.log}.
 */
public final class Reapply {

    /** The launcher waits for us. {@link PatchOps#replace} makes it safe to stop at any moment. */
    private static final long MAX_MILLIS = 60_000;
    /** For our tests: a build machine can stand still for half a minute. All time limits are this many times longer. */
    public static final int TIME_FACTOR = timeFactor(System.getenv("BETTERJAGEXLAUNCHER_TIME_FACTOR"));
    /** Shorter than {@link OtherEngine} waits for us, so that we can still write down where we were. */
    private static final long MAX_MILLIS_FOR_OTHER = 27_000;

    static final String LOG = "update.log";

    private Reapply() {}

    /** Returns 0 when every installed component was added. */
    public static int run(Path exe) {
        limit("reapply", Boolean.getBoolean(ComponentLock.HELD) ? MAX_MILLIS_FOR_OTHER : MAX_MILLIS);
        Path home = ComponentManager.defaultHome();
        Path components = home.resolve("components");
        logTo(components, LOG, true);
        System.out.println("reapply: " + LocalDateTime.now().withNano(0) + "  engine " + SelfUpdate.currentVersion()
            + "  " + exe);
        try (ComponentLock lock = ComponentLock.take(home, 30)) {
            SwapUpdate.delete(exe.resolveSibling(PrepareUpdate.FOLDER));
            waitUntilFree(exe);
            List<String> failed = apply(home, components, exe);
            OtherEngine.report(components, failed);
            Files.deleteIfExists(components.resolve(SwapUpdate.TRIED));
            UpdateScreen.clear(components);
            System.out.println(failed.isEmpty() ? "reapply: done" : "reapply: failed: " + String.join(", ", failed));
            return failed.isEmpty() ? 0 : 1;
        } catch (Exception | LinkageError e) {
            System.out.println("reapply: failed (" + e + ")");
            return 1;
        }
    }

    /** With the engine that was just downloaded, if there is one and it does at least as well as this one. */
    static List<String> apply(Path home, Path components, Path exe) throws Exception {
        ComponentManager manager = new ComponentManager(home);
        Path newer = manager.pendingEngine();
        if (newer == null) {
            return manager.applyInstalled(exe);
        }
        System.out.println("reapply: starting the new engine, " + newer.getFileName());
        OtherEngine.Snapshot before = new OtherEngine.Snapshot(components, exe);
        List<String> withNewer = OtherEngine.reapply(newer, exe, components);
        if (withNewer != null && withNewer.isEmpty()) {
            Files.deleteIfExists(newer);
            return withNewer;
        }
        OtherEngine.Snapshot after = null;
        if (withNewer != null) {
            // Not all components fit. That can be the launcher's fault or the new engine's.
            System.out.println("reapply: trying the current engine too");
            after = new OtherEngine.Snapshot(components, exe);
            before.restore();
        }
        List<String> failed = manager.applyInstalled(exe);
        if (after != null && failed.size() >= withNewer.size()) {
            System.out.println("reapply: that is not better; keeping the result of the new engine");
            after.restore();
            return withNewer;
        }
        return failed;
    }

    static int timeFactor(String value) {
        return value != null && value.matches("[1-9]") ? Integer.parseInt(value) : 1;
    }

    /** Stops this process after a while, whatever it is doing. Interrupt the thread to take the limit away. */
    static Thread limit(String name, long millis) {
        return limit(name, millis, () -> { });
    }

    /** @param last what to do before it stops; that gets a second */
    static Thread limit(String name, long millis, Runnable last) {
        Thread busy = Thread.currentThread();
        Thread limit = new Thread(() -> {
            try {
                Thread.sleep(millis * TIME_FACTOR);
                System.out.println(name + ": took too long; stopped");
                // On its own thread: when the program hangs in a bad way, asking where it is can hang too.
                Thread where = new Thread(() -> {
                    for (StackTraceElement at : busy.getStackTrace()) {
                        System.out.println("    at " + at);
                    }
                });
                where.setDaemon(true);
                where.start();
                where.join(2000);
                if (where.isAlive()) {
                    System.out.println("    it does not say where");
                }
                Thread ending = new Thread(last);
                ending.setDaemon(true);
                ending.start();
                ending.join(1000L * TIME_FACTOR);
                Runtime.getRuntime().halt(1);
            } catch (InterruptedException e) {
                // It was done in time.
            }
        });
        limit.setDaemon(true);
        limit.start();
        return limit;
    }

    /**
     * Sends all output to {@code file}. In {@code update.log} the download starts a new one; what happens after the update
     * is added to that, also by the engine that this one starts.
     */
    static void logTo(Path components, String file, boolean append) {
        Path log = components.resolve(file);
        try {
            Files.createDirectories(components);
            boolean add = append && Files.isRegularFile(log) && Files.size(log) < 100_000;
            PrintStream out = new PrintStream(Files.newOutputStream(log, StandardOpenOption.CREATE,
                add ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                true, StandardCharsets.UTF_8);
            System.setOut(out);
            System.setErr(out);
        } catch (IOException e) {
            System.out.println("no log (" + e + ")");
        }
    }

    /** A virus scanner can hold the new exe for a moment. */
    private static void waitUntilFree(Path exe) throws Exception {
        for (int i = 0; ; i++) {
            try {
                Files.newByteChannel(exe, StandardOpenOption.WRITE).close();
                return;
            } catch (FileSystemException e) {
                if (i == 20 || !Files.isRegularFile(exe)) {
                    throw e;
                }
                Thread.sleep(500);
            }
        }
    }
}
