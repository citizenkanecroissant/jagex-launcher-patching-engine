package better.jagexlauncher.launcher;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Finds the launcher's page for the parse checks. */
final class DumpedPage {

    private DumpedPage() {}

    /** {@code path} itself, or the page in it when it is a folder written by dumpDatastore. */
    static Path find(String path) throws IOException {
        Path given = Paths.get(path);
        Path assets = given.resolve("assets");
        if (Files.isDirectory(assets)) {
            try (DirectoryStream<Path> pages = Files.newDirectoryStream(assets, "index-*.js")) {
                Path newest = null; // older dumps may still be there
                for (Path page : pages) {
                    if (newest == null
                            || Files.getLastModifiedTime(page).compareTo(Files.getLastModifiedTime(newest)) > 0) {
                        newest = page;
                    }
                }
                if (newest != null) {
                    return newest;
                }
            }
        }
        if (!Files.isRegularFile(given)) {
            throw new IOException("no page at " + given + "; run dumpDatastore first, or pass -Dbundle=<page.js>");
        }
        return given;
    }
}
