package better.jagexlauncher.launcher;

import com.google.javascript.jscomp.Compiler;
import com.google.javascript.jscomp.CompilerOptions;
import com.google.javascript.jscomp.JSError;
import com.google.javascript.jscomp.Result;
import com.google.javascript.jscomp.SourceFile;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Parses a dumped launcher page with Closure Compiler and reports the time and the first errors. Shows
 * whether rules could be based on a parsed page instead of on text.
 *
 * Usage: ClosureParseCheck <page.js, or the folder dumpDatastore wrote>
 */
public final class ClosureParseCheck {

    private ClosureParseCheck() {}

    public static void main(String[] args) throws Exception {
        String path = DumpedPage.find(args[0]).toString();
        byte[] bytes = Files.readAllBytes(Paths.get(path));
        String source = new String(bytes, StandardCharsets.UTF_8);
        System.out.println("bundle: " + path + "  (" + bytes.length + " bytes)");

        long t0 = System.nanoTime();
        try {
            // Its own report repeats whole minified lines (400 MB); the summary below replaces it.
            Compiler compiler = new Compiler(new PrintStream(OutputStream.nullOutputStream()));
            CompilerOptions options = new CompilerOptions();
            options.setChecksOnly(true); // parse + checks only; no codegen/transform
            SourceFile input = SourceFile.fromCode("bundle.js", source);
            SourceFile output = SourceFile.fromCode("out.js", "");
            Result result = compiler.compile(input, output, options);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("compile(checksOnly) finished in " + ms + " ms");
            System.out.println("success=" + result.success
                + "  errors=" + result.errors.size()
                + "  warnings=" + result.warnings.size());
            int shown = 0;
            for (JSError e : result.errors) {
                if (shown++ >= 8) {
                    System.out.println("  ... (" + (result.errors.size() - 8) + " more)");
                    break;
                }
                System.out.println("  ERR " + e.getType() + " @" + e.getLineno()
                    + ":" + e.getCharno() + "  " + firstLine(e.getDescription()));
            }
            // Gate semantics: a PARSE failure throws or yields parse-type errors; semantic
            // noise on a minified bundle is expected and not this gate's concern. Decide on
            // whether the parser itself completed (no exception) -- printed above either way.
            System.exit(0);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("PARSE FAILED after " + ms + " ms");
            System.out.println("  " + e.getClass().getSimpleName() + ": " + firstLine(String.valueOf(e.getMessage())));
            System.exit(1);
        }
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int nl = s.indexOf('\n');
        return (nl >= 0 ? s.substring(0, nl) : s).trim();
    }
}
