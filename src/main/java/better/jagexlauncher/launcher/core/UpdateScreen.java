package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * What the launcher's own update screen says about our part: the versions of everything, how it goes with each of them, and
 * what is happening now. Our programs write it to a file, and the page of the launcher reads that all the time; see
 * {@code spa/update-screen.js}. Without the file the screen only says that the plugins are updated too.
 *
 * <p>Downloads that run at the same time can all report here. Everything stays on the screen for a moment, because most steps
 * are over before anybody can see them.
 */
public final class UpdateScreen {

    static final String FILE = "update-screen.json";
    /** The file while it is being written. */
    static final String PART = "update-screen.tmp";

    // The state of a row, which the page shows as an icon. Without one there is no icon.
    /** A question mark: we are asking whether there is a newer version. */
    public static final String CHECKING = "checking";
    /** A spinner: something for this row is being downloaded. */
    public static final String DOWNLOADING = "downloading";
    /** A check mark: up to date, downloaded, or it works with the new launcher. */
    public static final String OK = "ok";
    /** A cross: not reachable, not downloaded, refused, or it does not work with the new launcher. */
    public static final String FAILED = "failed";

    /** How long every step and every icon can be seen. */
    private static final long MIN_MILLIS = 500;
    /** How long the results can be read, before the launcher closes. */
    static final long RESULT_MILLIS = 2_000;

    private final Path file;
    private final long minMillis;
    private final Map<String, Object> shown = new LinkedHashMap<>();
    /** When the icon of each row changed, by the id of the row. */
    private final Map<String, Long> changedAt = new HashMap<>();
    private long shownAt = System.nanoTime() - TimeUnit.HOURS.toNanos(1);
    private boolean settled;

    UpdateScreen(Path components) {
        this(components, MIN_MILLIS);
    }

    UpdateScreen(Path components, long minMillis) {
        file = components.resolve(FILE);
        this.minMillis = minMillis;
        try {
            shown.putAll(Json.object(Files.readString(file)));
        } catch (IOException | RuntimeException e) {
            // There is none yet.
        }
    }

    /** Forgets what an earlier update left. */
    synchronized UpdateScreen startOver() {
        shown.clear();
        return this;
    }

    /** @param versions of {@link ComponentManager#versions}; a row without a state keeps the one it had */
    synchronized UpdateScreen versions(Map<String, Object> versions) {
        Map<Object, Object> states = new HashMap<>();
        for (Map<String, Object> row : rows()) {
            states.put(row.get("id"), row.get("state"));
        }
        shown.putAll(versions);
        for (Map<String, Object> row : rows()) {
            Object state = row.get("state");
            if (state == null || state.equals("")) {
                state = states.get(row.get("id"));
                row.put("state", state == null ? "" : state);
            }
        }
        return this;
    }

    /** @param list the launcher's list of the files of its new version, which is there soon; it has the version */
    synchronized UpdateScreen list(Path list) {
        shown.put("list", list.toString());
        return this;
    }

    synchronized UpdateScreen launcher(String version) {
        shown.put("launcher", version);
        return this;
    }

    synchronized UpdateScreen launcherState(String state) {
        shown.put("launcherState", state);
        return this;
    }

    /** Shows at once how it goes with plugin {@code id}, or with the engine when that is null. */
    synchronized void state(String id, String state) {
        Long before = changedAt.get(id);
        if (before != null && !settled) {
            stay(before, minMillis);
        }
        boolean changed = false;
        for (Map<String, Object> row : rows()) {
            if (!settled && (id == null ? !row.containsKey("id") : id.equals(row.get("id")))) {
                changed |= !state.equals(row.put("state", state));
            }
        }
        if (changed) {
            changedAt.put(id, System.nanoTime());
            write();
        }
    }

    /** Checking and downloading is over: what did not finish has failed, and what still comes in is not shown. */
    synchronized UpdateScreen settle() {
        settled = true;
        for (Map<String, Object> row : rows()) {
            if (CHECKING.equals(row.get("state")) || DOWNLOADING.equals(row.get("state"))) {
                row.put("state", FAILED);
            }
        }
        return this;
    }

    /** Says for each plugin whether it is in the new launcher, and whether the engine works with it. */
    synchronized UpdateScreen results(List<String> failed, String launcher, boolean engineWorks) {
        for (Map<String, Object> row : rows()) {
            boolean works = row.containsKey("id") ? !failed.contains(row.get("id")) : engineWorks;
            row.put("state", works ? OK : FAILED);
            if (row.containsKey("id")) {
                row.put("note", works ? "works with " + launcher : "does not work with " + launcher + " yet");
            }
        }
        return this;
    }

    /** The plugins, and then the engine, which has no id. */
    private List<Map<String, Object>> rows() {
        List<Object> all = new ArrayList<>();
        if (shown.get("plugins") instanceof List) {
            all.addAll((List<?>) shown.get("plugins"));
        }
        all.add(shown.get("engine"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object row : all) {
            if (row instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) row;
                rows.add(map);
            }
        }
        return rows;
    }

    synchronized void show(String step) {
        stay();
        shown.put("step", step);
        write();
        shownAt = System.nanoTime();
    }

    /** Waits until what is on the screen now has been there long enough. */
    private void stay() {
        stay(latest(), minMillis);
    }

    /** Waits until what is on the screen now has been there for {@code millis}. */
    synchronized void stayFor(long millis) {
        stay(latest(), millis);
    }

    private long latest() {
        long last = shownAt;
        for (long at : changedAt.values()) {
            last = at - last > 0 ? at : last;
        }
        return last;
    }

    /** Others can go on while this waits. */
    private void stay(long since, long millis) {
        try {
            long left;
            while ((left = millis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)) > 0) {
                wait(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** In one move, so the page never reads half a file. Never stops the update: this is only something to look at. */
    private void write() {
        write(file, file.resolveSibling(PART), shown);
    }

    /** @param part the file while it is being written */
    static void write(Path file, Path part, Map<String, Object> shown) {
        try {
            Files.createDirectories(file.getParent());
            Files.write(part, Json.write(shown).getBytes(StandardCharsets.UTF_8));
            for (int i = 0; ; i++) {
                try {
                    Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (IOException e) {
                    // Windows does not replace a file at the moment that the page reads it.
                    if (i == 20) {
                        throw e;
                    }
                    Thread.sleep(10);
                }
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("screen: could not write " + file + " (" + e + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Also what {@link UpdateNotice} says: this is called when the launcher was made again. */
    static void clear(Path components) {
        UpdateNotice.clear(components);
        try {
            Files.deleteIfExists(components.resolve(PART));
            Files.deleteIfExists(components.resolve(FILE));
        } catch (IOException e) {
            // The next update writes a new one.
        }
    }
}
