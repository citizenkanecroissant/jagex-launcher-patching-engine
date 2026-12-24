package better.jagexlauncher.launcher.core;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Paths on the command line of Java. It reads that in the code page of Windows and turns other letters into question marks, for
 * example of the user name \u0141ukasz on an English Windows. The short name that Windows gives such a folder, {@code UKASZ~1}, always
 * works.
 */
final class ShortPath {

    private ShortPath() {}

    /** {@code path}, or its short name when Java could not read it. Without a short name it stays as it is. */
    static Path of(Path path) {
        if (isReadable(path.toString())) {
            return path;
        }
        // Keep the last name when it is readable: a file that is replaced under its short name keeps that name.
        if (path.getParent() != null && isReadable(path.getFileName().toString())) {
            return of(path.getParent()).resolve(path.getFileName());
        }
        if (!Files.exists(path)) {
            return path;
        }
        try {
            ProcessBuilder cmd = new ProcessBuilder("cmd.exe", "/d", "/c", "for", "%I", "in", "(\"%BETTERJAGEXLAUNCHER_PATH%\")",
                "do", "@echo", "%~sI");
            cmd.environment().put("BETTERJAGEXLAUNCHER_PATH", path.toAbsolutePath().toString());
            Process process = cmd.redirectErrorStream(true).start();
            process.getOutputStream().close();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
            if (process.waitFor(5, TimeUnit.SECONDS) && isReadable(out) && Files.exists(Path.of(out))
                    && Files.isSameFile(path, Path.of(out))) {
                return Path.of(out);
            }
        } catch (java.io.IOException | InvalidPathException e) {
            System.out.println("component: no short name for " + path + " (" + e + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return path;
    }

    /** The same for a text that can be a path. */
    static String ofText(String text) {
        try {
            return isReadable(text) ? text : of(Path.of(text)).toString();
        } catch (InvalidPathException e) {
            return text;
        }
    }

    /** Whether {@code given} is what Java makes of {@code path} on its command line, and not the same. */
    static boolean isGarbled(String given, String path) {
        if (given.length() != path.length() || isReadable(path)) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            // A question mark, or a letter that looks like it.
            if (Character.toLowerCase(given.charAt(i)) != Character.toLowerCase(path.charAt(i))
                    && isReadable(path.substring(i, i + 1))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isReadable(String text) {
        String codePage = System.getProperty("sun.jnu.encoding", "US-ASCII");
        return Charset.forName(Charset.isSupported(codePage) ? codePage : "US-ASCII").newEncoder().canEncode(text);
    }
}
