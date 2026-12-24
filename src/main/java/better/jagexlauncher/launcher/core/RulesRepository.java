package better.jagexlauncher.launcher.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Loads a ruleset and builds the placeholder {@code vars} for a client identity.
 *
 * <p>Resolution mirrors {@link Snippets}: the {@code betterjagexlauncher.rulesDir} system property / env
 * override first (dev iteration without a rebuild), then the classpath copy baked into
 * {@code launcher-patcher.jar} ({@code patch-rules.json}).
 */
public final class RulesRepository {

    /** Default classpath ruleset. */
    public static final String DEFAULT_RESOURCE = "patch-rules.json";

    private RulesRepository() {}

    /** Dev override directory mirroring the resources layout, or {@code null}. */
    private static Path rulesDir() {
        String prop = System.getProperty("betterjagexlauncher.rulesDir");
        if (prop == null || prop.isEmpty()) {
            prop = System.getenv("BETTERJAGEXLAUNCHER_RULES_DIR");
        }
        return (prop == null || prop.isEmpty()) ? null : Paths.get(prop);
    }

    /** Reads the ruleset JSON text (override dir first, then classpath). */
    public static String loadText(String resource) {
        Path dir = rulesDir();
        if (dir != null) {
            Path root = dir.toAbsolutePath().normalize();
            Path f = root.resolve(resource).normalize();
            if (!f.startsWith(root)) {
                throw new IllegalArgumentException("ruleset path escapes rules dir: " + resource);
            }
            if (Files.isRegularFile(f)) {
                try {
                    return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException("ruleset unreadable in " + dir, e);
                }
            }
        }
        try (InputStream in = RulesRepository.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("ruleset resource not found: " + resource);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("ruleset unreadable", e);
        }
    }

    /** Parses the bundled default ruleset into {@link Rule} objects (order preserved). */
    public static List<Rule> loadDefault() {
        return parseRules(loadText(DEFAULT_RESOURCE));
    }

