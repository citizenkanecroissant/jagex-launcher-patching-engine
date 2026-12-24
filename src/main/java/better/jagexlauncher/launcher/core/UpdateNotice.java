package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tells the player about an update of our own, which comes without the launcher's update screen: that it is ready while the
 * launcher is open, and at the next start how it went. {@link CheckUpdates} writes it to a file, and the page of the launcher
 * shows it as a card with the same rows as {@link UpdateScreen}; see {@code spa/update-screen.js}.
 *
 * <p>This is only something to look at: nothing here ever stops the update.
 */
final class UpdateNotice {

    static final String FILE = "update-notice.json";
    /** The file while it is being written. */
    static final String PART = "update-notice.tmp";

    private static final String READY = "ready";
    /** The page shows this one for a while, and then deletes the file. */
    private static final String DONE = "done";

    private final Path home;
    private final Path components;
    private final List<Map<String, Object>> plugins = new ArrayList<>();
    private Map<String, Object> engine = Map.of();
    /** The components that get another ruleset. */
    private Set<String> fixes = Set.of();
    private ComponentManager.State before;

    private UpdateNotice(Path home) {
        this.home = home;
        components = home.resolve("components");
    }

    /** Shows what was downloaded. Nothing, when there is only something to try again. */
    static UpdateNotice ready(Path home) {
        UpdateNotice notice = new UpdateNotice(home);
        try {
            notice.look();
            if (notice.hasNews()) {
                notice.write(READY, "Update ready", "It is installed when you close the launcher.");
            } else {
                clear(notice.components);
            }
        } catch (Exception | LinkageError e) {
            System.out.println("notice: could not tell that there is an update (" + e + ")");
        }
        return notice;
    }

    @SuppressWarnings("unchecked")
    private void look() throws Exception {
        ComponentManager manager = new ComponentManager(home);
        before = manager.loadState();
        fixes = manager.withOtherRules();
        Map<String, Object> versions = manager.versions();
        engine = (Map<String, Object>) versions.get("engine");
        engine.put("state", UpdateScreen.OK);
        for (Object plugin : (List<?>) versions.get("plugins")) {
            Map<String, Object> row = (Map<String, Object>) plugin;
            if (!UpdateScreen.FAILED.equals(row.get("state"))) {
                row.put("state", UpdateScreen.OK);
            }
            if (isFix(row)) {
                row.put("note", "a fix was downloaded");
            }
            plugins.add(row);
        }
    }

    private boolean hasNews() {
        return !next(engine).isEmpty() || plugins.stream().anyMatch(row -> !next(row).isEmpty() || isFix(row));
    }

    /** Whether only the rules of this plugin are new. */
    private boolean isFix(Map<String, Object> row) {
        return next(row).isEmpty() && fixes.contains(row.get("id"));
    }

    /** Shows how it went, after {@link Reapply}. Nothing, when nothing was installed: the next check tries it again. */
    void done() {
        try {
            if (before == null || !hasNews()) {
                return;
            }
            ComponentManager manager = new ComponentManager(home);
            ComponentManager.State now = manager.loadState();
            boolean changed = result(engine, manager.installedVersion(null));
            boolean allWorked = UpdateScreen.OK.equals(engine.get("state"));
            for (Map<String, Object> row : plugins) {
                String id = (String) row.get("id");
                row.put("state", UpdateScreen.OK);
                if (!now.applied.getOrDefault(id, false)) {
                    row.put("state", UpdateScreen.FAILED);
                    row.put("next", "");
                    row.put("note", "does not work with this launcher yet");
                } else if (isFix(row)) {
                    boolean used = !before.applied.getOrDefault(id, false)
                        || !String.valueOf(now.rules.get(id)).equals(String.valueOf(before.rules.get(id)));
                    row.put("note", used ? "the fix is installed" : "");
                    changed |= used;
                } else {
                    changed |= result(row, manager.installedVersion(id));
                }
                allWorked &= UpdateScreen.OK.equals(row.get("state"));
            }
            if (changed) {
                write(DONE, "Updated", allWorked ? "Everything is up to date." : "Not everything could be installed.");
            }
        } catch (Exception | LinkageError e) {
            System.out.println("notice: could not tell how the update went (" + e + ")");
        }
    }

    /** Returns whether the new version in {@code row} is {@code installed}. */
    private static boolean result(Map<String, Object> row, String installed) {
        if (next(row).isEmpty() || next(row).equals(installed)) {
            return !next(row).isEmpty();
        }
        row.put("state", UpdateScreen.FAILED);
        row.put("note", "not installed; " + row.get("version") + " still works");
        return false;
    }

    private static String next(Map<String, Object> row) {
        return String.valueOf(row.getOrDefault("next", ""));
    }

    private void write(String kind, String title, String text) {
        Map<String, Object> shown = new LinkedHashMap<>();
        shown.put("kind", kind);
        shown.put("title", title);
        shown.put("text", text);
        shown.put("launcherState", UpdateScreen.OK);
        shown.put("plugins", plugins);
        shown.put("engine", engine);
        // The same news has the same id, so that it does not come back after the player closed it.
        shown.put("id", kind.equals(READY) ? Bytes.sha256Hex(Json.write(shown).getBytes(StandardCharsets.UTF_8))
            : Instant.now().toString());
        UpdateScreen.write(components.resolve(FILE), components.resolve(PART), shown);
    }

    /** For when there is nothing to install any more. How an update went stays until the page has shown it. */
    static void clearReady(Path components) {
        Path file = components.resolve(FILE);
        try {
            if (Files.isRegularFile(file) && !DONE.equals(Json.object(Files.readString(file)).get("kind"))) {
                clear(components);
            }
        } catch (IOException | RuntimeException e) {
            clear(components);
        }
    }

    static void clear(Path components) {
        try {
            Files.deleteIfExists(components.resolve(PART));
            Files.deleteIfExists(components.resolve(FILE));
        } catch (IOException e) {
            // The next check deletes it, or writes a new one.
        }
    }
}
