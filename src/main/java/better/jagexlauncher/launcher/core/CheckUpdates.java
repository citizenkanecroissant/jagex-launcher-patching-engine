package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import better.jagexlauncher.launcher.core.channel.PatchChannel;

/**
 * Brings what is released between two launcher updates. The launcher starts this when it opens, and does not wait for it. It
 * stays for as long as the launcher is open, and looks for something newer every 10 minutes, which it downloads at once.
 * Windows does not allow changing an exe that runs, so that is added when the player closes the launcher. The next start then
 * has it. {@link UpdateNotice} tells the player about it.
 *
 * <p>The launcher starts this again every hour; see {@link UpdateStep}. That one stops at once, unless the first one is gone.
 */
public final class CheckUpdates {

    /** Held while one of these runs: there is never more than one. */
    static final String LOCK = "check.lock";
    static final String LOG = "check.log";
    /** Its time is that of the last download that succeeded. */
    static final String LAST = "last-check";

    private static final long EVERY_MILLIS = 10 * 60_000L;
    private static final long MAX_DOWNLOAD_MILLIS = 120_000;

    private final Path home;
    private final Path components;
    private final Path exe;
    private final PatchChannel.Fetcher fetcher = PatchChannel.http();
    /** When the last download failed, or null. */
    private Long failedAt;

    private CheckUpdates(Path home, Path exe) {
        this.home = home;
        this.components = home.resolve("components");
        this.exe = exe;
    }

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
            return new CheckUpdates(home, exe).untilClosed();
        } catch (Exception | LinkageError e) {
            System.out.println("check: failed (" + e + ")");
            return 1;
        }
    }

    /**
     * Stops when something else changes the launcher: its own update, or an installer. That one must not have to wait for us,
     * and the next start of the launcher checks again.
     */
    private int untilClosed() throws Exception {
        UpdateNotice notice = null;
        boolean first = true;
        for (int closed = 0; closed < 2; Thread.sleep(1000)) {
            if (!Files.isRegularFile(exe) || !ComponentLock.isFree(home)) {
                System.out.println("check: something else is changing the launcher; stopped");
                UpdateNotice.clear(components);
                return 0;
            }
            if (first || closed == 0 && isDue()) {
                boolean before = notice != null;
                notice = look();
                if (notice != null && !before) {
                    System.out.println("check: " + LocalDateTime.now().withNano(0)
                        + "  there is something new; waiting until the launcher is closed");
                }
                first = false;
            }
            Boolean isClosed = isClosed();
            if (notice == null && isClosed == null) {
                return 0;
            }
            closed = Boolean.TRUE.equals(isClosed) && (notice == null || !isUpdating()) ? closed + 1 : 0;
        }
        if (notice == null) {
            return 0;
        }
        int result = Reapply.run(exe);
        notice.done();
        return result;
    }

    /** Downloads what is newer. Returns null when there is nothing to add to the launcher. */
    private UpdateNotice look() throws Exception {
        if (isDue()) {
            System.out.println("check: " + LocalDateTime.now().withNano(0));
            Thread limit = Reapply.limit("check", MAX_DOWNLOAD_MILLIS);
            boolean complete = new ComponentManager(home).fetchUpdates(fetcher);
            limit.interrupt();
            failedAt = complete ? null : System.nanoTime();
            if (complete) {
                Files.write(components.resolve(LAST), new byte[0]);
            }
        }
        try {
            if (new ComponentManager(home).hasSomethingNew(exe)) {
                return UpdateNotice.ready(home);
            }
            UpdateNotice.clearReady(components);
            return null;
        } finally {
            // This is going to do nothing for a while: gives the memory back.
            System.gc();
        }
    }

    private boolean isDue() throws IOException {
        if (PatchChannel.offline()
                || failedAt != null && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failedAt) < EVERY_MILLIS) {
            return false;
        }
        Path last = components.resolve(LAST);
        long age = Files.exists(last) ? System.currentTimeMillis() - Files.getLastModifiedTime(last).toMillis() : -1;
        return age < 0 || age >= EVERY_MILLIS;
    }

    /** Null when we are not allowed to change the launcher: then nobody can tell. */
    private Boolean isClosed() {
        try {
            Files.newByteChannel(exe, StandardOpenOption.WRITE).close();
            return true;
        } catch (AccessDeniedException e) {
            return null;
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
