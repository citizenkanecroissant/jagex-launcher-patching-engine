package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For us, when a new launcher breaks a ruleset. For each pattern that does not fit any more, it finds the code that the pattern
 * matches in the old launcher back in the new one, and suggests a pattern that fits both. It never changes the ruleset: a wrong
 * place in code that handles sign-ins is worse than a plugin that does not work, so somebody has to look at each suggestion.
 *
 * Usage: SuggestRules &lt;old launcher or page.js> &lt;new launcher or page.js> --ruleset=[file] &lt;output file>
 */
public final class SuggestRules {

    /** One pattern that does not fit, and what we found. */
    static final class Suggestion {
        String what;
        String problem;
        String pattern;
        String better;
        PageSearch.Place place;
        double second;
        /** The tokens in the old page. */
        int from;
        int to;
        String oldCode;
        String newCode;
        String secondCode;
        String note = "";

        /** Another way finds the same name, so it does not matter that other places look like this one. */
        boolean confirmed;

        /** Only when the place looks like the old one and no other place does. */
        boolean sure() {
            return place != null && (confirmed || isSure(place.score, second));
        }
    }

    static boolean isSure(double best, double second) {
        return best >= 0.6 && second <= best - 0.2;
    }

    private final PageSearch search;
    private final String old;
    private final String now;
    private final Map<String, String> vars;
    private final Map<String, String> oldNames = new HashMap<>();
    private final Map<String, String> newNames = new HashMap<>();
    final List<Suggestion> suggestions = new ArrayList<>();
    String ruleset;

    SuggestRules(PageSearch search, String ruleset, Map<String, String> vars) {
        this.search = search;
        this.old = search.old.page;
        this.now = search.now.page;
        this.ruleset = ruleset;
        this.vars = vars;
    }

