package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import better.jagexlauncher.launcher.core.channel.PatchChannel;

/**
 * Brings fixes that are released between two launcher updates. The launcher starts this when it opens and every hour after
 * that, and does not wait for it; see {@link UpdateStep}. Windows does not allow changing an exe that runs, so when there
 * is something to do this waits until the player closes the launcher. The next start then has the fix. {@link UpdateNotice}
 * tells the player about it.
 */
public final class CheckUpdates {

    /** Held while one of these runs: there is never more than one waiting. */
    static final String LOCK = "check.lock";
    static final String LOG = "check.log";
    /** Its time is that of the last download that succeeded. */
    static final String LAST = "last-check";

    private static final long EVERY_MILLIS = 6 * 3_600_000L;
    private static final long MAX_DOWNLOAD_MILLIS = 120_000;

    private CheckUpdates() {}

    public static int run(Path exe) {
        Path home = ComponentManager.defaultHome();
        Path components = home.resolve("components");
        if (!Files.isDirectory(components)) {
            return 0;
        }
        try (FileChannel lock = FileChannel.open(components.resolve(LOCK), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            if (lock.tryLock() == null) {
                return 0;
            }
            Reapply.logTo(components, LOG, true);
            download(home, components);
            if (!new ComponentManager(home).hasSomethingNew(exe)) {
                UpdateNotice.clearReady(components);
                return 0;
            }
            System.out.println("check: " + LocalDateTime.now().withNano(0)
                + "  there is something new; waiting until the launcher is closed");
            UpdateNotice notice = UpdateNotice.ready(home);
            if (!waitUntilClosed(home, exe)) {
                UpdateNotice.clear(components);
                return 0;
            }
            int result = Reapply.run(exe);
            notice.done();
            return result;
        } catch (Exception | LinkageError e) {
            System.out.println("check: failed (" + e + ")");
            return 1;
        }
    }

    private static void download(Path home, Path components) throws IOException {
        Path last = components.resolve(LAST);
        long age = Files.exists(last) ? System.currentTimeMillis() - Files.getLastModifiedTime(last).toMillis() : -1;
        if (PatchChannel.offline() || age >= 0 && age < EVERY_MILLIS) {
            return;
        }
        System.out.println("check: " + LocalDateTime.now().withNano(0));
        Thread limit = Reapply.limit("check", MAX_DOWNLOAD_MILLIS);
        boolean complete = new ComponentManager(home).fetchUpdates(PatchChannel.http());
        limit.interrupt();
        if (complete) {
            Files.write(last, new byte[0]);
        }
    }

    /**
     * Returns false when something else changes the launcher first: its own update, or an installer. That one must not have
     * to wait for us, and the next start of the launcher checks again.
     */
    private static boolean waitUntilClosed(Path home, Path exe) throws Exception {
        for (int closed = 0; closed < 2; ) {
            Thread.sleep(1000);
            if (!Files.isRegularFile(exe) || !ComponentLock.isFree(home)) {
                System.out.println("check: something else is changing the launcher; stopped");
                return false;
            }
            closed = isClosed(exe) && !isUpdating() ? closed + 1 : 0;
        }
        return true;
    }

    private static boolean isClosed(Path exe) {
        try {
            Files.newByteChannel(exe, StandardOpenOption.WRITE).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether the launcher closed to replace itself. It then runs from a folder in the temporary folder, named after a
     * checksum, with this file in it. The launcher deletes that folder at its next start.
     */
    private static boolean isUpdating() throws IOException {
        String temp = System.getenv("TEMP");
        Path folder = Paths.get(temp == null ? System.getProperty("java.io.tmpdir") : temp);
        try (DirectoryStream<Path> folders = Files.newDirectoryStream(folder,
                f -> f.getFileName().toString().matches("[0-9a-fA-F]{40}"))) {
            for (Path f : folders) {
                if (Files.exists(f.resolve("self-update.json"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
