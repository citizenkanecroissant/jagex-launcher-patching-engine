package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The message on the update screen must use the minified names of the launcher build it is added to. */
class UpdateMessageTest {

    private static final String SCREEN = "switch(f(),%4$s){case %5$s.CHECKING:v=n(\"updateChecking\");break}return"
        + " %1$s.jsxs(p,{children:[%1$s.jsx(b,{})";
    private static final String ROW = ",%1$s.jsx(%2$s,{alignItems:\"center\",justifyContent:\"center\",children:"
        + "%1$s.jsx(%2$s.Item,{columnConfig:{base:4},children:%1$s.jsx(%3$s,{style:{minHeight:\"24px\"},children:g})})})";
    private static final String HOST = "const f=e=>new Promise(t=>{%6$s.readTextFromFile(e,n=>{t(n)})});";
    private static final String MESSAGE_START = ",%4$s===%5$s.INSTALLING&&%1$s.jsx(%2$s,{alignItems:\"center\",justifyContent:"
        + "\"center\",children:%1$s.jsx(%2$s.Item,{columnConfig:{base:8},children:%1$s.jsx(%3$s,{align:\"center\","
        + "children:%1$s.jsx(\"span\",{ref:window.updateScreen||(";
    private static final String MESSAGE_END = ",children:\"Your plugins are being updated too...\"})})})})/*update-message*/]})";

    @Test
    void takesTheNamesFromThePage() {
        for (Object[] names : new Object[][] {{"y", "Nr", "sn", "r", "ns", "Fe"}, {"$a", "Q1", "_t", "$b", "$$", "$F"}}) {
            String page = String.format(HOST + SCREEN + ROW, names);
            String changed = apply(page + "]})");
            assertTrue(changed.startsWith(page + String.format(MESSAGE_START, names)), changed);
            assertTrue(changed.endsWith(MESSAGE_END), changed);
            assertTrue(changed.contains("const host=" + names[5] + ",file=\"C:\\\\it\\u0024 home\\\\components\\\\update-screen.json\""
                + ",notice=\"C:\\\\it\\u0024 home\\\\components\\\\update-notice.json\";"),
                changed);
            assertFalse(changed.contains("{{") || changed.contains("%%"), changed);
            assertEquals(changed, apply(changed), "a second time changes nothing");
        }
    }

    /** The screen then only has the text. */
    @Test
    void worksWithoutAWayToReadTheFile() {
        String changed = apply(String.format(SCREEN + ROW, "y", "Nr", "sn", "r", "ns") + "]})");
        assertTrue(changed.contains("const host=null,"), changed);
        assertTrue(changed.endsWith(MESSAGE_END), changed);
    }

    @Test
    void saysWhatHappens(@TempDir Path folder) throws Exception {
        Map<String, Object> plugin = new HashMap<>(Map.of("id", "a", "name", "A \"b\"", "version", "1.0.0", "next", "1.0.1"));
        new UpdateScreen(folder).versions(Map.of("plugins", List.of(plugin))).list(folder.resolve("list.json")).show("One");
        new UpdateScreen(folder).launcher("3").results(List.of(), "3", true).show("Two");
        Map<String, Object> shown = Json.object(Files.readString(folder.resolve(UpdateScreen.FILE)));
        assertEquals("Two", shown.get("step"));
        assertEquals(folder.resolve("list.json").toString(), shown.get("list"));
        assertEquals("works with 3", ((Map<?, ?>) ((List<?>) shown.get("plugins")).get(0)).get("note"));
        new UpdateScreen(folder).results(List.of("a"), "3", true).show("Two");
        assertTrue(Files.readString(folder.resolve(UpdateScreen.FILE)).contains("does not work with 3 yet"));
        UpdateScreen.clear(folder);
        assertFalse(Files.exists(folder.resolve(UpdateScreen.FILE)));
        new UpdateScreen(folder.resolve(UpdateScreen.FILE).resolve("x")).show("a folder that cannot be made");
    }

    /** The script as it is in the page, in Node with an imitation of the page; see {@code update-screen-test.js}. */
    @Test
    void drawsTheRowsWithTheirIcons(@TempDir Path folder) throws Exception {
        String changed = apply(String.format(HOST + SCREEN + ROW, "y", "Nr", "sn", "r", "ns", "Fe") + "]})");
        String start = "{ref:";
        String script = changed.substring(changed.indexOf(start) + start.length(), changed.indexOf(MESSAGE_END));
        runInNode("/update-screen-test.js", script, folder);
    }

    /** The card about our own updates; see {@code update-notice-test.js}. */
    @Test
    void showsTheCard(@TempDir Path folder) throws Exception {
        String page = String.format(HOST + SCREEN + ROW + "]})", "y", "Nr", "sn", "r", "ns", "Fe")
            + ";function a(){}(async()=>await b())()});export default c();";
        String changed = apply(page);
        int start = changed.indexOf(";try{(window.updateScreen||(");
        String end = ").notice()}catch(e){}/*update-notice*/});export default c();";
        assertTrue(start > 0 && changed.substring(0, start).endsWith("function a(){}(async()=>await b())()")
            && changed.endsWith(end) && changed.contains("/*update-message*/"), changed);
        assertEquals(changed, apply(changed), "a second time changes nothing");
        String script = changed.substring(start, changed.indexOf("/*update-notice*/"));
        // Outside the test an error must not stop the launcher.
        runInNode("/update-notice-test.js", script.replace("catch(e){}/*", "finally{}/*"), folder);
    }

    /** The page still has the script of an older engine when only the engine is newer. */
    @Test
    void addsTheCardToAPageOfAnOlderEngine() {
        String older = String.format(HOST, "", "", "", "", "", "$F") + "const host=$F;host.readTextFromFile(p,u);/*update-message*/"
            + "(async()=>await b())()});export default c();";
        String changed = apply(older);
        assertTrue(changed.contains("const host=$F,file=") && changed.contains("/*update-notice*/"), changed);
    }

    private void runInNode(String name, String script, Path folder) throws Exception {
        Path file = Files.writeString(folder.resolve("script.js"), script);
        Path test = Path.of(getClass().getResource(name).toURI());
        Path output = folder.resolve("output.txt");
        Process node = new ProcessBuilder("node", test.toString(), file.toString()).redirectErrorStream(true)
            .redirectOutput(output.toFile()).start();
        assertTrue(node.waitFor(60, TimeUnit.SECONDS), "it does not stop");
        assertEquals(0, node.exitValue(), Files.readString(output));
    }

    @Test
    void skipsAnUpdateScreenItDoesNotKnow() {
        String other = String.format(SCREEN + ROW, "y", "Nr", "sn", "r", "ns").replace("24px", "20px");
        assertEquals(other, apply(other));
    }

    private static String apply(String page) {
        Map<String, byte[]> entries = new HashMap<>();
        entries.put("assets/index-test.js", page.getBytes(StandardCharsets.UTF_8));
        UpdateStep.addMessage(entries, Path.of("C:\\it$ home"));
        return new String(entries.get("assets/index-test.js"), StandardCharsets.UTF_8);
    }
}
