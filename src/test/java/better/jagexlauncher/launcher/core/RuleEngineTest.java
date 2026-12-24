package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Finding names in more than one way, never guessing, naming all problems, and leaving out a feature. */
class RuleEngineTest {

    private static final String PAGE = "function $a(e){log(\"Saving\")}api={save:$a};start();stop();";
    private static final String TWO_WAYS =
        "\"names\":{\"save\":[\"function ([\\\\w$]+)\\\\(e\\\\)\\\\{log\\\\(\\\"Saving\",\"save:([\\\\w$]+)\"]},";
    private static final String USE = "{\"id\":\"use\",\"marker\":\"/*use*/\",\"pattern\":\"start\\\\(\\\\);\","
        + "\"op\":\"insert-after\",\"template\":\"{{save}}(1)/*use*/;\"}";

    private static String ruleset(String names, String... rules) {
        return "{\"schemaVersion\":1," + names + "\"rules\":[" + String.join(",", rules) + "]}";
    }

    private static String apply(String page, String ruleset, List<String> status) {
        return RuleEngine.apply(page, RulesRepository.parseRules(ruleset), Map.of(), new StringBuilder(), status);
    }

    private static String error(String page, String ruleset) {
        return assertThrows(IllegalStateException.class, () -> apply(page, ruleset, null)).getMessage();
    }

    @Test
    void findsANameWhenOneWayNoLongerWorks() {
        String rules = ruleset(TWO_WAYS, USE);
        String expected = PAGE.replace("start();", "start();$a(1)/*use*/;");
        assertEquals(expected, apply(PAGE, rules, null));
        assertEquals(expected, apply(expected, rules, null), "a second time changes nothing");
        for (String[] change : new String[][] {{"Saving", "Storing"}, {"save:", "store:"}}) {
            List<String> status = new ArrayList<>();
            assertEquals(expected.replace(change[0], change[1]),
                apply(PAGE.replace(change[0], change[1]), rules, status));
            assertTrue(status.stream().anyMatch(s -> s.contains("finds nothing any more")), status.toString());
        }
    }

    @Test
    void anyLabelIsOneTextInThePage() {
        for (String label : List.of("Plain 1", "My \"best\" one", "Client (dev)+", "Cash$1", "back\\")) {
            Map<String, String> vars = RulesRepository.vars("client", label, Config.load());
            String rules = ruleset("", "{\"id\":\"name\",\"pattern\":\"start\\\\(\\\\);\",\"op\":\"insert-after\",\"template\":\"n=\\\"{{label}}\\\";\","
                + "\"postAssert\":\"n=\\\"{{label}}\\\"\"}");
            String page = RuleEngine.apply(PAGE, RulesRepository.parseRules(rules), vars, new StringBuilder(), null);
            String text = page.substring(page.indexOf("n=\"") + 3, page.indexOf("\";stop"));
            assertEquals(label, text.replace("\\x24", "$").replace("\\\"", "\"").replace("\\\\", "\\"));
        }
    }

    @Test
    void neverGuesses() {
        assertTrue(error(PAGE.replace("save:$a", "save:b"), ruleset(TWO_WAYS, USE)).contains("do not agree: $a, b"));
        assertTrue(error(PAGE + "x={save:b};", ruleset(TWO_WAYS, USE)).contains("more than one: $a, b"));
        assertTrue(error("start();", ruleset(TWO_WAYS, USE)).contains("none of its 2 ways"));
        assertTrue(error(PAGE + "start();", ruleset(TWO_WAYS, USE)).contains("[use]"), "two places for one rule");
        assertTrue(error(PAGE, ruleset("\"names\":{\"a\":[\"save:([\\\\w$]+)\"],\"b\":[\"save:([\\\\w$]+)\"]},",
            USE.replace("{{save}}", "{{a}}+{{b}}"))).contains("the same"));
        assertTrue(error(PAGE, ruleset("", USE.replace("\"op\"", "\"captures\":[{\"name\":\"save\",\"pattern\":"
            + "\"([\\\\w$]+)\\\\(\"}],\"op\""))).contains("more than one"));
    }

    @Test
    void usesANameInAPattern() {
        String rule = "{\"id\":\"call\",\"pattern\":\"function {{save}}\\\\(([\\\\w$]+)\\\\)\\\\{\",\"op\":\"insert-after\","
            + "\"template\":\"$1++;\"}";
        assertEquals(PAGE.replace("(e){", "(e){e++;"), apply(PAGE, ruleset(TWO_WAYS, rule), null));
    }

    @Test
    void usesANameInASuffix() {
        assertTrue(apply(PAGE, ruleset(TWO_WAYS, rule("one", "stop", ",\"suffix\":\"{{save}}();\"")), null)
            .contains("/*one*/$a();stop"));
    }

    @Test
    void anOptionalNameBecomesNull() {
        String names = "\"names\":{\"save\":{\"optional\":true,\"find\":[\"gone:([\\\\w$]+)\"]}},";
        assertTrue(apply(PAGE, ruleset(names, USE), null).contains("start();null(1)"));
    }

    @Test
    void stopsWhenAFieldThatTheInsertedCodeUsesIsGone() {
        assertTrue(apply(PAGE, ruleset("", rule("one", "start", ",\"needs\":[\"api\",\"save\"]")), null).contains("/*one*/"));
        String message = error(PAGE, ruleset("", rule("one", "start", ",\"needs\":[\"api\",\"sav\",\"load\"]")));
        assertTrue(message.contains("no longer has: sav, load"), message);
    }

    @Test
    void namesEveryRuleThatDoesNotFit() {
        String message = error(PAGE, ruleset("", rule("one", "gone1", ""), rule("two", "stop", ""), rule("three", "gone3", "")));
        assertTrue(message.startsWith("2 of 3 rules"), message);
        assertTrue(message.contains("[one]") && message.contains("[three]") && !message.contains("[two]"), message);
    }

    @Test
    void leavesOutOnlyTheFeatureThatDoesNotFit() {
        String x = ",\"feature\":\"x\"";
        List<String> status = new ArrayList<>();
        String js = apply(PAGE, ruleset("", rule("one", "start", x), rule("two", "gone", x), rule("three", "stop", "")), status);
        assertFalse(js.contains("/*one*/"), "all rules of the feature are left out");
        assertTrue(js.contains("/*three*/"));
        assertEquals(List.of("one: left out with 'x'", "two: left out with 'x'", "three: applied"), status);
        assertTrue(error(PAGE, ruleset("", rule("one", "gone", x), rule("two", "gone", ""))).startsWith("2 of 2 rules"));
    }

    private static String rule(String id, String pattern, String more) {
        return "{\"id\":\"" + id + "\",\"pattern\":\"" + pattern + "\",\"op\":\"insert-before\",\"template\":\"/*" + id
            + "*/\"" + more + "}";
    }
}
