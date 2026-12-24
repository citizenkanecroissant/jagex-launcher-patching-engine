package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import better.jagexlauncher.launcher.LauncherPatcher;
import better.jagexlauncher.launcher.core.channel.Updates;
import better.jagexlauncher.launcher.core.spa.SpaPatcher;

/** The work behind the commands of {@link LauncherPatcher}, except {@code component} and {@code launch}. */
public final class PatchOps {

    private static final Config CONFIG = Config.load();

    private PatchOps() {}
    /** Decrypt the datastore and extract its ZIP to {@code outDir} (Zip-Slip safe). */
    public static void dump(Path exe, Path outDir) throws Exception {
        byte[] data = Files.readAllBytes(exe);
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        Path root = outDir.toAbsolutePath().normalize();
        Files.createDirectories(root);
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            Path target = root.resolve(e.getKey()).normalize();
            if (!target.startsWith(root)) {
                throw new SecurityException("zip-slip entry rejected: " + e.getKey());
            }
            Files.createDirectories(target.getParent());
            Files.write(target, e.getValue());
        }
        System.out.println("Extracted " + entries.size() + " entries to " + root);
        int trailing = blob.body.length - blob.ctLen - Datastore.GCM_TAG_BYTES;
        if (trailing > 0) {
            System.out.println("Note: " + trailing + " trailing byte(s) after the GCM tag "
                    + "(the exe's Authenticode signature, which a changed launcher does not have).");
        }
    }

    /** Re-encrypt the files under {@code dir} into a launcher, reusing {@code baseExe}'s key + IV. */
    public static void repack(Path dir, Path baseExe, Path outExe) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(Files.readAllBytes(baseExe));
        Path root = dir.toAbsolutePath().normalize();
        Map<String, byte[]> entries = new LinkedHashMap<>();
        List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(Files::isRegularFile).sorted().collect(Collectors.toList());
        }
        for (Path f : files) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            entries.put(rel, Files.readAllBytes(f));
        }
        byte[] newBlob = Datastore.encryptBlob(blob, Datastore.writeZip(entries));
        Files.write(outExe, Bytes.concat(blob.prefix, newBlob));
        System.out.println("Repacked " + entries.size() + " entries into " + outExe);
    }

    /** Decrypt and report the bundle, the OSRS client list, and any workflow yamls. */
    public static void verify(Path exe) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(Files.readAllBytes(exe));
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        String jsName = Datastore.findBundle(entries);
        System.out.println("datastore decrypts OK; " + entries.size() + " entries; bundle=" + jsName);
        if (jsName != null) {
            String js = new String(entries.get(jsName), StandardCharsets.UTF_8);
            Matcher m = SpaPatcher.clientsArrayPattern(CONFIG).matcher(js);
            System.out.println("OSRS clients: " + (m.find() ? m.group() : "<array not found>"));
        }
        String yamls = entries.keySet().stream()
            .filter(n -> n.endsWith(".yaml") && !n.contains("/")).sorted()
            .collect(Collectors.joining(", "));
        System.out.println("workflow yamls: " + yamls);
    }

    /**
     * Tests a ruleset on a launcher without writing anything. Prints the fingerprint of the page, the
     * result per rule and the hash of the patched page, and exits with 1 when patching would fail.
     *
     * @param rulesetResource a file, or else a ruleset to load via {@link RulesRepository#loadText};
     *                        {@code null} for the bundled default.
     */
    public static void checkRules(Path exe, String rulesetResource) throws Exception {
        byte[] data = Files.readAllBytes(exe);
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        String jsName = Datastore.findBundle(entries);
        if (jsName == null) {
            throw new IllegalStateException("SPA bundle assets/index-*.js not found");
        }
        byte[] jsBytes = entries.get(jsName);
        String js = new String(jsBytes, StandardCharsets.UTF_8);
        System.out.println("bundle: " + jsName + "  sha256: " + Bytes.sha256Hex(jsBytes));
        // The positional resource wins; otherwise honor the global --ruleset=<resource> pin
        // (stripGlobalFlags sets the betterjagexlauncher.ruleset sysprop) before the bundled default.
        if (rulesetResource == null) {
            String pin = System.getProperty("betterjagexlauncher.ruleset");
            if (pin != null && !pin.isEmpty()) {
                rulesetResource = pin;
            }
        }
        String rulesetName = rulesetResource == null ? RulesRepository.DEFAULT_RESOURCE : rulesetResource;
        List<Rule> rules = rulesetResource == null
            ? RulesRepository.loadDefault()
            : RulesRepository.parseRules(Files.isRegularFile(Path.of(rulesetResource))
                ? Files.readString(Path.of(rulesetResource)) : RulesRepository.loadText(rulesetResource));
        System.out.println("ruleset: " + rulesetName + " (" + rules.size() + " rules)");
        Map<String, String> vars = RulesRepository.vars(CONFIG.clientId, CONFIG.label, CONFIG);
        List<String> status = new ArrayList<>();
        StringBuilder log = new StringBuilder();
        String patched;
        try {
            patched = RuleEngine.apply(js, rules, vars, log, status);
        } catch (Exception e) {
            System.err.println("checkRules: FAILED: " + e.getMessage());
            System.err.println("  the launcher was left untouched (dry run). If this is a fresh launcher"
                + " build, publish a ruleset with re-derived anchors — no patcher rebuild needed.");
            System.exit(1);
            return;
        }
        for (String s : status) {
            System.out.println("  " + s);
        }
        if (status.stream().anyMatch(s -> s.contains(RuleEngine.LEFT_OUT))) {
            System.err.println("checkRules: FAILED: a feature does not fit this launcher");
            System.exit(1);
        }
        System.out.println("postAsserts: OK (all " + countAsserts(rules) + " rule assertion(s) re-matched)");
        System.out.println("patched bundle sha256 (dry run, not written): "
            + Bytes.sha256Hex(patched.getBytes(StandardCharsets.UTF_8)));
        System.out.println("checkRules: OK");
    }

    private static int countAsserts(List<Rule> rules) {
        int n = 0;
        for (Rule r : rules) {
            if (r.postAssert != null) {
                n++;
            }
        }
        return n;
    }

    /** Patches {@code exe} in place, without a backup. Not repeatable; see {@link #installPatch}. */
    public static void patchInPlace(LauncherPatcher p, Path exe) throws Exception {
        byte[] original = Files.readAllBytes(exe);
        byte[] patched = p.patch(original);
        replace(exe, patched);
        System.out.println("Patched " + exe + " (added '" + p.label + "' client).");
    }

    /**
     * Like {@link #patchInPlace}, but leaves a launcher that already has the client alone: patching twice
     * would list the client twice.
     */
    public static void installPatch(LauncherPatcher p, Path exe) throws Exception {
        byte[] current = Files.readAllBytes(exe);
        if (hasClient(p, current)) {
            System.out.println("install: '" + p.label + "' already present in " + exe.getFileName()
                + "; left unchanged");
            return;
        }
        replace(exe, p.patch(current));
        System.out.println("install: '" + p.label + "' present exactly once in " + exe.getFileName());
    }

    /**
     * Writes a launcher through a file beside it, so that a crash or a full disk never leaves half a launcher.
     * Fails, without changing anything, while the launcher runs.
     */
    public static void replace(Path exe, byte[] data) throws java.io.IOException {
        Path next = exe.resolveSibling(exe.getFileName() + ".new");
        try {
            Updates.write(next, data);
            Files.move(next, exe, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(next);
        }
    }

    /** Whether the launcher lists this client or has its workflow. */
    public static boolean hasClient(LauncherPatcher p, byte[] data) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        if (entries.containsKey(p.clientId + ".yaml")) {
            return true;
        }
        String jsName = Datastore.findBundle(entries);
        Matcher clients = SpaPatcher.clientsArrayPattern(CONFIG)
            .matcher(jsName == null ? "" : new String(entries.get(jsName), StandardCharsets.UTF_8));
        return clients.find() && clients.group().contains("\"" + p.clientId + "\"");
    }

    /** Locates the installed Jagex Launcher, mirroring the installer's search; {@code null} if absent. */
    public static Path defaultLauncher() {
        for (String env : new String[] { "ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA" }) {
            String base = System.getenv(env);
            if (base == null || base.isEmpty()) {
                continue;
            }
            Path p = Paths.get(base, "Jagex Launcher", "JagexLauncher.exe");
            if (Files.exists(p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * The launcher named on the command line, to read. {@code installed} is the installed one. The name of a channel, such as
     * {@code production}, is a stock launcher that is downloaded if needed; see {@link LauncherSource}.
     */
    public static Path launcher(String argument) {
        if (LauncherSource.isChannel(argument)) {
            try {
                return LauncherSource.get(argument);
            } catch (Exception e) {
                System.err.println("launcher: " + e.getMessage());
                System.exit(1);
            }
        }
        return launcherToChange(argument);
    }

    /** As {@link #launcher}, without the channels: those files are shared by all tests. */
    public static Path launcherToChange(String argument) {
        Path exe = "installed".equals(argument) ? defaultLauncher() : Paths.get(argument);
        if (exe == null || !Files.isRegularFile(exe)) {
            System.err.println("Jagex Launcher not found"
                + (exe == null ? "" : " at " + exe) + "; pass the path to JagexLauncher.exe");
            System.exit(1);
        }
        return exe;
    }

    public static void require(boolean ok, String usage) {
        if (!ok) {
            System.err.println("usage: LauncherPatcher " + usage);
            System.exit(2);
        }
    }

    /**
     * Reports a failed command and exits with 1. A launcher that cannot be decrypted gets an explanation,
     * because the exception alone says nothing to a user.
     */
    public static void fail(String op, Exception e) {
        System.err.println(op + ": FAILED (" + e + ")");
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        if (root instanceof javax.crypto.AEADBadTagException) {
            System.err.println("  the launcher's encrypted datastore could not be decrypted with the embedded key");
            System.err.println("  (AES-GCM tag mismatch). This version may use another scheme; see");
            System.err.println("  docs/LAUNCHER_ANALYSIS.md. The launcher was left untouched.");
        }
        System.exit(1);
    }
}
