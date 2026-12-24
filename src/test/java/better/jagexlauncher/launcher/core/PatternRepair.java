package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Changes a pattern so that it fits the new page as well as the old one. It keeps every part of the pattern of which the code is
 * the same. Where the code is different, it accepts both.
 */
final class PatternRepair {

    private static final String ANY_NAME = "[\\w$]+";
    private static final Pattern QUANTIFIER = Pattern.compile("(?:[*+?]|\\{\\d+(?:,\\d*)?})[?+]?");

    private PatternRepair() {}

    /** A piece of a pattern that matches on its own. */
    private static final class Part {
        final String text;
        /** Can match pieces of code of another length. */
        final boolean wide;
        int start;
        int end;

        Part(String text, boolean wide) {
            this.text = text;
            this.wide = wide;
        }

        boolean paren() {
            return text.equals("(") || text.equals(")");
        }

        /** Belongs to what comes before it. */
        boolean trailing() {
            return text.equals(")") || text.startsWith("(?=") || text.startsWith("(?!");
        }
    }

    /** Parts that together match whole tokens, {@code from} up to {@code to}. */
    private static final class Segment {
        final List<Part> parts = new ArrayList<>();
        int from;
        int to;
        boolean wide;
        boolean kept;

        boolean hasParen() {
            return parts.stream().anyMatch(Part::paren);
        }

        String text() {
            StringBuilder b = new StringBuilder();
            parts.forEach(p -> b.append(p.text));
            return b.toString();
        }
    }

    /** {@code raw} in parts. A group that is only there to remember something becomes three or more: "(", what is in it, and ")". */
    private static List<Part> parts(String raw) {
        List<Part> out = new ArrayList<>();
        int i = 0;
        while (i < raw.length()) {
            int from = i;
            char c = raw.charAt(i);
            boolean group = false;
            if (raw.startsWith("{{", i)) {
                i = raw.indexOf("}}", i) + 2;
            } else if (c == '\\') {
                i += 2;
            } else if (c == '[') {
                i = endOfClass(raw, i);
            } else if (c == '(') {
                int close = endOfGroup(raw, i);
                Matcher q = QUANTIFIER.matcher(raw).region(close, raw.length());
                String inside = raw.substring(i + 1, close - 1);
                if (!q.lookingAt() && !inside.startsWith("?") && !hasChoice(inside)) {
                    out.add(new Part("(", false));
                    out.addAll(parts(inside));
                    out.add(new Part(")", false));
                    i = close;
                    continue;
                }
                group = true;
                i = close;
            } else {
                i++;
            }
            Matcher q = QUANTIFIER.matcher(raw).region(i, raw.length());
            boolean repeated = q.lookingAt();
            if (repeated) {
                i = q.end();
            }
            String text = raw.substring(from, i);
            out.add(new Part(text, (group || repeated) && !text.equals(ANY_NAME) && !text.matches("\\(\\?<?[=!][\\s\\S]*")));
        }
        return out;
    }

    private static int endOfClass(String raw, int i) {
        for (i++; raw.charAt(i) != ']'; i++) {
            if (raw.charAt(i) == '\\') {
                i++;
            }
        }
        return i + 1;
    }

