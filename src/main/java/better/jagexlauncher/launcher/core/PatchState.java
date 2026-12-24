package better.jagexlauncher.launcher.core;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * What {@link Container} last found or made of a launcher: its path and the fingerprint (sha256) of its
 * decrypted page. Kept in patch-state.json in the working directory, which is the client's folder when the
 * stub runs the engine.
 */
public final class PatchState {

    private static final String FILE = "patch-state.json";

    public final String exePath;
    public final String fingerprint;
    public final int rulesetVersion;
    public final String source;
    public final long exeSize;
    public final long exeMtime;

    PatchState(String exePath, String fingerprint, int rulesetVersion, String source,
               long exeSize, long exeMtime) {
        this.exePath = exePath;
        this.fingerprint = fingerprint;
        this.rulesetVersion = rulesetVersion;
        this.source = source;
        this.exeSize = exeSize;
        this.exeMtime = exeMtime;
    }

    public static Path stateFile() {
        return stateFile(System.getProperty("user.dir"));
    }

    public static Path stateFile(String installDir) {
        return Paths.get(installDir).resolve(FILE);
    }

    /** The saved state for {@code exe} (null when none / from a different exe / unreadable). */
    public static PatchState load(String exePath) {
        try {
            Path f = stateFile();
            if (!Files.isRegularFile(f)) {
                return null;
            }
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(f)) {
                p.load(in);
            }
            if (!exePath.equals(p.getProperty("exePath"))) {
                return null;
            }
            String fp = p.getProperty("fingerprint");
            if (fp == null || fp.isEmpty()) {
                return null;
            }
            return new PatchState(exePath, fp,
                Integer.parseInt(p.getProperty("rulesetVersion", "0")),
                p.getProperty("source", "unknown"),
                Long.parseLong(p.getProperty("exeSize", "0")),
                Long.parseLong(p.getProperty("exeMtime", "0")));
        } catch (Exception e) {
            return null;
        }
    }

    public void save() {
        try {
            Path f = stateFile();
            if (f.getParent() != null) {
                Files.createDirectories(f.getParent());
            }
            Properties p = new Properties();
            p.setProperty("exePath", exePath);
            p.setProperty("fingerprint", fingerprint);
            p.setProperty("rulesetVersion", Integer.toString(rulesetVersion));
            p.setProperty("source", source);
            p.setProperty("exeSize", Long.toString(exeSize));
            p.setProperty("exeMtime", Long.toString(exeMtime));
            try (OutputStream out = Files.newOutputStream(f)) {
                p.store(out, "Written by the patching engine; see PatchState");
            }
        } catch (Exception e) {
            System.out.println("patch-state: could not write " + stateFile() + " (" + e.getMessage() + ")");
        }
    }
}
