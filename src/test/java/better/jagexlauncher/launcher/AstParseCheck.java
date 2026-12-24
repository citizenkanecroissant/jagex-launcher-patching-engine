package better.jagexlauncher.launcher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.Scriptable;

/**
 * Tries to parse a dumped launcher page with Mozilla Rhino, without running it. Rhino does not know the
 * page's modern syntax, so this fails; {@link ClosureParseCheck} is the parser that works.
 *
 * Usage: AstParseCheck <page.js, or the folder dumpDatastore wrote>
 */
public final class AstParseCheck {

    private AstParseCheck() {}

    public static void main(String[] args) throws Exception {
        String path = DumpedPage.find(args[0]).toString();
        byte[] bytes = Files.readAllBytes(Paths.get(path));
        String source = new String(bytes, StandardCharsets.UTF_8);
        System.out.println("bundle: " + path + "  (" + bytes.length + " bytes)");

        long t0 = System.nanoTime();
        Context cx = Context.enter();
        try {
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setOptimizationLevel(-1); // parse/compile only, no JIT
            Scriptable scope = cx.initStandardObjects();
            cx.compileString(source, "bundle.js", 0, null); // compiles; does NOT execute
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("PARSE OK in " + ms + " ms  (" + (bytes.length / 1024) + " KiB)");
            System.exit(0);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("PARSE FAILED after " + ms + " ms");
            System.out.println("  " + e.getClass().getSimpleName() + ": " + firstLines(e.getMessage(), 4));
            // Rhino reports line/column in the message; also try to pinpoint via the source.
            System.exit(1);
        } finally {
            Context.exit();
        }
    }

    private static String firstLines(String s, int n) {
        if (s == null) {
            return "(no message)";
        }
        String[] lines = s.split("\n");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(n, lines.length); i++) {
            if (i > 0) {
                b.append('\n');
            }
            b.append("  ").append(lines[i].trim());
        }
        return b.toString();
    }
}
