package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Tests {@link SuggestRules}. It breaks every pattern of a ruleset in a copy of the page: other short names, and in the code of
 * each pattern another text or field, or something extra. The tool must find each place back, and be right whenever it is sure.
 * With a second launcher, it also looks for the code of every pattern in there, where the pattern itself tells what is right.
 *
 * Usage: SuggestRulesCheck &lt;launcher> [--ruleset=&lt;file>] [second launcher]
 */
public final class SuggestRulesCheck {

    /** These do not change. */
    private static final Set<String> KEYWORDS = Set.of("async", "await", "const", "finally", "function", "return", "switch", "throw", "while");

    private static int sure;
    private static int wrong;
    private static int unsure;

    private SuggestRulesCheck() {}

    public static void main(String[] args) throws Exception {
        String page = SuggestRules.page(args[0]);
        String ruleset = SuggestRules.ruleset(args.length < 2 ? "" : args[1]);
        PageTokens tokens = new PageTokens(page);
        if (args.length > 2) {
            String other = SuggestRules.page(args[2]);
            places(new PageSearch(tokens, new PageTokens(other)), ruleset);
        }
        broken(page, tokens, ruleset);
    }

    /** Every pattern of the ruleset, with the group that matters, and with the names in it filled in for {@code page}. */
    private static Map<String, Integer> patterns(String ruleset, String page) {
        Map<String, String> vars = SuggestRules.exampleVars(ruleset);
        List<Rule> rules = RulesRepository.parseRules(ruleset);
        Map<String, Integer> out = new LinkedHashMap<>();
        Set<Names.Name> names = new LinkedHashSet<>();
        rules.forEach(r -> names.addAll(r.names));
        Map<String, String> found = new LinkedHashMap<>();
        for (Names.Name n : names) {
            for (Rule.Capture way : n.ways) {
                Set<String> values = Names.values(page, way, vars);
                if (values.size() == 1) {
                    found.put(n.name, values.iterator().next());
                }
                out.put(RuleEngine.fill(way.pattern, vars), way.group);
            }
        }
        Map<String, String> with = RuleEngine.forPatterns(vars, found);
        rules.stream().filter(r -> r.pattern != null).forEach(r -> out.put(RuleEngine.fill(r.pattern, with), 0));
        return out;
    }

    /** Looks for the code of each pattern in the other launcher, and compares with where the pattern matches there. */
    private static void places(PageSearch search, String ruleset) {
        List<Map.Entry<String, Integer>> before = new ArrayList<>(patterns(ruleset, search.old.page).entrySet());
        List<Map.Entry<String, Integer>> after = new ArrayList<>(patterns(ruleset, search.now.page).entrySet());
        SuggestRules tool = new SuggestRules(search, ruleset, Map.of());
        int right = 0;
        int bad = 0;
        int notSure = 0;
        for (int i = 0; i < before.size(); i++) {
            int group = before.get(i).getValue();
            Matcher a = RuleEngine.compile(before.get(i).getKey()).matcher(search.old.page);
            Matcher b = RuleEngine.compile(after.get(i).getKey()).matcher(search.now.page);
            if (!a.find() || !b.find()) {
                continue;
            }
            List<PageSearch.Place> found = search.find(search.old.at(a.start()), search.old.at(a.end() - 1) + 1);
            boolean isSure = !found.isEmpty() && SuggestRules.isSure(found.get(0).score, found.size() > 1 ? found.get(1).score : 0);
            int at = found.isEmpty() ? -1 : tool.startOf(found.get(0), a.start(group));
            boolean same = false;
            do {
                same |= at == b.start(group);
            } while (b.find());
            if (!isSure) {
                notSure++;
            } else if (same) {
                right++;
            } else {
                bad++;
                System.out.println("  WRONG: " + before.get(i).getKey());
            }
        }
        System.out.println("suggestRulesCheck: in the other launcher " + right + " places right, " + notSure + " not sure, " + bad + " wrong");
        wrong += bad;
    }

