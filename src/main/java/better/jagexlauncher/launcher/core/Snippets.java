package better.jagexlauncher.launcher.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Loads the larger pieces of JavaScript that rules insert, which plugins keep in resource files.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>the system property / env override {@code betterjagexlauncher.snippetsDir} (a directory tree whose
 *       layout mirrors {@code src/main/resources}) — dev iteration without a rebuild;</li>
 *   <li>the resource in the jar of the plugin that is being applied, else on the classpath.</li>
 * </ol>
 *
 * <p>Snippet files may contain {@code %%NAME%%} tokens; see {@link #fill}. They have no braces
 * because JavaScript itself contains {@code }} sequences.
 */
public final class Snippets {

    private static final Map<String, String> CACHE = new LinkedHashMap<>();

    private Snippets() {}

    /** Directory override, if set, that mirrors the resources layout (dev builds). */
    private static Path snippetsDir() {
        String prop = System.getProperty("betterjagexlauncher.snippetsDir");
        if (prop == null || prop.isEmpty()) {
            prop = System.getenv("BETTERJAGEXLAUNCHER_SNIPPETS_DIR");
        }
        return (prop == null || prop.isEmpty()) ? null : Paths.get(prop);
    }

    /** Loads the resource {@code name} as UTF-8 text; throws if absent. */
    public static synchronized String load(String name) {
        String cached = CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        String text = read(name);
        CACHE.put(name, text);
        return text;
    }

    private static String read(String name) {
        Path dir = snippetsDir();
        if (dir != null) {
            Path root = dir.toAbsolutePath().normalize();
            Path f = root.resolve(name).normalize();
            if (!f.startsWith(root)) {
                throw new IllegalArgumentException("snippet path escapes snippets dir: " + name);
            }
            if (Files.isRegularFile(f)) {
                try {
                    return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException("snippet " + name + " unreadable in " + dir, e);
                }
            }
            // fall through to the classpath copy when the override lacks the file
        }
        try (InputStream in = resource(name)) {
            if (in == null) {
                throw new IllegalStateException("snippet resource not found: " + name
                    + (dir != null ? " (also absent from snippets dir " + dir + ")" : ""));
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("snippet " + name + " unreadable", e);
        }
    }

    /** The component being applied may come from its own jar ({@link ComponentLoader}); then the classpath. */
    private static InputStream resource(String name) {
        ClassLoader component = Thread.currentThread().getContextClassLoader();
        InputStream in = component == null ? null : component.getResourceAsStream(name);
        return in != null ? in : Snippets.class.getClassLoader().getResourceAsStream(name);
    }

    /** Replaces every {@code %%NAME%%} token in {@code template} with the mapped payload. */
    public static String fill(String template, Map<String, String> tokens) {
        String out = template;
        for (Map.Entry<String, String> e : tokens.entrySet()) {
            out = out.replace("%%" + e.getKey() + "%%", e.getValue());
        }
        return out;
    }
}