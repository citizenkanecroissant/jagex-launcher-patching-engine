package better.jagexlauncher.launcher.core.channel;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Updates the engine jar from the {@link PatchChannel}, for the {@code selfUpdate} command.
 *
 * <p>The manifest's optional {@code patcher} section names the newest jar:
 * <pre>{@code
 * "patcher": { "minEngineVersion": 1,
 *              "latest": { "version": "1.3.0", "url": "…launcher-patcher.jar", "sha256": "…" } }
 * }</pre>
 *
 * <p>Update flow (best-effort, never fatal, short timeouts inherited from {@link PatchChannel}):
 * download → sha256 verify → stage as {@code <jar>.new} → swap. Windows cannot overwrite a
 * *running* jar, so the swap is attempted directly first; when that fails (because the engine
 * runs from that jar) a detached {@code cmd /c} move is
 * scheduled a few seconds out, i.e. after this JVM exits. Engine changes are rare, so the
 * primary hotfix path stays ruleset-only ({@link PatchChannel}); jar updates ride along.
 *
 * <p>{@code minEngineVersion} gates the update: a jar requiring a newer rules/engine schema than
 * this build understands is skipped (the ruleset channel would fail-open on its own anyway).
 */
public final class SelfUpdate {

    /**
     * This build's engine/schema level; manifests may require at most this. Raise it when plugins or rulesets can use
     * something new. 2: updates of plugins.
     */
    public static final int ENGINE_VERSION = 2;

    private SelfUpdate() {}

    /** The jar this JVM is running from (code source), or null when running from a classes dir. */
    public static Path runningJar() {
        try {
            URL code = SelfUpdate.class.getProtectionDomain().getCodeSource().getLocation();
            if (code == null) {
                return null;
            }
            // jar:-classpath entry: /C:/path/launcher-patcher.jar!/  -- plain -cp entry: file:/C:/x.jar
            String file = code.getFile();
            int bang = file.indexOf('!');
            if (bang >= 0) {
                file = file.substring(0, bang);
            }
            if (!file.endsWith(".jar")) {
                return null; // classes dir: not a jar deployment
            }
            String p = java.net.URLDecoder.decode(file, "UTF-8");
            // Windows file: URLs lead with a slash ("/C:/x.jar"); Paths.get rejects that form.
            if (p.length() > 2 && p.charAt(0) == '/' && p.charAt(2) == ':') {
                p = p.substring(1);
            }
            return java.nio.file.Paths.get(p);
        } catch (Exception ignored) {
            // not a jar: caller decides
        }
        return null;
    }

    // ---------------------------------------------------------------- versions

    /** This jar's version: {@code Implementation-Version} manifest attribute, else "0.0.0". */
    public static String currentVersion() {
        String v = System.getProperty("betterjagexlauncher.patcherVersion");
        if (v != null && !v.isEmpty()) {
            return v.trim();
        }
        try {
            Path jar = runningJar();
            if (jar != null) {
                return versionOf(jar);
            }
        } catch (Exception ignored) {
            // unreadable: fall through
        }
        return "0.0.0";
    }

    /** The {@code Implementation-Version} of an engine jar, or "0.0.0" when it has none. */
    public static String versionOf(Path jar) throws java.io.IOException {
        String version = attributeOf(jar, "Implementation-Version");
        return version == null ? "0.0.0" : version;
    }

    /** An attribute of the manifest of {@code jar}, or null when it has none. */
    public static String attributeOf(Path jar, String name) throws java.io.IOException {
        try (JarFile jf = new JarFile(jar.toFile())) {
            Manifest mf = jf.getManifest();
            String value = mf == null ? null : mf.getMainAttributes().getValue(name);
            return value == null || value.trim().isEmpty() ? null : value.trim();
        }
    }