    private static int endOfGroup(String raw, int i) {
        int depth = 0;
        while (true) {
            char c = raw.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '[') {
                i = endOfClass(raw, i);
                continue;
            }
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            i++;
            if (depth == 0) {
                return i;
            }
        }
    }

    private static boolean hasChoice(String raw) {
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c == '|') {
                return true;
            }
            i = c == '\\' ? i + 2 : c == '[' ? endOfClass(raw, i) : c == '(' ? endOfGroup(raw, i) : i + 1;
        }
        return false;
    }

    /** Fills in where each part matches when the whole pattern matches at {@code start}. */
    private static boolean locate(List<Part> parts, String page, int start, Map<String, String> vars) {
        StringBuilder regex = new StringBuilder();
        List<Integer> own = new ArrayList<>(); // the number of each group of the pattern in the regex with the extra groups
        int[] wrapper = new int[parts.size()];
        int groups = 0;
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            if (p.paren()) {
                regex.append(p.text);
                if (p.text.equals("(")) {
                    own.add(++groups);
                }
                continue;
            }
            wrapper[i] = ++groups;
            String text = RuleEngine.fill(p.text, vars);
            int inside = Pattern.compile(text).matcher("").groupCount();
            for (int g = 0; g < inside; g++) {
                own.add(++groups);
            }
            Matcher back = Pattern.compile("(?<!\\\\)\\\\([1-9])").matcher(text);
            StringBuilder renumbered = new StringBuilder();
            while (back.find()) {
                int g = Integer.parseInt(back.group(1));
                back.appendReplacement(renumbered, Matcher.quoteReplacement("(?:\\" + own.get(g - 1) + ")"));
            }
            regex.append('(').append(back.appendTail(renumbered)).append(')');
        }
        Matcher m = Pattern.compile(regex.toString()).matcher(page).region(start, page.length())
            .useTransparentBounds(true).useAnchoringBounds(false);
        if (!m.lookingAt()) {
            return false;
        }
        for (int i = 0; i < parts.size(); i++) {
            if (wrapper[i] > 0) {
                parts.get(i).start = m.start(wrapper[i]);
                parts.get(i).end = m.end(wrapper[i]);
            }
        }
        return true;
    }

    private static List<Segment> segments(List<Part> parts, PageTokens page, int end) {
        List<Segment> out = new ArrayList<>();
        Segment open = new Segment();
        int at = -1; // where the open segment starts
        int covered = -1;
        for (Part p : parts) {
            boolean empty = p.paren() || p.start == p.end;
            if (empty && !(p.wide && !p.paren())) {
                (p.trailing() && covered < 0 && !out.isEmpty() ? out.get(out.size() - 1) : open).parts.add(p);
                continue;
            }
            if (covered < 0) {
                at = p.start;
            }
            covered = p.end;
            open.parts.add(p);
            open.wide |= p.wide;
            int next = page.at(covered);
            boolean boundary = covered == end || next == page.count || page.start[next] >= covered;
            // A space between two tokens belongs to the first one.
            if (boundary && covered < end && page.start[next] > covered) {
                continue;
            }
            if (boundary) {
                open.from = p.start == p.end && at == p.start ? next : page.at(at);
                open.to = p.start == p.end && at == p.start ? next : page.at(covered - 1) + 1;
                open.wide &= open.to - open.from != 1;
                out.add(open);
                open = new Segment();
                covered = -1;
            }
        }
        if (!open.parts.isEmpty() && !out.isEmpty()) {
            out.get(out.size() - 1).parts.addAll(open.parts);
        }
        return out;
    }

    /**
     * {@code raw}, which matches the old page at {@code start}, changed to match the code at {@code place} too.
     *
     * @param fits whether a pattern does what it should on both pages
     * @return null when there is no such pattern
     */
    static String repair(String raw, int start, int end, PageSearch search, PageSearch.Place place, Map<String, String> oldVars,
                         Predicate<String> fits) {
        PageTokens old = search.old;
        List<Part> parts = parts(raw);
        if (!locate(parts, old.page, start, oldVars)) {
            return null;
        }
        List<Segment> segments = segments(parts, old, end);
        String changed = merge(segments, search, place);
        if (changed == null) {
            return null;
        }
        if (fits.test(changed)) {
            return changed;
        }
        return withSurroundings(changed, old.at(start), old.at(end - 1) + 1, search, place, fits);
    }

    private static String merge(List<Segment> segments, PageSearch search, PageSearch.Place place) {
        for (Segment s : segments) {
            s.kept = !s.wide;
            for (int t = s.from; t < s.to && s.kept; t++) {
                s.kept = search.same(t, place.of(t)) && (t == s.from || place.of(t) == place.of(t - 1) + 1);
            }
        }
        StringBuilder out = new StringBuilder();
        int at = segments.isEmpty() ? -1 : place.of(segments.get(0).from);
        if (at < 0) {
            return null;
        }
        boolean room = false; // the part before this one can match more or less code
        for (int i = 0; i < segments.size();) {
            Segment s = segments.get(i);
            if (s.wide) {
                out.append(s.text());
                room = true;
                i++;
                continue;
            }
            if (s.kept) {
                int from = place.of(s.from);
                if (!room && from > at) {
                    out.append("(?:").append(code(search.now, at, from, true)).append(")?");
                }
                out.append(s.text());
                at = place.of(s.to - 1) + 1;
                room = false;
                i++;
                continue;
            }
            int last = i;
            while (last + 1 < segments.size() && !segments.get(last + 1).kept && !segments.get(last + 1).wide) {
                last++;
            }
            boolean toWide = last + 1 == segments.size() || segments.get(last + 1).wide;
            int lastNew = place.of(segments.get(last).to - 1);
            int to = !toWide ? place.of(segments.get(last + 1).from) : lastNew >= 0 ? lastNew + 1 : at;
            if (room) { // where does it start?
                at = place.of(s.from) >= 0 ? place.of(s.from) : to;
            }
            if (to < at) {
                return null;
            }
            List<Segment> gone = segments.subList(i, last + 1);
            if (gone.stream().anyMatch(Segment::hasParen)) {
                // A group must stay around the same thing, so only when each token has become one other token.
                if (to - at != gone.size() || gone.stream().anyMatch(g -> g.to - g.from != 1)) {
                    return null;
                }
                for (Segment g : gone) {
                    StringBuilder text = new StringBuilder();
                    StringBuilder closing = new StringBuilder();
                    for (Part p : g.parts) {
                        if (p.text.equals("(") && text.length() == 0) {
                            out.append(p.text);
                        } else if (p.text.equals(")")) {
                            closing.append(p.text);
                        } else if (p.paren() || closing.length() > 0) {
                            return null;
                        } else {
                            text.append(p.text);
                        }
                    }
                    out.append("(?:").append(text).append('|').append(code(search.now, at, at + 1, false)).append(')').append(closing);
                    at++;
                }
            } else {
                StringBuilder text = new StringBuilder();
                gone.forEach(g -> text.append(g.text()));
                out.append("(?:").append(text);
                out.append(to > at ? "|" + code(search.now, at, to, !toWide) + ")" : ")?");
            }
            at = to;
            room = false;
            i = last + 1;
        }
        return out.toString();
    }

    /** Asks for the code after or before it too, when that is the same on both pages. */
    private static String withSurroundings(String pattern, int from, int to, PageSearch search, PageSearch.Place place,
                                           Predicate<String> fits) {
        int newTo = place.of(to - 1) + 1;
        for (int n = 1; newTo > 0 && n <= 15 && search.same(to + n - 1, place.of(to + n - 1))
                && place.of(to + n - 1) == newTo + n - 1; n++) {
            String longer = pattern + "(?=" + code(search.now, newTo, newTo + n, false) + ")";
            if (fits.test(longer)) {
                return longer;
            }
        }
        int newFrom = place.of(from);
        for (int n = 1; n <= 15 && from - n >= 0 && search.same(from - n, place.of(from - n)) && place.of(from - n) == newFrom - n; n++) {
            String before = code(search.now, newFrom - n, newFrom, true).replace(ANY_NAME, "[\\w$]{1,12}");
            String longer = "(?<=" + before + ")" + pattern;
            if (fits.test(longer)) {
                return longer;
            }
        }
        return null;
    }

    /** A pattern for tokens {@code from} up to {@code to}. */
    private static String code(PageTokens page, int from, int to, boolean spaceAfter) {
        if (to - from > 25) {
            return "[\\s\\S]{0," + (page.end[to - 1] - page.start[from] + 60) + "}?";
        }
        StringBuilder out = new StringBuilder();
        for (int t = from; t < to; t++) {
            out.append(page.key[t].equals(PageTokens.NAME) ? ANY_NAME : quote(page.text(t)));
            if ((t + 1 < to || spaceAfter) && t + 1 < page.count && page.start[t + 1] > page.end[t]) {
                out.append(quote(page.page.substring(page.end[t], page.start[t + 1])));
            }
        }
        return out.toString();
    }

    static String quote(String text) {
        return text.replaceAll("[\\\\.\\[\\]{}()*+?^$|]", "\\\\$0");
    }
}