    /** Parses ruleset JSON text into {@link Rule} objects; validates schemaVersion. */
    @SuppressWarnings("unchecked")
    public static List<Rule> parseRules(String json) {
        Map<String, Object> doc = Json.object(json);
        Object sv = doc.get("schemaVersion");
        if (!(sv instanceof Number) || ((Number) sv).intValue() != 1) {
            throw new IllegalStateException("unsupported ruleset schemaVersion: " + sv);
        }
        List<Object> rules = (List<Object>) doc.get("rules");
        if (rules == null) {
            throw new IllegalStateException("ruleset has no 'rules' array");
        }
        List<Names.Name> names = names(doc.get("names"));
        List<Rule> out = new ArrayList<>();
        for (Object o : rules) {
            Map<String, Object> m = (Map<String, Object>) o;
            String id = (String) m.get("id");
            if (id == null || id.isEmpty()) {
                throw new IllegalStateException("rule without id: " + m);
            }
            Rule.Builder b = new Rule.Builder()
                .id(id)
                .marker((String) m.get("marker"))
                .pattern((String) m.get("pattern"))
                .match((String) m.get("match"))
                .requireUnique(bool(m, id, "requireUnique"))
                .optional(bool(m, id, "optional"))
                .op((String) m.get("op"))
                .template((String) m.get("template"))
                .snippet((String) m.get("snippet"))
                .suffix((String) m.get("suffix"))
                .afterChar((String) m.get("afterChar"))
                .regionFrom((String) m.get("regionFrom"))
                .regionBalanced(bool(m, id, "regionBalanced"))
                .atEnd(bool(m, id, "atEnd"))
                .beforeLast((String) m.get("beforeLast"))
                .appendIfAbsent((String) m.get("appendIfAbsent"))
                .appendGuard((String) m.get("appendGuard"))
                .valueStartsWith((String) m.get("valueStartsWith"))
                .valueContains((String) m.get("valueContains"))
                .postAssert((String) m.get("postAssert"))
                .feature((String) m.get("feature"))
                .names(names);
            Object rc = m.get("requireCount");
            if (rc != null) {
                if (!(rc instanceof Number)) {
                    throw new IllegalStateException("rule " + id + ": requireCount must be a number");
                }
                b.requireCount(((Number) rc).intValue());
            }
            Object tk = m.get("tokens");
            if (tk != null) {
                if (!(tk instanceof Map)) {
                    throw new IllegalStateException("rule " + id + ": tokens must be an object");
                }
                Map<String, String> tokens = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) tk).entrySet()) {
                    tokens.put(e.getKey(), (String) e.getValue());
                }
                b.tokens(tokens);
            }
            Object nd = m.get("needs");
            if (nd != null) {
                if (!(nd instanceof List)) {
                    throw new IllegalStateException("rule " + id + ": needs must be an array");
                }
                List<String> needs = new ArrayList<>();
                for (Object need : (List<Object>) nd) {
                    needs.add((String) need);
                }
                b.needs(needs);
            }
            Object rn = m.get("rename");
            if (rn != null) {
                if (!(rn instanceof List)) {
                    throw new IllegalStateException("rule " + id + ": rename must be an array");
                }
                List<String[]> rename = new ArrayList<>();
                for (Object pair : (List<Object>) rn) {
                    if (!(pair instanceof List) || ((List<?>) pair).size() != 2) {
                        throw new IllegalStateException("rule " + id + ": rename entry must be [from, to]");
                    }
                    List<?> p = (List<?>) pair;
                    rename.add(new String[] { (String) p.get(0), (String) p.get(1) });
                }
                b.rename(rename);
            }
            Object caps = m.get("captures");
            if (caps != null) {
                if (!(caps instanceof List)) {
                    throw new IllegalStateException("rule " + id + ": captures must be an array");
                }
                List<Rule.Capture> captures = new ArrayList<>();
                for (Object co : (List<Object>) caps) {
                    Map<String, Object> cm = (Map<String, Object>) co;
                    String cname = (String) cm.get("name");
                    if (cname == null || cname.isEmpty()) {
                        throw new IllegalStateException("rule " + id + ": capture without name: " + cm);
                    }
                    Object cg = cm.get("group");
                    captures.add(new Rule.Capture(
                        cname,
                        (String) cm.get("pattern"),
                        cg instanceof Number ? ((Number) cg).intValue() : null,
                        Boolean.TRUE.equals(cm.get("optional")),
                        (String) cm.get("kind"),
                        (String) cm.get("literal")));
                }
                b.captures(captures);
            }
            out.add(b.build());
        }
        return out;
    }

    /**
     * Reads {@code names}: each name with a list of ways, or with {@code {"optional": true, "find": [ways]}}. A way is a
     * pattern whose first group is the name, or {@code {"pattern": ..., "group": n}}.
     */
    @SuppressWarnings("unchecked")
    private static List<Names.Name> names(Object o) {
        List<Names.Name> out = new ArrayList<>();
        if (o == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
            Object v = e.getValue();
            boolean optional = v instanceof Map && Boolean.TRUE.equals(((Map<String, Object>) v).get("optional"));
            Object find = v instanceof Map ? ((Map<String, Object>) v).get("find") : v;
            if (!(find instanceof List) || ((List<?>) find).isEmpty()) {
                throw new IllegalStateException("name " + e.getKey() + ": needs a list of ways to find it");
            }
            List<Rule.Capture> ways = new ArrayList<>();
            for (Object way : (List<Object>) find) {
                Map<String, Object> w = way instanceof Map ? (Map<String, Object>) way : Map.of("pattern", way);
                Object group = w.get("group");
                Pattern.compile((String) w.get("pattern"));
                ways.add(new Rule.Capture(e.getKey(), (String) w.get("pattern"),
                    group instanceof Number ? ((Number) group).intValue() : null, false, null, null));
            }
            out.add(new Names.Name(e.getKey(), optional, ways));
        }
        return out;
    }

    /** Reads an optional boolean field, rejecting non-boolean values. */
    private static boolean bool(Map<String, Object> m, String ruleId, String key) {
        Object v = m.get(key);
        if (v == null) {
            return false;
        }
        if (!(v instanceof Boolean)) {
            throw new IllegalStateException("rule " + ruleId + ": " + key + " must be a boolean");
        }
        return (Boolean) v;
    }

    /**
     * Rejects a client id the rules cannot inject: it becomes an unquoted object key and, uppercased,
     * an enum member, so e.g. a hyphen would leave the launcher with an unparsable bundle.
     */
    public static void requireValidClientId(String clientId) {
        if (clientId == null || !clientId.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            throw new IllegalArgumentException("invalid client id '" + clientId
                + "': use only letters, digits, _ and $, and do not start with a digit");
        }
    }

    /**
     * Builds the placeholder map for a client identity: {@code {{clientId}}}, {@code {{label}}},
     * {@code {{member}}}, {@code {{anchor}}}, {@code {{anchorId}}}, {@code {{siblings}}} and
     * {@code {{shortCode}}}. {@code siblings} is a pattern for the launcher's own clients in a list of names:
     * each configured sibling id {@code Pattern.quote}-wrapped followed by {@code :[\w$]+},
     * comma-joined.
     */
    public static Map<String, String> vars(String clientId, String label, Config config) {
        String member = clientId.toUpperCase();
        StringBuilder sib = new StringBuilder();
        for (int k = 0; k < config.siblingClients.size(); k++) {
            if (k > 0) {
                sib.append(',');
            }
            sib.append(Pattern.quote(config.siblingClients.get(k))).append(":[\\w$]+");
        }
        Map<String, String> v = new LinkedHashMap<>();
        v.put("clientId", clientId);
        // As it is written between quotes in the page. The $ would be read as a group of a pattern.
        v.put("label", label.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\x24"));
        v.put("member", member);
        v.put("anchor", config.anchorMember);
        v.put("anchorId", config.anchorId);
        v.put("siblings", sib.toString());
        v.put("shortCode", member.length() > config.shortCodeMaxLen
            ? member.substring(0, config.shortCodeMaxLen) : member);
        return v;
    }
}
