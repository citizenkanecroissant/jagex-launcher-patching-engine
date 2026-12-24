package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Applies a ruleset to the text of the launcher's page. All or nothing: the rules are applied in memory,
 * the {@code postAssert}s are checked on the final text, and a miss throws before anything is written.
 *
 * <p>Placeholders ({@code {{clientId}}} etc.) are substituted from the {@code vars} map (plus
 * the rule's own {@code captures}) before pattern compilation and template application, so one
 * ruleset serves any client identity.
 *
 * <p>Ops: {@code insert-after} / {@code insert-before} / {@code replace} (single match, per
 * {@code match: first|last}), {@code append-to-group} (all matches: the rule's group 1 is
 * followed by the template — e.g. every list of client names), {@code clone} (balanced-brace
 * object-entry clone with literal renames) and at-end positioning ({@code atEnd} /
 * {@code beforeLast}). Templates carry {@code $1..$n} group references with
 * Java {@code appendReplacement} semantics, and may be snippet resources ({@code snippet}) so
 * the injected JS is hot-fixable data like the anchors.
 */
public final class RuleEngine {

    /** In the status of a rule that was left out, because another one of its feature does not fit. */
    static final String LEFT_OUT = ": left out with";

    private RuleEngine() {}

    /**
     * Applies {@code rules} to {@code bundle} in order and returns the patched text.
     *
     * @throws IllegalStateException when a rule's anchor is missing or a postAssert fails —
     *         the caller must discard the patch (launcher left untouched).
     */
    public static String apply(String bundle, List<Rule> rules, Map<String, String> vars,
                               StringBuilder log) {
        return apply(bundle, rules, vars, log, null);
    }

    /**
     * Same as {@link #apply}, plus one {@code "id: applied|skipped"} entry per rule in
     * {@code status} (nullable) — structured per-rule results for the {@code checkRules} CLI
     * without parsing the human log.
     *
     * <p>A rule that does not fit does not stop the others, so the exception names all of them. When only rules with a
     * {@code feature} do not fit, all rules of those features are left out and the rest is applied.
     */
    public static String apply(String bundle, List<Rule> rules, Map<String, String> vars,
                               StringBuilder log, List<String> status) {
        Names names = new Names(bundle, rules, vars);
        Map<String, String> leftOut = new LinkedHashMap<>();
        while (true) {
            StringBuilder passLog = new StringBuilder();
            List<String> passStatus = new ArrayList<>();
            Map<Rule, String> failures = new LinkedHashMap<>();
            String js = applyAllRules(bundle, rules, vars, names, leftOut, passLog, passStatus, failures);
            if (failures.isEmpty()) {
                log.append(passLog);
                for (Map.Entry<String, String> f : leftOut.entrySet()) {
                    System.out.println("  rules: left out '" + f.getKey() + "' (" + f.getValue() + ")");
                }
                if (status != null) {
                    status.addAll(passStatus);
                    status.addAll(names.warnings());
                }
                return js;
            }
            if (failures.keySet().stream().anyMatch(r -> r.feature == null)) {
                throw new IllegalStateException(failures.size() + " of " + rules.size() + " rules do not fit this launcher:"
                    + failures.values().stream().map(f -> "\n    " + f).collect(Collectors.joining()));
            }
            failures.forEach((r, why) -> leftOut.putIfAbsent(r.feature, why));
        }
    }

    /** One round over all rules. What does not fit goes to {@code failures} and changes nothing. */
    private static String applyAllRules(String bundle, List<Rule> rules, Map<String, String> vars, Names names,
                                        Map<String, String> leftOut, StringBuilder log, List<String> status,
                                        Map<Rule, String> failures) {
        String js = bundle;
        // Only rules that ACTUALLY applied are post-asserted: marker-skipped rules carry their
        // marker as the assertion, and optional-absent skips must not fail the run (a graceful
        // skip on an older build is the point of `optional`).
        Map<Rule, Map<String, String>> applied = new LinkedHashMap<>();
        for (Rule r : rules) {
            if (r.feature != null && leftOut.containsKey(r.feature)) {
                log.append(r.id).append("(left out) ");
                status.add(r.id + LEFT_OUT + " '" + r.feature + "'");
                continue;
            }
            String marker = fill(r.marker, vars);
            if (marker != null && js.contains(marker)) {
                log.append(r.id).append("(skip) ");
                status.add(r.id + ": skipped (marker present)");
                continue;
            }
            try {
                Map<String, String> found = names.usedIn(textsOf(r));
                // optional rules whose anchor is simply absent are a SKIP, not fatal; a present-but-broken anchor still
                // fails loudly inside applyOne.
                if (r.optional && r.pattern != null
                        && !compile(fill(r.pattern, forPatterns(vars, found))).matcher(js).find()) {
                    log.append(r.id).append("(skip-absent) ");
                    status.add(r.id + ": skipped (anchor absent, optional)");
                    continue;
                }
                names.require(r.needs);
                js = applyOne(js, r, vars, found);
                applied.put(r, found);
                log.append(r.id).append(" ");
                status.add(r.id + ": applied");
            } catch (RuntimeException e) {
                String why = String.valueOf(e.getMessage());
                failures.put(r, why.startsWith("[") ? why : "[" + r.id + "] " + why);
            }
        }
        // post-asserts over the FINAL text, only for rules that applied (see `applied` above).
        for (Map.Entry<Rule, Map<String, String>> a : applied.entrySet()) {
            Rule r = a.getKey();
            if (r.postAssert != null) {
                String pa = fill(r.postAssert, forPatterns(vars, a.getValue()));
                if (!compile(pa).matcher(js).find()) {
                    failures.put(r, "[" + r.id + "] postAssert failed: " + pa);
                }
            }
        }
        return js;
    }

    /**
     * A pattern that starts with a whole name only starts matching at the beginning of one. Otherwise every letter of
     * every name in the page would be tried, which takes about ten times as long.
     */
    static Pattern compile(String pattern) {
        return Pattern.compile(pattern.startsWith("([\\w$]+)") || pattern.startsWith("[\\w$]+")
            ? "(?<![\\w$])" + pattern : pattern);
    }

    /** Every text of {@code r} in which a name can be used. */
    private static List<String> textsOf(Rule r) {
        List<String> out = new ArrayList<>();
        out.add(r.pattern);
        out.add(r.template);
        out.add(r.postAssert);
        out.add(r.regionFrom);
        out.add(r.suffix);
        if (r.snippet != null) {
            out.add(Snippets.load(r.snippet));
        }
        if (r.tokens != null) {
            r.tokens.values().forEach(t -> out.add(Snippets.load(t)));
        }
        return out;
    }

    /** The placeholders for a pattern. A name can contain {@code $}, which means something else there. */
    static Map<String, String> forPatterns(Map<String, String> vars, Map<String, String> found) {
        Map<String, String> out = new LinkedHashMap<>(vars);
        // The only one of ours that can have other signs than letters and digits.
        out.computeIfPresent("label", (name, label) -> label.matches("[\\w ]*") ? label : Pattern.quote(label));
        found.forEach((name, value) -> out.put(name, "(?<![\\w$])" + Pattern.quote(value) + "(?![\\w$])"));
        return out;
    }

    private static String applyOne(String js, Rule r, Map<String, String> vars, Map<String, String> found) {
        // Named captures resolve against the bundle BEFORE the rule's own pattern/template, and
        // join the placeholder map for this rule only (capture names must not shadow vars).
        Map<String, String> all = new LinkedHashMap<>(vars);
        all.putAll(found);
        if (r.captures != null) {
            // At the same time: each one searches the whole page. They do not depend on each other.
            List<Set<String>> results = r.captures.parallelStream().map(c -> Names.values(js, c, vars))
                .collect(Collectors.toList());
            List<String> wrong = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                Rule.Capture c = r.captures.get(i);
                Set<String> values = results.get(i);
                if (values.size() == 1) {
                    all.put(c.name, values.iterator().next());
                } else if (values.isEmpty() && c.optional) {
                    all.put(c.name, "null");
                } else {
                    wrong.add("capture " + c.name + (values.isEmpty() ? " not found: " : " finds more than one (" + values
                        + "): ") + (c.pattern != null ? c.pattern : c.literal));
                }
            }
            if (!wrong.isEmpty()) {
                throw new IllegalStateException("[" + r.id + "] " + String.join("; ", wrong));
            }
        }
        if (r.atEnd) {
            int pos = r.beforeLast != null ? js.lastIndexOf(fill(r.beforeLast, all)) : js.length();
            if (pos < 0) {
                pos = js.length();
            }
            // At-end insertion: insert-before and insert-after coincide (there is no match to
            // anchor on).
            String t = template(r, all, null);
            return js.substring(0, pos) + t + js.substring(pos);
        }
        if ("clone".equals(r.op)) {
            return clone(js, r, all);
        }
        String pat = fill(r.pattern, forPatterns(vars, found));
        Matcher m = compile(pat).matcher(js);
        if ("all".equals(r.match)) {
            return applyAll(js, r, vars, all, pat);
        }
        if (!m.find()) {
            throw new IllegalStateException("[" + r.id + "] anchor not found: " + pat
                + " (launcher SPA structure changed; re-derive)");
        }
        if (r.requireUnique) {
            int count = 1;
            while (m.find()) {
                count++;
            }
            if (count != 1) {
                throw new IllegalStateException("[" + r.id + "] expected exactly one anchor match, found "
                    + count + ": " + pat + " (launcher SPA structure changed; re-derive)");
            }
            // The single match is both first and last: re-position on it (the failed find()
            // above CLEARED the matcher state, so it must be re-found before splicing).
            m.find(0);
        } else if ("last".equals(r.match)) {
            // A failed find() clears the match state (Matcher.start() then throws), so the
            // last match is remembered by its start offset and re-positioned with find(int).
            int lastStart = m.start();
            while (m.find()) {
                lastStart = m.start();
            }
            if (!m.find(lastStart)) {
                throw new IllegalStateException("[" + r.id + "] internal: last match lost: " + pat);
            }
        }
        int start = m.start();
        int end = m.end();
        if (r.regionBalanced) {
            // Extend the replacement region: from the match start, find regionFrom, then its
            // first '{' runs to the matching close brace.
            int rs = js.indexOf(fill(r.regionFrom, all), start);
            if (rs < 0) {
                throw new IllegalStateException("[" + r.id + "] region anchor not found: " + r.regionFrom);
            }
            int brace = js.indexOf('{', rs);
            if (brace < 0) {
                throw new IllegalStateException("[" + r.id + "] region has no '{': " + r.regionFrom);
            }
            end = Balanced.balancedEnd(js, brace) + 1;
        }
        return splice(js, r, all, m, start, end);
    }

    private static String applyAll(String js, Rule r, Map<String, String> vars, Map<String, String> all,
                                   String pat) {
        Matcher m = compile(pat).matcher(js);
        String t = template(r, all, null);
        StringBuilder out = new StringBuilder();
        int count = 0;
        while (m.find()) {
            if ("append-to-group".equals(r.op)) {
                // appendReplacement consumes the match: keep group 1, append the template after it
                String repl = m.group(1) + expand(t, m);
                m.appendReplacement(out, Matcher.quoteReplacement(repl));
            } else if ("replace".equals(r.op)) {
                m.appendReplacement(out, Matcher.quoteReplacement(expand(t, m)));
            } else {
                throw new IllegalStateException("[" + r.id + "] op " + r.op + " requires match:all "
                    + "(use append-to-group or replace for multi-site rules)");
            }
            count++;
        }
        if (count == 0) {
            throw new IllegalStateException("[" + r.id + "] no matches for: " + pat);
        }
        if (r.requireCount != null && count != r.requireCount) {
            throw new IllegalStateException("[" + r.id + "] expected exactly " + r.requireCount
                + " matches, found " + count + " (launcher SPA structure changed; re-derive)");
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Balanced-brace entry clone: the pattern locates an object entry's start; the
     * engine runs from the entry's first {@code \{} to its matching close, applies literal
     * {@code rename} pairs, optionally appends before the closing brace ({@code appendIfAbsent}
     * guarded by {@code appendGuard}), and inserts {@code "," + clone} after the entry. Scan
     * filters ({@code valueStartsWith}/{@code valueContains}) loop the matches and take the
     * first whose balanced value passes.
     */
    private static String clone(String js, Rule r, Map<String, String> all) {
        String pat = fill(r.pattern, all);
        Matcher m = compile(pat).matcher(js);
        while (m.find()) {
            int brace = js.indexOf('{', m.start());
            if (brace < 0) {
                continue;
            }
            int end = Balanced.balancedEnd(js, brace);
            String val = js.substring(brace, end + 1);
            if (r.valueStartsWith != null && !val.startsWith(fill(r.valueStartsWith, all))) {
                continue;
            }
            if (r.valueContains != null && !val.contains(fill(r.valueContains, all))) {
                continue;
            }
            String entry = js.substring(m.start(), end + 1);
            if (r.rename != null) {
                for (String[] rr : r.rename) {
                    entry = entry.replace(fill(rr[0], all), fill(rr[1], all));
                }
            }
            if (r.appendIfAbsent != null && !entry.contains(fill(r.appendGuard, all))) {
                entry = entry.substring(0, entry.length() - 1) + fill(r.appendIfAbsent, all);
            }
            return js.substring(0, end + 1) + "," + entry + js.substring(end + 1);
        }
        throw new IllegalStateException("[" + r.id + "] clone anchor not found: " + pat
            + (r.valueContains != null ? " (with value containing '" + r.valueContains + "')" : "")
            + " (launcher SPA structure changed; re-derive)");
    }

    private static String splice(String js, Rule r, Map<String, String> all, Matcher m, int start, int end) {
        String t = template(r, all, m);
        switch (r.op) {
            case "insert-after": {
                int pos = end;
                if (r.afterChar != null) {
                    pos = js.indexOf(fill(r.afterChar, all), start);
                    if (pos < 0) {
                        throw new IllegalStateException("[" + r.id + "] afterChar not found after anchor: "
                            + r.afterChar);
                    }
                    pos += 1;
                }
                return js.substring(0, pos) + t + js.substring(pos);
            }
            case "insert-before":
                return js.substring(0, start) + t + js.substring(start);
            case "replace":
                return js.substring(0, start) + t + js.substring(end);
            default:
                throw new IllegalStateException("[" + r.id + "] unknown op: " + r.op);
        }
    }

    /**
     * Resolves the rule's template: snippet resource (if any) or inline template, plus suffix,
     * then {@code %%TOKEN%%} fills (token name → snippet resource), then {@code {{key}}}
     * placeholders, then {@code $n} group refs (when a match is in play).
     */
    private static String template(Rule r, Map<String, String> all, Matcher m) {
        String t = r.snippet != null ? Snippets.load(r.snippet) : r.template;
        if (t == null) {
            throw new IllegalStateException("[" + r.id + "] rule has neither template nor snippet");
        }
        if (r.tokens != null) {
            Map<String, String> tok = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : r.tokens.entrySet()) {
                tok.put(e.getKey(), Snippets.load(e.getValue()));
            }
            t = Snippets.fill(t, tok);
        }
        if (r.suffix != null) {
            t = t + r.suffix;
        }
        t = fill(t, all);
        if (m != null) {
            t = expand(t, m);
        }
        return t;
    }

    /** Expands {@code $1..$n} group refs in {@code t} against {@code m}. */
    private static String expand(String t, Matcher m) {
        StringBuilder b = new StringBuilder();
        int i = 0;
        while (i < t.length()) {
            char c = t.charAt(i);
            if (c == '$' && i + 1 < t.length() && Character.isDigit(t.charAt(i + 1))) {
                int j = i + 1;
                int g = 0;
                while (j < t.length() && Character.isDigit(t.charAt(j))) {
                    g = g * 10 + (t.charAt(j) - '0');
                    j++;
                }
                b.append(m.group(g));
                i = j;
            } else {
                b.append(c);
                i++;
            }
        }
        return b.toString();
    }

    /** Substitutes {@code {{key}}} placeholders from {@code vars}; unknown keys stay as-is; null stays null. */
    static String fill(String s, Map<String, String> vars) {
        if (s == null) {
            return null;
        }
        String out = s;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", e.getValue());
        }
        return out;
    }
}
