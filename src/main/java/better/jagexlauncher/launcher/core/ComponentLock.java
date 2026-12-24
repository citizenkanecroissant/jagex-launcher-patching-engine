package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Lets one process at a time change the launcher and the component records: the launcher's update and an installer can
 * run at the same moment. Windows gives the lock back when a process stops, however it stops.
 */
public final class ComponentLock implements AutoCloseable {

    /** Set for an engine that is started by one that has the lock. */
    static final String HELD = "betterjagexlauncher.lockHeld";

    private final FileChannel channel;

    private ComponentLock(FileChannel channel) {
        this.channel = channel;
    }

    /** Waits for the lock, at most {@code seconds}. */
    public static ComponentLock take(Path home, int seconds) throws IOException, InterruptedException {
        if (Boolean.getBoolean(HELD)) {
            return new ComponentLock(null);
        }
        Path components = Files.createDirectories(home.resolve("components"));
        FileChannel channel = FileChannel.open(components.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long end = System.nanoTime() + seconds * 1_000_000_000L * Reapply.TIME_FACTOR;
        try {
            while (channel.tryLock() == null) {
                if (System.nanoTime() > end) {
                    throw new IllegalStateException("another program is changing the launcher; try again in a minute");
                }
                Thread.sleep(200);
            }
            return new ComponentLock(channel);
        } catch (IOException | InterruptedException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** Whether nothing is changing the launcher now. */
    static boolean isFree(Path home) throws IOException {
        return isFree(home, "lock");
    }

    private static boolean isFree(Path home, String file) throws IOException {
        Path lock = home.resolve("components").resolve(file);
        if (!Files.exists(lock)) {
            return true;
        }
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            return channel.tryLock() != null;
        }
    }

    /**
     * Waits until a {@link CheckUpdates} that waits for the launcher has stopped, which it does by itself while this lock is
     * held. It uses the Java and the engine that an uninstaller is about to delete.
     */
    public void waitForCheck(Path home) throws IOException, InterruptedException {
        for (int i = 0; i < 25 && !isFree(home, CheckUpdates.LOCK); i++) {
            Thread.sleep(200);
        }
    }

    @Override
    public void close() throws IOException {
        if (channel != null) {
            channel.close();
        }
    }
}
