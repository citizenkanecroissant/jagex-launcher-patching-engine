package better.jagexlauncher.launcher.core;

/** Finds matching braces in the minified page. */
public final class Balanced {

    private Balanced() {}
    /** Index of the matching close brace for the '{' at {@code open} (naive; adequate for these objects). */
    public static int balancedEnd(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (--depth == 0) {
                    return i;
                }
            }
        }
        throw new IllegalStateException("unbalanced braces");
    }
}
