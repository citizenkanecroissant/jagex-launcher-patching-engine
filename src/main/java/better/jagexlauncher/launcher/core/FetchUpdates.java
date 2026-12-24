package better.jagexlauncher.launcher.core;

import java.nio.file.Path;
import java.time.LocalDateTime;
import better.jagexlauncher.launcher.core.channel.PatchChannel;

/**
 * Downloads newer versions while the launcher downloads its own update and shows its update screen; see
 * {@link UpdateStep}. {@link PrepareUpdate} uses them a moment later. It changes nothing that is in use, so it does not need
 * {@link ComponentLock}, and it can be stopped at any moment.
 */
public final class FetchUpdates {

    /** The launcher waits for us. */
    private static final long MAX_MILLIS = 20_000;

    private FetchUpdates() {}

    /** @param download the folder where the launcher downloads its new version, or null */
    public static int run(Path download) {
        Path home = ComponentManager.defaultHome();
        UpdateScreen screen = new UpdateScreen(home.resolve("components")).startOver();
        Reapply.limit("updates", MAX_MILLIS, () -> finish(screen));
        Reapply.logTo(home.resolve("components"), Reapply.LOG, false);
        System.out.println("updates: " + LocalDateTime.now().withNano(0));
        try {
            ComponentManager manager = new ComponentManager(home);
            screen.versions(manager.versions());
            if (download != null) {
                screen.list(download.resolve("self-update.json"));
            }
            screen.show("Looking for new versions of your plugins...");
            if (!PatchChannel.offline()) {
                manager.fetchUpdates(PatchChannel.http(), screen::state);
            }
            finish(screen.versions(manager.versions()));
            System.out.println("updates: done");
            return 0;
        } catch (Exception | LinkageError e) {
            System.out.println("updates: failed (" + e + ")");
            finish(screen);
            return 1;
        }
    }

    /** The launcher downloads its new version after this. */
    private static void finish(UpdateScreen screen) {
        screen.settle().launcherState(UpdateScreen.DOWNLOADING).show("Downloading the new launcher...");
    }
}
