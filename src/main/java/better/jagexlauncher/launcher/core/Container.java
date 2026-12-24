package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import better.jagexlauncher.launcher.LauncherPatcher;

/**
 * Starts the Jagex Launcher, after adding the installed components again when an update removed them. Not
 * needed normally: {@link UpdateStep} does that during the update. container-launcher.exe runs this.
 *
 * <p>A launcher that already has this folder's client is started as it is. Otherwise every installed
 * component is applied with the rules from its own jar. When one fails, or nothing is installed, the
 * launcher is started all the same. {@link PatchState} records the result.
 */
public final class Container {

    private Container() {}

    /**
     * Starts the launcher with the arguments {@code passthrough}. Returns its exit code, or 1 when it was
     * not found or could not be started.
     */
    public static int launch(LauncherPatcher p, List<String> passthrough) {
        return launch(p, passthrough, Boolean.getBoolean("betterjagexlauncher.dryRun"));
    }

    /**
     * @param dryRun only report what would happen; write and start nothing
     */
    public static int launch(LauncherPatcher p, List<String> passthrough, boolean dryRun) {
        // For tests: another launcher than the installed one.
        String override = System.getProperty("betterjagexlauncher.exe");
        Path exe = override != null && !override.isEmpty()
            ? Paths.get(override)
            : PatchOps.defaultLauncher();
        if (exe == null || !Files.exists(exe)) {
            System.err.println("launch: Jagex Launcher not found; nothing to launch");
            return 1;
        }
        System.out.println("launch: launcher " + exe);

        byte[] data;
        String fingerprint = null;
        try {
            data = Files.readAllBytes(exe);
            Datastore.Blob blob = Datastore.splitBlob(data);
            Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
            String jsName = Datastore.findBundle(entries);
            if (jsName == null) {
                if (dryRun) {
                    System.out.println("launch: DRY RUN -- SPA bundle not found; would launch vanilla");
                    return 0;
                }
                System.out.println("launch: SPA bundle not found; cannot fingerprint; launching vanilla");
                return start(exe, passthrough);
            }
            fingerprint = Bytes.sha256Hex(entries.get(jsName));
        } catch (Exception e) {
            // A launcher we cannot read is never changed.
            if (dryRun) {
                System.out.println("launch: DRY RUN -- cannot inspect the launcher (" + e
                    + "); would launch vanilla");
                return 0;
            }
            System.out.println("launch: cannot inspect the launcher (" + e + "); launching vanilla");
            return start(exe, passthrough);
        }
        System.out.println("launch: bundle fingerprint " + fingerprint);

        PatchState state = PatchState.load(exe.toString());

        // The client is there already: start the launcher as it is.
        boolean patched = false;
        try {
            patched = PatchOps.hasClient(p, data);
        } catch (Exception e) {
            System.out.println("launch: could not inspect client presence (" + e + ")");
        }
        if (patched) {
            if (dryRun) {
                System.out.println("launch: DRY RUN -- launcher already patched; would launch as-is");
                return 0;
            }
            if (state == null || !fingerprint.equals(state.fingerprint)) {
                // Record the current generation so the next launch is a clean no-op.
                PatchState s = new PatchState(exe.toString(), fingerprint, 0, "pre-existing",
                        sizeOf(exe), mtimeOf(exe));
                s.save();
                System.out.println("launch: launcher already carries the client; recorded state, launching");
            } else {
                System.out.println("launch: patched for the current version; launching");
            }
            return start(exe, passthrough);
        }

        // A stock launcher, for example after an update: add the installed components again.
        ComponentManager cm = new ComponentManager(ComponentManager.defaultHome(), Paths.get(p.installDir));
        ComponentManager.State compState;
        try {
            compState = cm.loadState();
        } catch (RuntimeException e) {
            System.out.println("launch: " + firstLine(e) + "; launching vanilla");
            return dryRun ? 0 : start(exe, passthrough);
        }
        if (compState.installed.isEmpty()) {
            if (dryRun) {
                System.out.println("launch: DRY RUN -- no components installed; would launch vanilla");
                return 0;
            }
            System.out.println("launch: no components installed; launching vanilla");
            return start(exe, passthrough);
        }
        if (dryRun) {
            byte[] preview = data;
            for (ComponentProvider c : cm.discover()) {
                if (compState.installed.getOrDefault(c.id(), false)) {
                    try {
                        preview = cm.patch(c, preview);
                    } catch (Exception e) {
                        System.out.println("launch: a component failed to apply: '" + c.id() + "' (" + firstLine(e) + ")");
                    }
                }
            }
            System.out.println("launch: DRY RUN -- " + (preview == data
                ? "nothing to apply; would launch vanilla" : "would patch and launch"));
            return 0;
        }
        List<String> failed;
        try (ComponentLock lock = ComponentLock.take(ComponentManager.defaultHome(), 60)) {
            failed = cm.applyInstalled(exe);
        } catch (Exception e) {
            failed = List.of(firstLine(e));
        }
        if (!failed.isEmpty()) {
            System.out.println("launch: a component failed to apply: " + String.join(", ", failed));
        }
        String patchedFingerprint = fingerprintOf(readOrEmpty(exe));
        if (patchedFingerprint != null && !patchedFingerprint.equals(fingerprint)) {
            new PatchState(exe.toString(), patchedFingerprint, 0, "container", sizeOf(exe), mtimeOf(exe)).save();
            System.out.println("launch: patched the launcher for this build; launching");
        }
        return start(exe, passthrough);
    }

    /**
     * Starts the launcher, waits for it and returns its exit code. For tests,
     * {@code -Dbetterjagexlauncher.noLaunch=true} skips only the start.
     */
    private static int start(Path exe, List<String> passthrough) {
        if (Boolean.getBoolean("betterjagexlauncher.noLaunch")) {
            System.out.println("launch: launcher not started (betterjagexlauncher.noLaunch=true)");
            return 0;
        }
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(exe.toString());
            if (passthrough != null) {
                cmd.addAll(passthrough);
            }
            // Nobody reads its output, and it would wait when that is full.
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Path dir = exe.toAbsolutePath().getParent();
            if (dir != null) {
                pb.directory(dir.toFile());
            }
            Process proc = pb.start();
            int rc = proc.waitFor();
            System.out.println("launch: launcher exited with code " + rc);
            return rc;
        } catch (Exception e) {
            System.err.println("launch: could not start the launcher (" + e + ")");
            return 1;
        }
    }

    /** sha256 of the (decrypted) bundle of {@code exeBytes}; null when it cannot be inspected. */
    private static String fingerprintOf(byte[] exeBytes) {
        try {
            Datastore.Blob blob = Datastore.splitBlob(exeBytes);
            Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
            String jsName = Datastore.findBundle(entries);
            return jsName == null ? null : Bytes.sha256Hex(entries.get(jsName));
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readOrEmpty(Path exe) {
        try {
            return Files.readAllBytes(exe);
        } catch (java.io.IOException e) {
            return new byte[0];
        }
    }

    private static long sizeOf(Path exe) {
        try {
            return Files.size(exe);
        } catch (Exception e) {
            return 0;
        }
    }

    private static long mtimeOf(Path exe) {
        try {
            return Files.getLastModifiedTime(exe).toMillis();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String firstLine(Exception e) {
        String m = String.valueOf(e.getMessage());
        int nl = m.indexOf('\n');
        return nl < 0 ? m : m.substring(0, nl);
    }
}