    /** Dotted-integer version compare: &lt;0, 0, or &gt;0 as a is older/equal/newer than b. */
    public static int compareVersions(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? parseInt(pa[i]) : 0;
            int y = i < pb.length ? parseInt(pb[i]) : 0;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return 0;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- manifest section

    /**
     * Parse {@code patcher.latest} from a manifest document. Returns a two-element array
     * {@code {version, url}} or null when the section is absent/malformed (never throws).
     */
    @SuppressWarnings("unchecked")
    public static String[] parseLatest(String manifestJson, int[] minEngineOut) {
        try {
            Map<String, Object> doc = better.jagexlauncher.launcher.core.Json.object(manifestJson);
            Object p = doc.get("patcher");
            if (!(p instanceof Map)) {
                return null;
            }
            Map<String, Object> pm = (Map<String, Object>) p;
            Object mev = pm.get("minEngineVersion");
            if (minEngineOut != null && mev instanceof Number) {
                minEngineOut[0] = ((Number) mev).intValue();
            }
            Object latest = pm.get("latest");
            if (!(latest instanceof Map)) {
                return null;
            }
            Map<String, Object> lm = (Map<String, Object>) latest;
            Object version = lm.get("version");
            Object url = lm.get("url");
            if (version == null || url == null || url.toString().isEmpty()) {
                return null;
            }
            return new String[] { version.toString(), url.toString() };
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The {@code sha256} pin for {@code patcher.latest.url}, or null. */
    @SuppressWarnings("unchecked")
    public static String parseLatestSha(String manifestJson) {
        try {
            Map<String, Object> doc = better.jagexlauncher.launcher.core.Json.object(manifestJson);
            Object p = doc.get("patcher");
            if (!(p instanceof Map)) {
                return null;
            }
            Object latest = ((Map<String, Object>) p).get("latest");
            if (!(latest instanceof Map)) {
                return null;
            }
            Object sha = ((Map<String, Object>) latest).get("sha256");
            return sha == null ? null : sha.toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- update flow

    /**
     * Best-effort self-update of {@code jarPath} from the channel manifest. Returns true when a
     * new jar was staged (and swapped or scheduled). Every failure mode logs and returns false;
     * callers must treat this as advisory.
     */
    public static boolean tryUpdate(Path jarPath, PatchChannel.Fetcher fetcher) {
        try {
            String url = PatchChannel.manifestUrl();
            if (url.isEmpty() || PatchChannel.offline()) {
                return false;
            }
            String manifest = PatchChannel.manifestText(url, fetcher);
            if (manifest == null) {
                return false;
            }
            int[] minEngine = new int[] { 0 };
            String[] latest = parseLatest(manifest, minEngine);
            if (latest == null) {
                return false;
            }
            if (minEngine[0] > ENGINE_VERSION) {
                System.out.println("self-update: skipped (jar requires engine v" + minEngine[0]
                    + ", this build is v" + ENGINE_VERSION + ")");
                return false;
            }
            String current = currentVersion();
            if (compareVersions(latest[0], current) <= 0) {
                return false; // already current
            }
            System.out.println("self-update: v" + current + " -> v" + latest[0] + " (" + latest[1] + ")");
            String sha = parseLatestSha(manifest);
            if (sha == null) {
                System.out.println("self-update: the manifest has no sha256 for it; refusing");
                return false;
            }
            byte[] jar = fetcher.fetchBytes(latest[1]);
            if (!sha.equalsIgnoreCase(better.jagexlauncher.launcher.core.Bytes.sha256Hex(jar))) {
                System.out.println("self-update: sha256 MISMATCH; refusing to stage");
                return false;
            }
            Path staged = jarPath.resolveSibling(jarPath.getFileName() + ".new");
            Files.write(staged, jar);
            System.out.println("self-update: staged " + staged.getFileName());
            swap(jarPath, staged);
            return true;
        } catch (Exception e) {
            System.out.println("self-update: failed (" + e + "); continuing with the current jar");
            return false;
        }
    }

    /** Direct rename-swap; on failure (running jar on Windows) schedule a detached cmd move. */
    private static void swap(Path jarPath, Path staged) {
        try {
            Files.move(staged, jarPath, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("self-update: swapped in place");
            return;
        } catch (Exception locked) {
            // expected when this JVM is running from jarPath: schedule the swap for after exit
        }
        try {
            String q = "\"";
            String cmd = "ping -n 4 127.0.0.1 >nul & move /y " + q
                + staged.toAbsolutePath() + q + " " + q + jarPath.toAbsolutePath() + q;
            ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(
                jarPath.resolveSibling("self-update.log").toFile()));
            pb.start();
            System.out.println("self-update: jar in use; swap scheduled after exit ("
                + staged.getFileName() + " -> " + jarPath.getFileName() + ")");
        } catch (Exception e) {
            System.out.println("self-update: could not swap or schedule (" + e
                + "); the staged jar stays as " + staged.getFileName());
        }
    }
}
