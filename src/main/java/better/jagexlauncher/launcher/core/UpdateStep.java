package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adds our steps to the launcher's own update, so that everything that was added is still there afterwards.
 *
 * <p>The launcher updates itself with {@code selfupdate.yaml}. It shows its update screen and downloads the new version
 * ({@code updateDownload}). Our steps around that do everything there is to wait for:
 * <ul>
 * <li>{@code fetchComponents} runs {@code fetchUpdates}: our own downloads;
 * <li>{@code prepareComponents} runs {@code prepareUpdate}: it makes the new launcher, with the components, beside the old one;
 * <li>{@code closeForComponents} closes the launcher when that worked. {@link SwapUpdate} then replaces the files and starts
 * the new one, and the launcher's own steps after this one are not done.
 * </ul>
 *
 * <p>Otherwise the launcher goes on as it always did: it starts a copy of itself, which shows a small window, replaces the
 * files ({@code applyUpdate}) and starts the new launcher ({@code applyRelaunch}). Our step {@code applyComponents} goes
 * between those two and runs {@code reapply} on the new exe.
 *
 * <p>The launcher's own steps are not changed. It waits for ours, but ignores their failure, so without Java or the engine the
 * update still finishes, with a stock launcher.
 *
 * <p>{@code checkComponents} runs {@code checkUpdates}, which stays for as long as the launcher is open. It is in {@code state},
 * where the launcher looks for its own updates: when it starts, and every hour after that. The launcher does not wait for it.
 *
 * <p>The new launcher gets the steps as well, for the next update.
 */
final class UpdateStep {

    static final String YAML = "selfupdate.yaml";
    private static final String MESSAGE = "update-message.json";
    private static final String NAME = "applyComponents";
    private static final String FETCH = "fetchComponents";
    private static final String CHECK = "checkComponents";
    private static final String PREPARE = "prepareComponents";
    private static final String CLOSE = "closeForComponents";
    /**
     * The launcher's page asks "What would you like to do?" when the launcher closes, except after a step with
     * {@code updateRestart} in its name.
     */
    private static final String RESTART = "updateRestartForComponents";
    private static final String STOP = "stopForComponents";
    /** For a program that stays: without these, Java reserves a part of all memory of the PC, which can be 1 GB. */
    private static final String SMALL = "-XX:+UseSerialGC -Xms8m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20"
        + " -XX:TieredStopAtLevel=1 ";
    private static final String NAMES = "(?:" + String.join("|", NAME, FETCH, CHECK, PREPARE, CLOSE, RESTART, STOP) + ")";
    private static final Pattern OURS_IN_LIST = Pattern.compile("(?m)^[ \\t]*- " + NAMES + "\\r?\\n");
    private static final Pattern OURS = Pattern.compile("(?m)^\\." + NAMES + ":\\r?\\n(?:[ \\t]+.*(?:\\r?\\n|\\z))*");

    private UpdateStep() {}

    static boolean isIn(Map<String, byte[]> entries) {
        byte[] yaml = entries.get(YAML);
        return yaml != null && new String(yaml, StandardCharsets.UTF_8).contains("\n." + NAME + ":");
    }

