package better.jagexlauncher.launcher.core;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Set;

/**
 * The launcher's page cut into tokens. Texts are cut into words too. Two tokens are the same when their {@link #key} is: every
 * short name has the same one, because the launcher's build tool picks other short names in every version.
 */
final class PageTokens {

    /** The key of every short name of a variable or function. */
    static final String NAME = "\0name";

    /** Names are at most this long in Jagex's builds. */
    private static final int SHORT = 4;
    /** Short, but the same in every version. */
    private static final Set<String> FIXED = Set.of("atob", "btoa", "Date", "JSON", "Map", "Math", "Set", "URL", "as", "case", "do", "else", "enum", "for", "from", "get", "if", "in", "let",
        "new", "null", "of", "set", "this", "true", "try", "var", "void", "with");
    private static final Set<String> BEFORE_REGEX = Set.of("return", "typeof", "case", "in", "of", "do", "else", "void", "delete",
        "throw", "new", "instanceof", "await", "yield");

    final String page;
    int count;
    int[] start = new int[1 << 20];
    int[] end = new int[1 << 20];
    String[] key = new String[1 << 20];

    PageTokens(String page) {
        this.page = page;
        int n = page.length();
        int at = 0;
        char quote = 0; // inside a text with this quote
        Deque<Integer> templates = new ArrayDeque<>(); // the open braces inside each ${ that we are in
        int braces = 0;
        while (at < n) {
            char c = page.charAt(at);
            int from = at;
            if (quote != 0) {
                if (c == quote) {
                    at++;
                    quote = 0;
                    add(from, at, "'" + c);
                } else if (quote == '`' && page.startsWith("${", at)) {
                    at += 2;
                    quote = 0;
                    templates.push(braces);
                    braces = 0;
                    add(from, at, "${");
                } else if (Character.isLetterOrDigit(c)) {
                    while (at < n && Character.isLetterOrDigit(page.charAt(at))) {
                        at++;
                    }
                    add(from, at, "'" + page.substring(from, at));
                } else {
                    at = Math.min(n, at + (c == '\\' ? 2 : 1));
                    add(from, at, "'" + page.substring(from, at));
                }
                continue;
            }
            if (Character.isWhitespace(c)) {
                at++;
            } else if (c == '"' || c == '\'' || c == '`') {
                at++;
                quote = c;
                add(from, at, "'" + c);
            } else if (isName(c) && !Character.isDigit(c)) {
                while (at < n && isName(page.charAt(at))) {
                    at++;
                }
                add(from, at, nameKey(from, at));
            } else if (Character.isDigit(c) || c == '.' && at + 1 < n && Character.isDigit(page.charAt(at + 1))) {
                while (at < n && (isName(page.charAt(at)) || page.charAt(at) == '.')) {
                    at++;
                }
                add(from, at, page.substring(from, at));
            } else if (page.startsWith("//", at) || page.startsWith("/*", at)) {
                int close = page.charAt(at + 1) == '/' ? page.indexOf('\n', at) : page.indexOf("*/", at + 2) + 2;
                at = close < at + 2 ? n : close;
            } else if (c == '/' && regexCanStart()) {
                at = endOfRegex(at);
                add(from, at, page.substring(from, at));
            } else {
                if (c == '{') {
                    braces++;
                } else if (c == '}' && --braces < 0 && !templates.isEmpty()) {
                    braces = templates.pop();
                    quote = '`';
                }
                at += page.startsWith("...", at) ? 3 : page.startsWith("?.", at) || page.startsWith("=>", at) ? 2 : 1;
                add(from, at, page.substring(from, at));
            }
        }
    }

    private String nameKey(int from, int to) {
        String name = page.substring(from, to);
        String before = count == 0 ? "" : key[count - 1];
        boolean field = before.equals(".") || before.equals("?.")
            || (before.equals("{") || before.equals(",")) && to < page.length() && page.charAt(to) == ':';
        return field || name.length() > SHORT || FIXED.contains(name) ? name : NAME;
    }

    private boolean regexCanStart() {
        if (count == 0) {
            return true;
        }
        String before = key[count - 1];
        char last = page.charAt(end[count - 1] - 1);
        return BEFORE_REGEX.contains(before) || !before.startsWith("'") && !isName(last) && ")]/".indexOf(last) < 0;
    }

    private int endOfRegex(int at) {
        boolean inClass = false;
        for (int i = at + 1; i < page.length(); i++) {
            char c = page.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '[') {
                inClass = true;
            } else if (c == ']') {
                inClass = false;
            } else if (c == '/' && !inClass) {
                i++;
                while (i < page.length() && Character.isLetter(page.charAt(i))) {
                    i++;
                }
                return i;
            } else if (c == '\n') {
                break;
            }
        }
        return at + 1;
    }

    static boolean isName(char c) {
        return c == '$' || c == '_' || Character.isLetterOrDigit(c);
    }

    private void add(int from, int to, String k) {
        if (count == start.length) {
            start = Arrays.copyOf(start, count * 2);
            end = Arrays.copyOf(end, count * 2);
            key = Arrays.copyOf(key, count * 2);
        }
        start[count] = from;
        end[count] = to;
        key[count++] = k;
    }

    /** The first token that ends after {@code offset}. */
    int at(int offset) {
        int i = Arrays.binarySearch(start, 0, count, offset);
        i = i >= 0 ? i : -i - 2;
        return i < 0 ? 0 : end[i] > offset ? i : i + 1;
    }

    String text(int token) {
        return page.substring(start[token], end[token]);
    }

    /** The page around token {@code from} up to {@code to}, on one line. */
    String excerpt(int from, int to) {
        int a = start[Math.max(0, from)];
        int b = end[Math.min(count, Math.max(from + 1, to)) - 1];
        String text = b - a > 220 ? page.substring(a, a + 140) + " ... " + page.substring(b - 75, b) : page.substring(a, b);
        return text.replaceAll("\\s+", " ");
    }
}
