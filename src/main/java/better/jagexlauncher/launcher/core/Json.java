package better.jagexlauncher.launcher.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal zero-dependency JSON reader and writer, for rulesets, manifests and our own records. Pure JDK is
 * an invariant of this jar, so no JSON library: this parses exactly the subset those use — objects, arrays,
 * strings (with \\uXXXX and the usual escapes), numbers, true/false/null. Objects map to
 * {@code LinkedHashMap} (insertion order preserved), arrays to {@code List}, strings to
 * {@code String}, numbers to {@code Double}, booleans to {@code Boolean}, null to {@code null}.
 *
 * <p>Not a general-purpose JSON implementation: no duplicate-key policy, no big-decimal support,
 * lenient about trailing whitespace only.
 */
public final class Json {

    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    /** Parses a whole document; throws {@link IllegalArgumentException} on malformed input. */
    public static Object parse(String text) {
        Json j = new Json(text);
        j.ws();
        Object v = j.value();
        j.ws();
        if (j.i != j.s.length()) {
            throw j.err("trailing content");
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) {
            throw new IllegalArgumentException("expected a JSON object");
        }
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> array(String text) {
        Object v = parse(text);
        if (!(v instanceof List)) {
            throw new IllegalArgumentException("expected a JSON array");
        }
        return (List<Object>) v;
    }

    // ---------------------------------------------------------------- writer

    /**
     * Serializes a value tree (Map/List/String/Number/Boolean/null -- the shapes {@link #parse}
     * produces) as pretty-printed JSON with two-space indent. Whole numbers serialize without a
     * decimal point ("6", not "6.0"), so manifest fields like {@code rulesetVersion} round-trip as
     * integers.
     */
    public static String write(Object v) {
        StringBuilder b = new StringBuilder();
        writeValue(b, v, 0);
        return b.toString();
    }

    private static void writeValue(StringBuilder b, Object v, int depth) {
        if (v == null) {
            b.append("null");
        } else if (v instanceof Boolean) {
            b.append(v);
        } else if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                b.append((long) d);
            } else {
                b.append(v);
            }
        } else if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) {
                b.append("{}");
                return;
            }
            b.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    b.append(",\n");
                }
                first = false;
                indent(b, depth + 1);
                writeString(b, String.valueOf(e.getKey()));
                b.append(": ");
                writeValue(b, e.getValue(), depth + 1);
            }
            b.append('\n');
            indent(b, depth);
            b.append('}');
        } else if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (l.isEmpty()) {
                b.append("[]");
                return;
            }
            b.append("[\n");
            boolean first = true;
            for (Object o : l) {
                if (!first) {
                    b.append(",\n");
                }
                first = false;
                indent(b, depth + 1);
                writeValue(b, o, depth + 1);
            }
            b.append('\n');
            indent(b, depth);
            b.append(']');
        } else {
            writeString(b, v.toString());
        }
    }

    private static void indent(StringBuilder b, int depth) {
        for (int i = 0; i < depth; i++) {
            b.append("  ");
        }
    }

    private static void writeString(StringBuilder b, String s) {
        b.append('\"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        b.append('\"');
    }

    private Object value() {
        ws();
        if (i >= s.length()) {
            throw err("unexpected end");
        }
        char c = s.charAt(i);
        switch (c) {
            case '{': return obj();
            case '[': return arr();
            case '"': return str();
            case 't': kw("true", Boolean.TRUE); return Boolean.TRUE;
            case 'f': kw("false", Boolean.FALSE); return Boolean.FALSE;
            case 'n': kw("null", null); return null;
            default: return num();
        }
    }

    private Map<String, Object> obj() {
        Map<String, Object> m = new LinkedHashMap<>();
        i++; // {
        ws();
        if (peek() == '}') { i++; return m; }
        while (true) {
            ws();
            String k = str();
            ws();
            if (peek() != ':') {
                throw err("expected ':'");
            }
            i++;
            m.put(k, value());
            ws();
            char c = peek();
            if (c == ',') { i++; continue; }
            if (c == '}') { i++; return m; }
            throw err("expected ',' or '}'");
        }
    }

    private List<Object> arr() {
        List<Object> l = new ArrayList<>();
        i++; // [
        ws();
        if (peek() == ']') { i++; return l; }
        while (true) {
            l.add(value());
            ws();
            char c = peek();
            if (c == ',') { i++; continue; }
            if (c == ']') { i++; return l; }
            throw err("expected ',' or ']'");
        }
    }

    private String str() {
        if (peek() != '"') {
            throw err("expected string");
        }
        i++;
        StringBuilder b = new StringBuilder();
        while (true) {
            if (i >= s.length()) {
                throw err("unterminated string");
            }
            char c = s.charAt(i++);
            if (c == '"') {
                return b.toString();
            }
            if (c != '\\') {
                b.append(c);
                continue;
            }
            char e = s.charAt(i++);
            switch (e) {
                case '"': b.append('"'); break;
                case '\\': b.append('\\'); break;
                case '/': b.append('/'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'u':
                    b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                    break;
                default:
                    throw err("bad escape \\" + e);
            }
        }
    }

    private Double num() {
        int start = i;
        if (peek() == '-' || peek() == '+') {
            i++;
        }
        while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.'
                || s.charAt(i) == 'e' || s.charAt(i) == 'E'
                || s.charAt(i) == '-' || s.charAt(i) == '+')) {
            i++;
        }
        String t = s.substring(start, i);
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException ex) {
            throw err("bad number '" + t + "'");
        }
    }

    private void kw(String word, Object v) {
        if (!s.startsWith(word, i)) {
            throw err("expected " + word);
        }
        i += word.length();
    }

    private char peek() {
        return i < s.length() ? s.charAt(i) : '\0';
    }

    private void ws() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
    }

    private IllegalArgumentException err(String msg) {
        return new IllegalArgumentException("JSON at " + i + ": " + msg);
    }
}