    public static void main(String[] args) throws Exception {
        String old = page(args[0]);
        String now = page(args[1]);
        String ruleset = ruleset(args[2]);
        SuggestRules s = new SuggestRules(new PageSearch(new PageTokens(old), new PageTokens(now)), ruleset, exampleVars(ruleset));
        s.run();
        System.out.println("suggestRules: from " + args[0] + " to " + args[1]);
        for (Suggestion x : s.suggestions) {
            print(x);
        }
        if (s.suggestions.isEmpty()) {
            System.out.println("Every pattern fits the new launcher.");
        }
        boolean fits = s.fits("old", old) & s.fits("new", now);
        if (!s.ruleset.equals(ruleset)) {
            Path out = Path.of(args[3]);
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, s.ruleset);
            System.out.println("The ruleset with these suggestions: " + out + "\nCheck every place before you use it, and raise rulesetVersion.");
        }
        System.exit(fits ? 0 : 1);
    }

    /** The page of a launcher, or a page that {@code dumpDatastore} wrote. */
    static String page(String launcher) throws Exception {
        if (launcher.endsWith(".js")) {
            return Files.readString(Path.of(launcher));
        }
        Map<String, byte[]> files = Datastore.readZip(Datastore.decryptZip(
            Datastore.splitBlob(Files.readAllBytes(PatchOps.launcher(launcher)))));
        return new String(files.get(Datastore.findBundle(files)), StandardCharsets.UTF_8);
    }

    /** The ruleset of {@code --ruleset=<file>}, or the engine's. The code that it inserts is next to the file. */
    static String ruleset(String argument) throws Exception {
        String file = argument.replaceFirst("^--ruleset=", "");
        if (file.isEmpty()) {
            return RulesRepository.loadText(RulesRepository.DEFAULT_RESOURCE);
        }
        System.setProperty("betterjagexlauncher.snippetsDir", Path.of(file).toAbsolutePath().getParent().toString());
        return Files.readString(Path.of(file));
    }

    /** Values for the placeholders. Those of a plugin's own settings only end up in the inserted code, so any text will do. */
    static Map<String, String> exampleVars(String ruleset) {
        Map<String, String> vars = new LinkedHashMap<>(RulesRepository.vars("exampleclient", "ExampleClient", Config.load()));
        Set<String> names = new LinkedHashSet<>();
        RulesRepository.parseRules(ruleset).forEach(r -> r.names.forEach(n -> names.add(n.name)));
        Matcher m = Pattern.compile("\\{\\{([\\w$]+)}}").matcher(ruleset);
        while (m.find()) {
            if (!names.contains(m.group(1))) {
                vars.putIfAbsent(m.group(1), "example-" + m.group(1));
            }
        }
        return vars;
    }

    private static void print(Suggestion x) {
        System.out.println("\n" + x.what + ": " + x.problem);
        if (x.place != null) {
            System.out.printf("  %s: %.0f%% the same%s%n", x.sure() ? "found" : "NOT SURE", x.place.score * 100,
                x.confirmed ? ", and another way finds the same name" : x.secondCode == null ? "" : String.format(", the second best %.0f%%", x.second * 100));
            System.out.println("  old: " + x.oldCode + "\n  new: " + x.newCode);
            if (!x.sure() && x.secondCode != null) {
                System.out.println("   or: " + x.secondCode);
            }
        }
        if (x.pattern != null) {
            System.out.println("  pattern: " + x.pattern);
            System.out.println("  " + (x.better == null ? "no pattern to suggest" : "suggested: " + x.better));
        }
        if (!x.note.isEmpty()) {
            System.out.println("  " + x.note);
        }
    }

    private boolean fits(String which, String page) {
        List<String> status = new ArrayList<>();
        try {
            RuleEngine.apply(page, RulesRepository.parseRules(ruleset), vars, new StringBuilder(), status);
        } catch (RuntimeException e) {
            System.out.println("\nThe suggested ruleset does NOT fit the " + which + " launcher: " + e.getMessage());
            return false;
        }
        List<String> left = new ArrayList<>(status);
        left.removeIf(s -> s.endsWith(": applied"));
        System.out.println("\nThe suggested ruleset fits the " + which + " launcher" + (left.isEmpty() ? "" : ", but: " + left));
        return left.stream().noneMatch(s -> s.contains("left out"));
    }

    // ---------------------------------------------------------------- the work

    void run() {
        List<Rule> rules = RulesRepository.parseRules(ruleset);
        Map<String, Names.Name> names = new LinkedHashMap<>();
        for (Rule r : rules) {
            r.names.forEach(n -> names.put(n.name, n));
        }
        names.values().forEach(n -> name("name " + n.name, n));
        for (Rule r : rules) {
            if (r.captures != null) {
                for (Rule.Capture c : r.captures) {
                    name("rule " + r.id + ", capture " + c.name, new Names.Name(c.name, c.optional, List.of(c)));
                }
            }
        }
        for (Rule r : rules) {
            if (r.pattern != null) {
                rule(r);
            }
        }
        fields(rules);
    }

    private void name(String what, Names.Name n) {
        List<Set<String>> before = new ArrayList<>();
        List<Set<String>> after = new ArrayList<>();
        Set<String> allBefore = new LinkedHashSet<>();
        Set<String> allAfter = new LinkedHashSet<>();
        for (Rule.Capture way : n.ways) {
            before.add(Names.values(old, way, vars));
            after.add(Names.values(now, way, vars));
            allBefore.addAll(before.get(before.size() - 1));
            allAfter.addAll(after.get(after.size() - 1));
        }
        if (allBefore.size() != 1) {
            add(what, "does not fit the old launcher either, so there is nothing to compare with");
            return;
        }
        String oldName = allBefore.iterator().next();
        oldNames.put(n.name, oldName);
        boolean known = allAfter.size() == 1;
        String newName = known ? allAfter.iterator().next() : null;
        Map<Suggestion, String> own = new LinkedHashMap<>();
        for (int i = 0; i < n.ways.size(); i++) {
            Rule.Capture way = n.ways.get(i);
            if (before.get(i).isEmpty() || known && after.get(i).size() == 1) {
                continue; // it did not work before, or it still works
            }
            Suggestion s = add(what + ", way " + (i + 1) + " of " + n.ways.size(), after.get(i).isEmpty() ? "finds nothing any more"
                : after.get(i).size() > 1 ? "finds more than one: " + after.get(i) : "finds " + after.get(i) + ", and another way does not");
            if (way.pattern == null) {
                s.note = "it uses fnBefore; repair it by hand";
                continue;
            }
            s.pattern = way.pattern;
            Matcher m = RuleEngine.compile(RuleEngine.fill(way.pattern, vars)).matcher(old);
            m.find();
            find(s, m.start(), m.end(), 1);
            String there = s.place == null ? null : tokenOf(s.place, m.start(way.group));
            if (there == null) {
                continue;
            }
            if (known && !there.equals(newName)) {
                s.note = "here it is " + there + ", but another way finds " + newName + ": look at both";
                continue;
            }
            s.better = PatternRepair.repair(way.pattern, m.start(), m.end(), search, s.place, vars, p -> {
                Rule.Capture c = new Rule.Capture(n.name, p, way.group, false, null, null);
                return Names.values(old, c, vars).equals(Set.of(oldName)) && Names.values(now, c, vars).equals(Set.of(there));
            });
            own.put(s, there);
        }
        if (!known) {
            // The best place of which the tool is sure, or else the best one.
            newName = own.entrySet().stream().max(java.util.Comparator.comparingDouble(e -> e.getKey().place.score + (e.getKey().sure() ? 1 : 0)))
                .map(Map.Entry::getValue).orElse(null);
        }
        for (Map.Entry<Suggestion, String> e : own.entrySet()) {
            String there = e.getValue();
            boolean other = known || own.entrySet().stream().anyMatch(o -> o.getKey() != e.getKey() && o.getKey().sure()
                && o.getValue().equals(there));
            if (!there.equals(newName)) {
                e.getKey().note = "here it is " + there + ", but another way finds " + newName + ": look at both";
                continue;
            }
            e.getKey().confirmed = other;
            use(e.getKey());
        }
        if (newName != null) {
            newNames.put(n.name, newName);
        }
    }

    private void rule(Rule r) {
        Map<String, String> before = RuleEngine.forPatterns(vars, oldNames);
        Map<String, String> after = RuleEngine.forPatterns(vars, newNames);
        List<int[]> places = places(r, old, r.pattern, before);
        if (places.isEmpty()) {
            if (!r.optional) {
                add("rule " + r.id, "does not fit the old launcher either, so there is nothing to compare with");
            }
            return;
        }
        List<int[]> now0 = places(r, now, r.pattern, after);
        boolean ok = "all".equals(r.match) ? !now0.isEmpty() && (r.requireCount == null || r.requireCount == now0.size())
            : r.requireUnique ? now0.size() == 1 : !now0.isEmpty();
        if (ok) {
            return;
        }
        String pattern = r.pattern;
        Set<Integer> taken = new LinkedHashSet<>();
        for (int[] at : places) {
            Suggestion s = new Suggestion();
            s.what = "rule " + r.id;
            s.problem = now0.isEmpty() ? "matches nothing any more" : "matches " + now0.size() + " places";
            s.pattern = pattern;
            find(s, at[0], at[1], places.size());
            int start = s.place == null ? -1 : startOf(s.place, at[0]);
            if (start >= 0 && !taken.add(start)) { // two places of this rule lead to the same one
                s.second = s.place.score;
            }
            if (start >= 0 && places.size() > 1 && places(r, now, pattern, after).stream().anyMatch(x -> x[0] == start)) {
                continue; // one of several places, and this one still fits
            }
            suggestions.add(s);
            if (start < 0) {
                continue;
            }
            Predicate<String> fits = p -> {
                List<int[]> o = places(r, old, p, before);
                List<int[]> n = places(r, now, p, after);
                return o.size() == places.size() && o.stream().anyMatch(x -> x[0] == at[0]) && n.stream().anyMatch(x -> x[0] == start)
                    && (n.size() <= places.size());
            };
            s.better = PatternRepair.repair(written(pattern), at[0], at[1], search, s.place, before, fits);
            if (s.better != null) {
                String next = s.better;
                use(s);
                pattern = next;
            }
        }
    }

    /** {@code pattern} with the placeholders filled in that are patterns themselves, so that they can be repaired too. */
    private String written(String pattern) {
        String out = pattern;
        for (Map.Entry<String, String> v : vars.entrySet()) {
            if (v.getValue().contains("[\\w$]")) {
                out = out.replace("{{" + v.getKey() + "}}", Pattern.compile("\\\\Q(.*?)\\\\E").matcher(v.getValue())
                    .replaceAll(m -> Matcher.quoteReplacement(PatternRepair.quote(m.group(1)))));
            }
        }
        return out;
    }

    /** Where the engine uses {@code pattern}: start and end. */
    private List<int[]> places(Rule r, String page, String pattern, Map<String, String> with) {
        List<int[]> out = new ArrayList<>();
        Matcher m;
        try {
            m = RuleEngine.compile(RuleEngine.fill(pattern, with)).matcher(page);
        } catch (java.util.regex.PatternSyntaxException e) { // a name in it was not found
            return out;
        }
        while (m.find() && out.size() < 50) {
            if ("clone".equals(r.op)) {
                int brace = page.indexOf('{', m.start());
                String value = brace < 0 ? "" : page.substring(brace, Balanced.balancedEnd(page, brace) + 1);
                if (r.valueStartsWith != null && !value.startsWith(r.valueStartsWith)
                        || r.valueContains != null && !value.contains(r.valueContains)) {
                    continue;
                }
                return List.of(new int[] {m.start(), m.end()});
            }
            if ("last".equals(r.match)) {
                out.clear();
            }
            out.add(new int[] {m.start(), m.end()});
            if ("first".equals(r.match) && !r.requireUnique) {
                break;
            }
        }
        return out;
    }

    /** Fields that the inserted code needs and that are gone: probably they have another name now. */
    private void fields(List<Rule> rules) {
        Set<String> gone = new LinkedHashSet<>();
        for (Rule r : rules) {
            r.needs.stream().filter(f -> word(f).matcher(old).find() && !word(f).matcher(now).find()).forEach(gone::add);
        }
        for (String field : gone) {
            Suggestion s = add("field " + field, "is gone");
            Map<String, Integer> votes = new TreeMap<>();
            Matcher m = word(field).matcher(old);
            int total = 0;
            while (m.find() && total < 25) {
                int token = search.old.at(m.start());
                List<PageSearch.Place> found = search.find(token, token + 1);
                total++;
                if (!found.isEmpty() && isSure(found.get(0).score, found.size() > 1 ? found.get(1).score : 0) && found.get(0).of(token) >= 0) {
                    votes.merge(search.now.text(found.get(0).of(token)), 1, Integer::sum);
                }
            }
            s.note = "looked at " + total + " places. There is now: " + votes + ". Change the inserted code too.";
        }
    }

    private static Pattern word(String field) {
        return Pattern.compile("(?<![\\w$])" + Pattern.quote(field) + "(?![\\w$])");
    }

    private Suggestion add(String what, String problem) {
        Suggestion s = new Suggestion();
        s.what = what;
        s.problem = problem;
        suggestions.add(s);
        return s;
    }

    /** @param alike how many places the pattern matches in the old page: those look like each other */
    private void find(Suggestion s, int start, int end, int alike) {
        int from = search.old.at(start);
        int to = search.old.at(end - 1) + 1;
        List<PageSearch.Place> found = search.find(from, to);
        if (found.isEmpty()) {
            s.note = "nothing in the new launcher looks like it";
            return;
        }
        s.place = found.get(0);
        s.from = from;
        s.to = to;
        s.oldCode = search.old.excerpt(from, to);
        s.newCode = code(s.place, from, to);
        if (found.size() > alike) {
            s.second = found.get(alike).score;
            s.secondCode = code(found.get(alike), from, to);
        }
    }

    private String code(PageSearch.Place p, int from, int to) {
        int a = Integer.MAX_VALUE;
        int b = -1;
        for (int t = from; t < to; t++) {
            if (p.of(t) >= 0) {
                a = Math.min(a, p.of(t));
                b = Math.max(b, p.of(t) + 1);
            }
        }
        return b < 0 ? "(only the code around it is still there)" : search.now.excerpt(a, b);
    }

    /** The place in the new page of {@code offset} in the old one, or -1. It can be inside a token. */
    int startOf(PageSearch.Place p, int offset) {
        int token = search.old.at(offset);
        int to = p.of(token);
        int into = offset - search.old.start[token];
        return to < 0 || into > 0 && !search.same(token, to) ? -1 : search.now.start[to] + into;
    }

    /** The name in the new page where there is one at {@code offset} in the old page, or null. */
    String tokenOf(PageSearch.Place p, int offset) {
        int to = p.of(search.old.at(offset));
        return to < 0 || !PageTokens.isName(search.now.text(to).charAt(0)) ? null : search.now.text(to);
    }

    /** Puts the suggestion in the ruleset. A pattern can be in it more than once. */
    private void use(Suggestion s) {
        if (s.better == null || s.better.equals(s.pattern)) {
            return;
        }
        if (!s.sure()) {
            s.note = "not in the suggested ruleset, because the place is not sure";
            return;
        }
        String from = json(s.pattern);
        if (!ruleset.contains(from)) {
            s.note = "could not put it in the ruleset; do it by hand";
            return;
        }
        ruleset = ruleset.replace(from, json(s.better));
    }

    private static String json(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
