package better.jagexlauncher.launcher;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.ComponentManager;
import better.jagexlauncher.launcher.core.Config;
import better.jagexlauncher.launcher.core.Container;
import better.jagexlauncher.launcher.core.Datastore;
import better.jagexlauncher.launcher.core.PatchOps;
import better.jagexlauncher.launcher.core.PatchState;
import better.jagexlauncher.launcher.core.spa.SpaPatcher;

/**
 * Runs adding, starting and removing components against a COPY of a launcher in target/matrix. The
 * launcher it copies is only read, which is checked at the end, and no window is opened.
 *
 * <p>Not covered: the stub and the launcher's own window. Try those by hand.
 */
public final class ContainerMatrix {

    private static final List<String[]> RESULTS = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: ContainerMatrix <path-to-pristine-JagexLauncher.exe>");
            System.exit(2);
        }
        Path source = stockLauncher(args[0]);
        // Deterministic, offline, identity-defaulted, window-less: the Maven task passes these too;
        // setting them here keeps the harness runnable straight from javac/java for ad-hoc checks.
        System.setProperty("betterjagexlauncher.offline", "true");
        System.setProperty("betterjagexlauncher.noLaunch", "true");
        System.setProperty("betterjagexlauncher.client.id",
            System.getProperty("betterjagexlauncher.client.id", "exampleclient"));
        System.setProperty("betterjagexlauncher.client.label",
            System.getProperty("betterjagexlauncher.client.label", "ExampleClient"));

        String sourceSha = Bytes.sha256Hex(Files.readAllBytes(source));
        Path matrixDir = Paths.get(System.getProperty("user.dir"));
        Path exe = matrixDir.resolve("JagexLauncher.matrix.exe");
        Path stateFile = matrixDir.resolve("patch-state.json");
        System.out.println("matrix: dir " + matrixDir + "  source " + source + "  sha " + sourceSha);

        LauncherPatcher p = new LauncherPatcher(
            System.getProperty("betterjagexlauncher.client.id"),
            System.getProperty("betterjagexlauncher.client.label"),
            matrixDir.toString());
        System.setProperty("betterjagexlauncher.exe", exe.toString());

        // The component state is kept inside the matrix dir, never the user's own.
        Path home = matrixDir.resolve("home");
        System.setProperty("betterjagexlauncher.installDir", home.toString());
        ComponentManager cm = new ComponentManager(home, matrixDir);
        ComponentManager.State installed = new ComponentManager.State();
        installed.installed.put(TestComponentProvider.ID, true);
        cm.saveState(installed);

        // M1: stock launcher + ruleset present -> dry-run says patch, real run patches + records state.
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(stateFile);
        String out = capture(() -> Container.launch(p, List.of(), true));
        check("M1 stock+dry-run: would patch", out.contains("DRY RUN") && out.contains("would patch and launch"), out);
        check("M1 stock+dry-run: exe untouched",
            sourceSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "dry run wrote the exe");
        out = capture(() -> Container.launch(p, List.of(), false));
        check("M1 stock+run: patched", out.contains("patched the launcher for this build"), out);
        byte[] patchedBytes = Files.readAllBytes(exe);
        check("M1 stock+run: client present", PatchOps.hasClient(p, patchedBytes), "hasClient=false");
        check("M1 stock+run: exe changed", !sourceSha.equalsIgnoreCase(Bytes.sha256Hex(patchedBytes)), "exe unchanged");
        check("M1 stock+run: state recorded", Files.isRegularFile(stateFile)
            && PatchState.load(exe.toString()) != null
            && exe.toString().equals(PatchState.load(exe.toString()).exePath), "no state");

        // M2: patched + ruleset present -> no-op relaunch (idempotent via state + markers).
        String patchedSha = Bytes.sha256Hex(patchedBytes);
        out = capture(() -> Container.launch(p, List.of(), false));
        check("M2 patched: no-op relaunch", out.contains("patched for the current version"), out);
        check("M2 patched: exe untouched", patchedSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe changed");

        // M2b: adding the component again must not add a second client.
        cm.applyComponent(new TestComponentProvider(), exe);
        check("M2b re-add: exe untouched", patchedSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe changed");

        // M3: stock + NO fitting ruleset (the component's anchor is missing) -> vanilla, nothing written.
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(stateFile);
        System.setProperty(TestComponentProvider.BROKEN, "true");
        try {
            out = capture(() -> Container.launch(p, List.of(), true));
            check("M3 no-ruleset+dry-run: would go vanilla",
                out.contains("DRY RUN") && out.contains("would launch vanilla") && out.contains("a component failed to apply"), out);
            out = capture(() -> Container.launch(p, List.of(), false));
            check("M3 no-ruleset: exe untouched",
                sourceSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe was modified");
            check("M3 no-ruleset: no state written", !Files.isRegularFile(stateFile), "state written");
        } finally {
            System.clearProperty(TestComponentProvider.BROKEN);
        }

        // M4: state mismatch (exe swapped under the recorded state) -> re-evaluate, launch as-is.
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        capture(() -> Container.launch(p, List.of(), false)); // patch it for real first
        String realState = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8)
            .replaceAll("fingerprint=[0-9a-f]+", "fingerprint=" + "0".repeat(64));
        Files.write(stateFile, realState.getBytes(StandardCharsets.UTF_8));
        String mismatchedSha = Bytes.sha256Hex(Files.readAllBytes(exe));
        out = capture(() -> Container.launch(p, List.of(), true));
        check("M4 mismatch+dry-run: re-evaluates patched", out.contains("already patched"), out);
        check("M4 mismatch: exe untouched", mismatchedSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe changed");

        // M5: self-update simulation -- pristine exe replaces the patched one -> re-patched on next launch.
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(stateFile);
        out = capture(() -> Container.launch(p, List.of(), true));
        check("M5 self-update+dry-run: would re-patch", out.contains("would patch and launch"), out);
        out = capture(() -> Container.launch(p, List.of(), false));
        check("M5 self-update: re-patched", out.contains("patched the launcher for this build"), out);
        check("M5 self-update: client present again", PatchOps.hasClient(p, Files.readAllBytes(exe)), "hasClient=false");

        // M7: removing the only component gives back the stock launcher, byte for byte.
        cm.remove(TestComponentProvider.ID, exe);
        check("M7 remove: stock launcher restored",
            sourceSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe is not the stock launcher");
        check("M7 remove: state cleared", cm.loadState().installed.isEmpty(), "still installed");

        // M8: a launcher patched some other way has no known stock copy, so removal must refuse.
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        p.patchInPlace(exe);
        String foreignSha = Bytes.sha256Hex(Files.readAllBytes(exe));
        ComponentManager.State foreign = new ComponentManager.State();
        foreign.installed.put(TestComponentProvider.ID, true);
        cm.saveState(foreign);
        String refusal = "";
        try {
            cm.remove(TestComponentProvider.ID, exe);
        } catch (IllegalStateException e) {
            refusal = e.getMessage();
        }
        check("M8 unknown patch: removal refused", refusal.contains("no known stock copy"), "message: " + refusal);
        check("M8 unknown patch: exe untouched",
            foreignSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe changed");

        // M9: a component that was never added counts as removed...
        cm.saveState(new ComponentManager.State());
        Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
        cm.remove(TestComponentProvider.ID, exe);
        check("M9 never added: exe untouched",
            sourceSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(exe))), "exe changed");
        // ...unless the launcher carries it anyway.
        p.patchInPlace(exe);
        refusal = "";
        try {
            cm.remove(TestComponentProvider.ID, exe);
        } catch (IllegalStateException e) {
            refusal = e.getMessage();
        }
        check("M9 carried without a record: removal refused", refusal.contains("no record"), "message: " + refusal);

        // M6: hygiene invariants -- no backup file ever, source launcher byte-identical.
        List<String> backups = new ArrayList<>();
        try (var stream = Files.list(matrixDir)) {
            stream.forEach(f -> {
                String n = f.getFileName().toString().toLowerCase();
                if (n.contains("backup")) {
                    backups.add(n);
                }
            });
        }
        check("M6 no backup files", backups.isEmpty(), "found " + backups);
        check("M6 source launcher untouched",
            sourceSha.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(source))), "SOURCE CHANGED");

        System.out.println();
        int failed = 0;
        for (String[] r : RESULTS) {
            System.out.println((r[0].startsWith("FAIL") ? "  [FAIL] " : "  [ ok ] ") + r[0]);
            if (r[0].startsWith("FAIL") && r.length > 1 && !r[1].isEmpty()) {
                String detail = r[1].length() > 600 ? r[1].substring(0, 600) + "..." : r[1];
                System.out.println("         " + detail.replace("\n", "\n         "));
                failed++;
            }
        }
        System.out.println("containerMatrix: " + (RESULTS.size() - failed) + "/" + RESULTS.size() + " checks passed");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void check(String name, boolean ok, String detail) {
        RESULTS.add(new String[]{(ok ? "ok: " : "FAIL: ") + name, ok ? "" : detail});
    }

    /** The launcher {@code exe}, or the stock copy beside it (*-backup) when that one was changed already. */
    static Path stockLauncher(String exe) {
        Path source = PatchOps.launcher(exe).toAbsolutePath();
        if (isPatched(source.toString())) {
            Path backup = findPristineBackup(source);
            if (backup != null) {
                System.out.println("source exe already carries a client; using pristine backup " + backup);
                return backup;
            }
            System.out.println("WARNING -- no pristine source; the 'stock' checks test an already-patched exe and"
                + " may fail");
        }
        return source;
    }

    /** True when the exe at {@code path} carries the client (datastore decrypt + client scan). */
    private static boolean isPatched(String path) {
        try {
            Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(
                Datastore.splitBlob(Files.readAllBytes(Paths.get(path).toAbsolutePath()))));
            String js = new String(entries.get(Datastore.findBundle(entries)), StandardCharsets.UTF_8);
            byte[] update = entries.get("selfupdate.yaml");
            if (update != null && new String(update, StandardCharsets.UTF_8).contains(".applyComponents:")) {
                return true; // a plugin without a client
            }
            // Any client besides the built-in osrs_* ones, whatever it is called.
            var clients = SpaPatcher.clientsArrayPattern(Config.load()).matcher(js);
            return !clients.find() || !clients.group().matches("\\[\"osrs_[a-z]+\"(,\"osrs_[a-z]+\")*\\]");
        } catch (Exception e) {
            System.out.println("matrix: cannot inspect source (" + e + "); assuming pristine");
            return false;
        }
    }

    /** The first readable {@code *-backup} beside {@code exe} that is NOT patched. */
    private static Path findPristineBackup(Path exe) {
        Path dir = exe.toAbsolutePath().getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        List<Path> candidates;
        try (var stream = Files.list(dir)) {
            candidates = stream
                .map(Path::toAbsolutePath)
                .filter(p -> p.getFileName().toString().toLowerCase().endsWith("-backup"))
                .sorted()
                .collect(java.util.stream.Collectors.toList());
        } catch (Exception e) {
            return null;
        }
        for (Path c : candidates) {
            if (!isPatched(c.toString())) {
                return c;
            }
        }
        return null;
    }

    /** Runs the action with stdout captured (and echoed to the real console). */
    private static String capture(ThrowingRunnable action) {
        PrintStream real = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream tee = new PrintStream(new java.io.OutputStream() {
            @Override public void write(int b) {
                buf.write(b);
                real.write(b);
            }
        }, true);
        System.setOut(tee);
        try {
            action.run();
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            System.setOut(real);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private ContainerMatrix() {}
}