    /**
     * Adds the steps to {@code entries}, or brings them up to date.
     *
     * @param javaw the Java that runs the engine
     * @param engine the engine's own copy of its jar
     * @param home the folder of the component records
     * @return whether the launcher runs {@code reapply} now after an update
     */
    static boolean edit(Map<String, byte[]> entries, Path javaw, Path engine, Path home) {
        byte[] raw = entries.get(YAML);
        if (raw == null) {
            System.out.println("component: the launcher has no " + YAML + "; its next update removes the components");
            return false;
        }
        String yaml = new String(raw, StandardCharsets.UTF_8);
        // The launcher starts the Java with these, which cannot read every letter there.
        javaw = ShortPath.of(javaw);
        engine = ShortPath.of(engine);
        home = ShortPath.of(home);
        yaml = OURS.matcher(OURS_IN_LIST.matcher(yaml).replaceAll("")).replaceAll("");
        String all = javaw + " " + engine + " " + home;
        String program = "\"-Dbetterjagexlauncher.installDir=" + home + "\" -cp \"" + engine + "\""
            + " better.jagexlauncher.launcher.LauncherPatcher ";
        String changed = all.contains("{") ? null
            : insert(yaml, NAME, "applyRelaunch", javaw, program + "reapply \"{env:SU_RELAUNCH_EXE}\"", true);
        if (changed == null) {
            System.out.println("component: cannot add a step to the launcher's update; its next update removes"
                + " the components");
            return false;
        }
        String withFetch = insert(changed, FETCH, "updateDownload", javaw, program + "fetchUpdates \"{updateDirectory}\"", true);
        if (withFetch == null) {
            System.out.println("component: cannot add the download step to the launcher's update; there will be no new"
                + " versions of the components");
        }
        changed = withFetch == null ? changed : withFetch;
        String withPrepare = insert(changed, PREPARE, "updateCopyHost-\\{systemShortName\\}", "updateCopyHost-win", javaw,
            program + "prepareUpdate " + PrepareUpdate.ARGUMENTS, true);
        withPrepare = withPrepare == null ? null : insertClose(withPrepare);
        if (withPrepare == null) {
            System.out.println("component: cannot add the preparation to the launcher's update; it will replace its files"
                + " itself");
        }
        changed = withPrepare == null ? changed : withPrepare;
        String withCheck = insert(changed, CHECK, "skipSelfUpdateCheck", javaw,
            SMALL + program + "checkUpdates \"{modulePath}\"", false);
        if (withCheck == null) {
            System.out.println("component: cannot add the check to the launcher's start; new versions of the components"
                + " come with its next update");
        }
        entries.put(YAML, (withCheck == null ? changed : withCheck).getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /** {@code yaml} with step {@code name} before {@code next}, or null when it has no {@code next}. */
    private static String insert(String yaml, String name, String next, Path javaw, String arguments,
                                 boolean wait) {
        return insert(yaml, name, next, next, javaw, arguments, wait);
    }

    /** As above, for a step that has another name where it is described than in the list. {@code listed} is a pattern. */
    private static String insert(String yaml, String name, String listedAs, String next, Path javaw, String arguments,
                                 boolean wait) {
        Matcher inList = Pattern.compile("(?m)^([ \\t]*)- " + listedAs + "(\\r?\\n)").matcher(yaml);
        if (!inList.find()) {
            return null;
        }
        String eol = inList.group(2);
        String listed = yaml.substring(0, inList.start()) + inList.group(1) + "- " + name + eol
            + yaml.substring(inList.start());
        Matcher step = Pattern.compile("(?m)^\\." + next + ":").matcher(listed);
        if (!step.find()) {
            return null;
        }
        return listed.substring(0, step.start()) + String.join(eol,
            "." + name + ":",
            "  type: launch",
            "  path: " + quote(javaw.toString()),
            "  arguments: " + quote(arguments),
            "  elevationRights: user",
            wait ? "  waitForExit: true" + eol + "  ignoreError: true" : "  ignoreError: true",
            "  progressWeight: 0",
            "") + listed.substring(step.start());
    }

    /** Closes the launcher after {@link #PREPARE} when everything is ready; null when the launcher cannot do that. */
    private static String insertClose(String yaml) {
        Matcher prepare = Pattern.compile("(?m)^([ \\t]*)- " + PREPARE + "(\\r?\\n)").matcher(yaml);
        if (!prepare.find() || !yaml.contains("\n    SU_REMOTE_DIGEST:") || !yaml.contains("  type: shutdown")) {
            return null;
        }
        String eol = prepare.group(2);
        String listed = yaml.substring(0, prepare.end()) + prepare.group(1) + "- " + CLOSE + eol + yaml.substring(prepare.end());
        int step = listed.indexOf("\n." + PREPARE + ":") + 1;
        return listed.substring(0, step) + String.join(eol,
            "." + CLOSE + ":",
            "  type: fileExists",
            "  path: \"{pathJoin:{updateDirectory}," + PrepareUpdate.READY + "}\"",
            "  exists: " + RESTART,
            "  progressWeight: 0",
            "." + RESTART + ":",
            "  type: queue",
            "  actions:",
            "    - " + STOP,
            "  progressWeight: 0",
            "." + STOP + ":",
            "  type: shutdown",
            "  progressWeight: 0",
            "") + listed.substring(step);
    }

    /** Adds our part to the launcher's update screen, and our own message; see {@link UpdateScreen} and {@link UpdateNotice}. */
    static void addMessage(Map<String, byte[]> entries, Path home) {
        String page = Datastore.findBundle(entries);
        if (page == null) {
            return;
        }
        String js = new String(entries.get(page), StandardCharsets.UTF_8);
        String changed = RuleEngine.apply(js, RulesRepository.parseRules(RulesRepository.loadText(MESSAGE)),
            Map.of("file", path(home, UpdateScreen.FILE), "notice", path(home, UpdateNotice.FILE)), new StringBuilder());
        if (!changed.equals(js)) {
            entries.put(page, changed.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String path(Path home, String file) {
        // In a rule's template a $ stands for a part of what was found.
        return Json.write(home.resolve("components").resolve(file).toString()).replace("$", "\\u0024");
    }

    private static String quote(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    /**
     * The {@code javaw.exe} to run the engine with after an update: of a client's folder, else the one running
     * now, else one installed on this PC. Null when there is none.
     *
     * @param clientDirs folders of the installed clients
     * @param leaving folder of the client that is being removed, or null
     */
    static Path findJavaw(List<Path> clientDirs, Path leaving) {
        for (Path dir : clientDirs) {
            Path javaw = dir.resolve("jre/bin/javaw.exe").normalize();
            if (Files.isRegularFile(javaw)) {
                return javaw;
            }
        }
        Path running = Paths.get(System.getProperty("java.home"), "bin", "javaw.exe").toAbsolutePath().normalize();
        if (Files.isRegularFile(running) && (leaving == null || !running.startsWith(leaving))) {
            return running;
        }
        String home = System.getenv("JAVA_HOME");
        String path = System.getenv("PATH");
        String folders = (home == null || home.isEmpty() ? "" : home + "\\bin;") + (path == null ? "" : path);
        for (String folder : folders.split(";")) {
            try {
                Path javaw = Paths.get(folder.trim(), "javaw.exe").toAbsolutePath().normalize();
                if (!folder.trim().isEmpty() && Files.isRegularFile(javaw)
                        && (leaving == null || !javaw.startsWith(leaving))) {
                    return javaw;
                }
            } catch (java.nio.file.InvalidPathException e) {
                // Not a folder name; try the next one.
            }
        }
        return null;
    }
}