    /** Breaks all patterns at the same time, and runs the tool. */
    private static void broken(String page, PageTokens tokens, String ruleset) throws Exception {
        List<String> patterns = new ArrayList<>(patterns(ruleset, page).keySet());
        Map<Integer, String[]> changes = new java.util.TreeMap<>(); // token: what is put before it, and what replaces it
        int kind = 0;
        for (String p : patterns) {
            Matcher m = RuleEngine.compile(p).matcher(page);
            while (m.find()) {
                int from = tokens.at(m.start());
                int to = tokens.at(m.end() - 1) + 1;
                if (changes.keySet().stream().anyMatch(t -> t >= from && t < to)) {
                    continue; // broken already
                }
                List<Integer> words = new ArrayList<>();
                for (int t = from + 1; t < to - 1; t++) {
                    if (tokens.key[t].matches("'?[A-Za-z]\\w{4,}") && !KEYWORDS.contains(tokens.key[t])) {
                        words.add(t);
                    }
                }
                kind++;
                if (words.isEmpty() || kind % 3 == 0) {
                    changes.put(from + (to - from) / 2, new String[] {"extra?.(0),", null});
                } else {
                    int t = words.get(kind % words.size());
                    changes.put(t, new String[] {"", kind % 3 == 1 ? tokens.text(t) + "Changed" : "another"});
                }
            }
        }
        // Every short name becomes another one, of the same length.
        Map<Integer, List<String>> names = new java.util.TreeMap<>();
        for (int t = 0; t < tokens.count; t++) {
            if (tokens.key[t].equals(PageTokens.NAME)) {
                names.computeIfAbsent(tokens.text(t).length(), k -> new ArrayList<>()).add(tokens.text(t));
            }
        }
        Map<String, String> other = new java.util.HashMap<>();
        for (List<String> same : names.values()) {
            List<String> all = new ArrayList<>(new LinkedHashSet<>(same));
            for (int i = 0; i < all.size(); i++) {
                other.put(all.get(i), all.get((i + 1 + all.size() / 3) % all.size()));
            }
        }
        StringBuilder out = new StringBuilder();
        int from = 0;
        int[] moved = new int[tokens.count]; // where each token is in the changed page
        for (int t = 0; t < tokens.count; t++) {
            String[] change = changes.getOrDefault(t, new String[] {"", null});
            String text = tokens.text(t);
            moved[t] = out.append(page, from, tokens.start[t]).append(change[0]).length();
            out.append(change[1] != null ? change[1]
                : tokens.key[t].equals(PageTokens.NAME) ? other.get(text) : text);
            from = tokens.end[t];
        }
        String now = out.append(page.substring(from)).toString();
        PageTokens nowTokens = new PageTokens(now);
        PageSearch search = new PageSearch(tokens, nowTokens);
        SuggestRules tool = new SuggestRules(search, ruleset, SuggestRules.exampleVars(ruleset));
        tool.run();
        int better = 0;
        for (SuggestRules.Suggestion s : tool.suggestions) {
            if (s.place == null) {
                System.out.println("  no place: " + s.what + ": " + s.problem + " " + s.note);
                continue;
            }
            boolean right = true;
            for (int i = 0; i < s.place.to.length; i++) {
                int t = s.place.first + i;
                if (s.place.to[i] >= 0 && t >= s.from && t < s.to && search.same(t, s.place.to[i])
                        && PageTokens.isName(tokens.text(t).charAt(0))) {
                    right &= nowTokens.start[s.place.to[i]] == moved[t];
                }
            }
            if (!s.sure()) {
                unsure++;
            } else if (right) {
                sure++;
            } else {
                wrong++;
                System.out.println("  WRONG: " + s.what + "\n    old " + s.oldCode + "\n    new " + s.newCode);
            }
            if (s.better != null) {
                better++;
            } else {
                System.out.println("  no pattern: " + s.what + (s.sure() ? "" : " (not sure)") + ": " + s.pattern + "\n    old " + s.oldCode
                    + "\n    new " + s.newCode + "\n    " + s.note);
            }
        }
        System.out.println("suggestRulesCheck: " + changes.size() + " changes, " + tool.suggestions.size() + " patterns broken. "
            + sure + " places right, " + unsure + " not sure, " + wrong + " wrong. A pattern for " + better);
        for (String p : List.of(page, now)) {
            try {
                RuleEngine.apply(p, RulesRepository.parseRules(tool.ruleset), SuggestRules.exampleVars(ruleset), new StringBuilder(), new ArrayList<>());
                System.out.println("  the suggested rules fit the " + (p == page ? "real" : "broken") + " page");
            } catch (RuntimeException e) {
                // The checks afterwards look for texts that this test has changed.
                String rest = e.getMessage().lines().skip(1).filter(l -> !l.contains("postAssert failed")).collect(java.util.stream.Collectors.joining("\n"));
                if (p == page || !rest.isEmpty() || e.getMessage().lines().count() == 1) {
                    throw new IllegalStateException("the suggested rules do not fit the " + (p == page ? "real" : "broken") + " page: "
                        + e.getMessage(), e);
                }
                System.out.println("  the suggested rules fit the broken page, except for what they check afterwards");
            }
        }
        if (wrong > 0) {
            throw new IllegalStateException(wrong + " places are wrong while the tool is sure");
        }
        System.out.println("suggestRulesCheck: OK");
    }
}
