package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The {@code names} of a ruleset: what the launcher calls the functions and variables that the rules need. Its build
 * tool picks other short names for them in every version, so each one is looked up in the page.
 *
 * <p>A name has one or more ways to find it. A way that finds nothing is skipped, so the page can change in one place
 * without breaking the rules. We never guess: when a way finds several different names, or two ways do not agree, the
 * name counts as not found.
 */
final class Names {

    /** A name and the ways to find it. An optional one that is nowhere becomes {@code null} in the inserted code. */
    static final class Name {
        final String name;
        final boolean optional;
        final List<Rule.Capture> ways;

        Name(String name, boolean optional, List<Rule.Capture> ways) {
            this.name = name;
            this.optional = optional;
            this.ways = ways;
        }
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([\\w$]+)}}");

    private final Map<String, Name> known = new LinkedHashMap<>();
    private final String page;
    private final Map<String, String> vars;
    private Map<String, String> found;
    private final Map<String, String> problems = new LinkedHashMap<>();
    private final List<String> warnings = new ArrayList<>();

    Names(String page, List<Rule> rules, Map<String, String> vars) {
        this.page = page;
        this.vars = vars;
        for (Rule r : rules) {
            for (Name n : r.names) {
                known.put(n.name, n);
            }
        }
    }

    /**
     * The names that are used in {@code texts}, with what the launcher calls them.
     *
     * @throws IllegalStateException when one of them could not be found; the message lists all of those
     */
    Map<String, String> usedIn(List<String> texts) {
        Set<String> used = new LinkedHashSet<>();
        for (String text : texts) {
            if (text != null) {
                Matcher m = PLACEHOLDER.matcher(text);
                while (m.find()) {
                    if (known.containsKey(m.group(1))) {
                        used.add(m.group(1));
                    }
                }
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        if (used.isEmpty()) {
            return out;
        }
        findAll();
        List<String> missing = new ArrayList<>();
        for (String name : used) {
            if (problems.containsKey(name)) {
                missing.add("name " + name + ": " + problems.get(name));
                continue;
            }
            String value = found.get(name);
            for (Map.Entry<String, String> other : out.entrySet()) {
                if (other.getValue().equals(value) && !"null".equals(value)) {
                    missing.add("names " + other.getKey() + " and " + name + " are the same: " + value);
                }
            }
            out.put(name, value);
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(String.join("; ", missing));
        }
        return out;
    }

    /** Checks that the page has all of {@code fields} as whole words. Rules can add them, so this uses the original page. */
    void require(List<String> fields) {
        String missing = fields.parallelStream()
            .filter(f -> !Pattern.compile("(?<![\\w$])" + Pattern.quote(f) + "(?![\\w$])").matcher(page).find())
            .collect(Collectors.joining(", "));
        if (!missing.isEmpty()) {
            throw new IllegalStateException("the inserted code needs what the launcher no longer has: " + missing);
        }
    }

    /** Ways that no longer work, for names that another way still finds: the ruleset needs attention soon. */
    List<String> warnings() {
        return warnings;
    }

    /** All at the same time, because each way searches the whole page. */
    private void findAll() {
        if (found != null) {
            return;
        }
        found = new LinkedHashMap<>();
        Map<Rule.Capture, Set<String>> results = known.values().parallelStream().flatMap(n -> n.ways.stream())
            .distinct().collect(Collectors.toConcurrentMap(way -> way, way -> values(page, way, vars)));
        for (Name n : known.values()) {
            Set<String> values = new LinkedHashSet<>();
            List<String> dead = new ArrayList<>();
            boolean unclear = false;
            for (int i = 0; i < n.ways.size(); i++) {
                Set<String> r = results.get(n.ways.get(i));
                values.addAll(r);
                unclear |= r.size() > 1;
                if (r.isEmpty()) {
                    dead.add(String.valueOf(i + 1));
                }
            }
            if (values.size() == 1) {
                found.put(n.name, values.iterator().next());
                if (!dead.isEmpty()) {
                    warnings.add("name " + n.name + ": way " + String.join(", ", dead) + " of " + n.ways.size()
                        + " finds nothing any more");
                }
            } else if (values.isEmpty() && n.optional) {
                found.put(n.name, "null");
                warnings.add("name " + n.name + ": not found, optional");
            } else {
                problems.put(n.name, values.isEmpty() ? "none of its " + n.ways.size() + " ways finds it"
                    : (unclear ? "a way finds more than one: " : "its ways do not agree: ") + String.join(", ", values));
            }
        }
    }

    /** Everything different that {@code way} finds in {@code js}. More than one means that it is not precise enough. */
    static Set<String> values(String js, Rule.Capture way, Map<String, String> vars) {
        Set<String> out = new LinkedHashSet<>();
        if ("fnBefore".equals(way.kind)) {
            // Name of the async function declared closest before the first occurrence of the text.
            int at = js.indexOf(way.literal);
            Matcher m = Pattern.compile("async function ([\\w$]+)\\(").matcher(at < 0 ? "" : js.substring(0, at));
            String last = null;
            while (m.find()) {
                last = m.group(1);
            }
            if (last != null) {
                out.add(last);
            }
            return out;
        }
        Matcher m = RuleEngine.compile(RuleEngine.fill(way.pattern, vars)).matcher(js);
        while (m.find() && out.size() < 5) {
            out.add(m.group(way.group));
        }
        return out;
    }
}
