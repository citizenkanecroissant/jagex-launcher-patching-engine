package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The step in the launcher's own update that adds the components again. */
class UpdateStepTest {

    private static final String STOCK = ".apply:\n  type: progress\n  actions:\n    - applyUpdate\n    - applyRelaunch\n"
        + "\n.applyUpdate:\n  type: repositorySync\n\n.applyRelaunch:\n  type: launch\n  waitForVisible: true\n";
    private static final Path ENGINE = Path.of("C:/Users/O'Neil/components/launcher-patcher.jar");

    private static Map<String, byte[]> entries(String yaml) {
        Map<String, byte[]> entries = new HashMap<>();
        entries.put("selfupdate.yaml", yaml.getBytes(StandardCharsets.UTF_8));
        return entries;
    }

    private static String yaml(Map<String, byte[]> entries) {
        return new String(entries.get("selfupdate.yaml"), StandardCharsets.UTF_8);
    }

    @Test
    void goesBetweenTheUpdateAndTheRestart() {
        Map<String, byte[]> entries = entries(STOCK);
        assertFalse(UpdateStep.isIn(entries));
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        String yaml = yaml(entries);
        assertTrue(UpdateStep.isIn(entries));
        assertTrue(yaml.contains("    - applyUpdate\n    - applyComponents\n    - applyRelaunch\n"), yaml);
        assertTrue(yaml.contains("O''Neil"), yaml);
        assertTrue(yaml.endsWith("  progressWeight: 0\n.applyRelaunch:\n  type: launch\n  waitForVisible: true\n"), yaml);
    }

    @Test
    void downloadsBeforeTheLauncherDoes() {
        Map<String, byte[]> entries = entries(STOCK + "\n.updateActions:\n  actions:\n    - updateSession\n    - updateDownload\n"
            + ".updateDownload:\n  type: repositorySync\n");
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        String yaml = yaml(entries);
        assertTrue(yaml.contains("    - updateSession\n    - fetchComponents\n    - updateDownload\n.fetchComponents:\n"), yaml);
        assertTrue(yaml.contains("LauncherPatcher fetchUpdates \"{updateDirectory}\"'\n"), yaml);
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertEquals(yaml, yaml(entries));
    }

    @Test
    void checksWhenTheLauncherStartsWithoutLettingItWait() {
        Map<String, byte[]> entries = entries(STOCK + "\n.state:\n  actions:\n    - cleanUp\n    - skipSelfUpdateCheck\n"
            + ".skipSelfUpdateCheck:\n  type: stringCompare\n");
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        String yaml = yaml(entries);
        assertTrue(yaml.contains("    - cleanUp\n    - checkComponents\n    - skipSelfUpdateCheck\n.checkComponents:\n"), yaml);
        String step = yaml.substring(yaml.indexOf("\n.checkComponents:"), yaml.indexOf("\n.skipSelfUpdateCheck:"));
        assertTrue(step.contains("checkUpdates \"{modulePath}\"'\n  elevationRights: user\n  ignoreError: true\n"), step);
        assertFalse(step.contains("waitForExit"), step);
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertEquals(yaml, yaml(entries));
    }

    @Test
    void closesTheLauncherWhenTheNewOneIsReady() {
        String own = "    - updateCopyHost-{systemShortName}\n    - updateRestart-{systemShortName}\n";
        String steps = ".updateEnvironment:\n  keyValuePairs:\n    SU_REMOTE_DIGEST: x\n.updateCopyHost-win:\n  type: fileCopy\n"
            + ".updateShutdown:\n  type: shutdown\n";
        Map<String, byte[]> entries = entries(STOCK + "\n.updateActions:\n  actions:\n" + own + steps);
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        String yaml = yaml(entries);
        assertTrue(yaml.contains("    - prepareComponents\n    - closeForComponents\n" + own), yaml);
        assertTrue(yaml.contains("LauncherPatcher prepareUpdate \"{env:SU_TARGET_DIR}.\" "), yaml);
        assertTrue(yaml.contains("  path: \"{pathJoin:{updateDirectory},components-ready}\"\n  exists: updateRestartForComponents\n"), yaml);
        assertTrue(yaml.contains(".updateRestartForComponents:\n  type: queue\n  actions:\n    - stopForComponents\n"), yaml);
        assertTrue(yaml.contains(".stopForComponents:\n  type: shutdown\n"), yaml);
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertEquals(yaml, yaml(entries));

        // A launcher that does not say what its update needs does all of it itself.
        entries = entries(STOCK + "\n.updateActions:\n  actions:\n" + own + steps.replace("SU_REMOTE_DIGEST", "OTHER"));
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertFalse(yaml(entries).contains("prepareComponents"), yaml(entries));
        assertTrue(yaml(entries).contains("applyComponents"), yaml(entries));
    }

    @Test
    void startsTheLauncherAsThePlayerDid() {
        List<String> told = List.of("C:/launcher/.", "C:/temp", "C:/data/list.json", "0a", "C:/launcher/JagexLauncher.exe");
        List<String> arguments = new ArrayList<>(told);
        arguments.add("{env:SU_RELAUNCH_ARG}");
        PrepareUpdate.Update update = new PrepareUpdate.Update(arguments);
        assertEquals(List.of("C:/launcher/JagexLauncher.exe"), update.start);
        assertEquals(Path.of("C:/launcher").toAbsolutePath(), update.target);
        arguments.set(5, "--one");
        arguments.add("two three");
        assertEquals(List.of("C:/launcher/JagexLauncher.exe", "--one", "two three"), new PrepareUpdate.Update(arguments).start);
        arguments.set(1, "{env:SU_UPDATE_DIR}");
        assertThrows(IllegalArgumentException.class, () -> new PrepareUpdate.Update(arguments));
        assertThrows(IllegalArgumentException.class, () -> new PrepareUpdate.Update(told.subList(0, 4)));
    }

    @Test
    void isReplacedNotAddedTwice() {
        Map<String, byte[]> once = entries(STOCK.replace("\n", "\r\n"));
        UpdateStep.edit(once, Path.of("C:/new/javaw.exe"), ENGINE, Path.of("C:/home"));
        Map<String, byte[]> twice = entries(STOCK.replace("\n", "\r\n"));
        UpdateStep.edit(twice, Path.of("C:/old/javaw.exe"), ENGINE, Path.of("C:/home"));
        UpdateStep.edit(twice, Path.of("C:/new/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertArrayEquals(once.get("selfupdate.yaml"), twice.get("selfupdate.yaml"));
    }

    @Test
    void leavesAnUnknownWorkflowAlone() {
        Map<String, byte[]> entries = entries(".apply:\n  actions:\n    - somethingElse\n");
        UpdateStep.edit(entries, Path.of("C:/a/javaw.exe"), ENGINE, Path.of("C:/home"));
        assertEquals(".apply:\n  actions:\n    - somethingElse\n", yaml(entries));
    }
}
