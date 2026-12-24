package better.jagexlauncher.launcher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ServiceLoader;
import java.util.List;
import java.util.Map;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.ComponentManager;
import better.jagexlauncher.launcher.core.ComponentProvider;
import better.jagexlauncher.launcher.core.Config;
import better.jagexlauncher.launcher.core.Datastore;
import better.jagexlauncher.launcher.core.PatchOps;
import better.jagexlauncher.launcher.core.WorkflowProvider;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.spa.SpaPatcher;

/**
 * The command line of the engine, and the one-shot patch behind its {@code patch} and {@code install}
 * commands. Clients and features are normally added with {@code component add}, which works through
 * {@link ComponentManager} instead; see README.md.
 *
 * <p>The launcher keeps its user interface in an encrypted ZIP at the end of its exe. {@link Datastore}
 * finds the ZIP and its key in the file itself, and {@code patch-rules.json} finds the places to change
 * from stable names in the page, never from minified ones. That is why one engine works for many
 * launcher builds. docs/LAUNCHER_ANALYSIS.md describes the format.
 */
public final class LauncherPatcher {

    // ---------------------------------------------------------------- configuration

    /** Launcher-tracking values; see {@code launcher-patcher.properties}. */
    private static final Config CONFIG = Config.load();

    public final String clientId;     // new client id, e.g. "exampleclient"
    public final String label;        // dropdown label, e.g. "ExampleClient"
    public final String member;       // enum member name, e.g. "EXAMPLECLIENT"
    public final String installDir; // folder the client launches from
    private final SpaPatcher spa;

    public LauncherPatcher(String clientId, String label, String installDir) {
        this.clientId = clientId;
        this.label = label;
        this.member = clientId.toUpperCase();
        this.installDir = installDir;
        this.spa = new SpaPatcher(clientId, label, member, installDir, CONFIG);
    }

    // ---------------------------------------------------------------- entry point

    public static void main(String[] args) throws Exception {
        args = stripGlobalFlags(args);
        String cmd = args.length > 0 ? args[0] : "";
        switch (cmd) {
            case "component": { // component <list|add|remove> [id] -- one component
                PatchOps.require(args.length >= 2, "component <list|add|remove> [id]");
                componentCmd(args);
                break;
            }
            case "patch": {   // patch <launcher.exe> <installDir> [clientId] [label]
                PatchOps.require(args.length >= 3, "patch <launcher.exe> <installDir> [clientId] [label]");
                String cid = args.length > 3 ? args[3] : CONFIG.clientId;
                String label = args.length > 4 ? args[4] : CONFIG.label;
                PatchOps.require(!cid.isEmpty() && !label.isEmpty(),
                    "patch: no client identity configured (pass [clientId] [label], or put client.id/"
                        + "client.label in a launcher-patcher.properties next to the engine jar)");
                try {
                    new LauncherPatcher(cid, label, args[2]).patchInPlace(Paths.get(args[1]));
                } catch (Exception e) {
                    PatchOps.fail("patch", e);
                }
                break;
            }
            case "install": { // install <launcher.exe> <installDir> [clientId] [label] -- idempotent, reinstall-safe
                PatchOps.require(args.length >= 3, "install <launcher.exe> <installDir> [clientId] [label]");
                String cid = args.length > 3 ? args[3] : CONFIG.clientId;
                String lbl = args.length > 4 ? args[4] : CONFIG.label;
                PatchOps.require(!cid.isEmpty() && !lbl.isEmpty(),
                    "install: no client identity configured (pass [clientId] [label], or put client.id/"
                        + "client.label in a launcher-patcher.properties next to the engine jar)");
                try {
                    new LauncherPatcher(cid, lbl, args[2]).installPatch(Paths.get(args[1]));
                } catch (Exception e) {
                    PatchOps.fail("install", e);
                }
                break;
            }
            case "launch": { // launch <installDir> [passthrough args...] -- what the stub runs
                PatchOps.require(args.length >= 2, "launch <installDir> [passthrough args...]");
                PatchOps.require(!CONFIG.clientId.isEmpty() && !CONFIG.label.isEmpty(),
                    "launch: no client identity configured (client.id/client.label in a "
                        + "launcher-patcher.properties next to the engine jar, or -Dbetterjagexlauncher.client.*)");
                List<String> passthrough = new java.util.ArrayList<>(java.util.Arrays.asList(args).subList(2, args.length));
                System.exit(better.jagexlauncher.launcher.core.Container
                    .launch(new LauncherPatcher(CONFIG.clientId, CONFIG.label, args[1]), passthrough));
                break;
            }
            case "reapply": { // reapply <launcher.exe> -- run by the launcher's own update when prepareUpdate could not; see UpdateStep
                PatchOps.require(args.length >= 2, "reapply <launcher.exe>");
                System.exit(better.jagexlauncher.launcher.core.Reapply.run(ComponentManager.launcherAt(args[1])));
                break;
            }
            case "fetchUpdates": { // fetchUpdates [download folder] -- run by the launcher's own update; see UpdateStep
                System.exit(better.jagexlauncher.launcher.core.FetchUpdates.run(
                    args.length < 2 || args[1].matches(".*[{?].*") ? null : java.nio.file.Paths.get(args[1])));
                break;
            }
            case "prepareUpdate": { // run by the launcher's own update, on its update screen; see UpdateStep
                System.exit(better.jagexlauncher.launcher.core.PrepareUpdate.run(
                    java.util.Arrays.asList(args).subList(1, args.length)));
                break;
            }
            case "swapUpdate": { // run by prepareUpdate; replaces the files when the launcher has closed
                System.exit(better.jagexlauncher.launcher.core.SwapUpdate.run(
                    java.util.Arrays.asList(args).subList(1, args.length)));
                break;
            }
            case "checkUpdates": { // checkUpdates <launcher.exe> -- run by the launcher when it starts; see UpdateStep
                PatchOps.require(args.length >= 2, "checkUpdates <launcher.exe>");
                System.exit(better.jagexlauncher.launcher.core.CheckUpdates.run(ComponentManager.launcherAt(args[1])));
                break;
            }
            case "dump": {    // dump <launcher.exe> <outDir>   -- decrypt + extract the datastore ZIP
                PatchOps.require(args.length >= 3, "dump <launcher.exe> <outDir>");
                PatchOps.dump(PatchOps.launcher(args[1]), Paths.get(args[2]));
                break;
            }
            case "repack": {  // repack <dir> <base.exe> <out.exe>  -- re-encrypt an edited folder
                PatchOps.require(args.length >= 4, "repack <dir> <base-launcher.exe> <out.exe>");
                PatchOps.repack(Paths.get(args[1]), PatchOps.launcher(args[2]), Paths.get(args[3]));
                break;
            }
            case "verify": {  // verify <launcher.exe>  -- decrypt and report the client list
                PatchOps.require(args.length >= 2, "verify <launcher.exe>");
                PatchOps.verify(PatchOps.launcher(args[1]));
                break;
            }
            case "selfUpdate": { // selfUpdate [jarPath]  -- manual/CI jar update from the channel
                Path jar = args.length > 1 ? Paths.get(args[1]) : SelfUpdate.runningJar();
                PatchOps.require(jar != null, "selfUpdate: cannot locate the running jar; pass jarPath");
                boolean updated = SelfUpdate.tryUpdate(jar, PatchChannel.http());
                System.out.println(updated
                    ? "selfUpdate: new jar staged/swapped"
                    : "selfUpdate: nothing to do (offline, no channel, or already current)");
                break;
            }
            case "publishComponent":
            case "publishRule": { // <file> <empty folder> [options]  -- prepare a release
                try {
                    better.jagexlauncher.launcher.core.channel.Publisher.main(args[0],
                        java.util.Arrays.asList(args).subList(1, args.length));
                } catch (Exception e) {
                    PatchOps.fail(args[0], e);
                }
                break;
            }
            case "newSigningKey": { // newSigningKey <folder>  -- key pair for the channel's signatures
                PatchOps.require(args.length >= 2, "newSigningKey <folder>");
                try {
                    better.jagexlauncher.launcher.core.channel.SigningKey.create(Paths.get(args[1]));
                } catch (Exception e) {
                    PatchOps.fail("newSigningKey", e);
                }
                break;
            }
            case "checkRules": { // checkRules <launcher.exe> [rulesetResource]  -- dry-run the ruleset
                PatchOps.require(args.length >= 2, "checkRules <launcher.exe> [rulesetResource]");
                try {
                    PatchOps.checkRules(PatchOps.launcher(args[1]), args.length > 2 ? args[2] : null);
                } catch (Exception e) {
                    PatchOps.fail("checkRules", e);
                }
                break;
            }
            case "checkPlugins": { // checkPlugins <launcher.exe>  -- dry-run every plugin on the classpath
                PatchOps.require(args.length >= 2, "checkPlugins <launcher.exe>");
                try {
                    List<String> problems = ComponentManager.check(
                        java.nio.file.Files.readAllBytes(PatchOps.launcher(args[1])));
                    problems.forEach(problem -> System.err.println("checkPlugins: " + problem));
                    System.out.println("checkPlugins: " + (problems.isEmpty() ? "OK" : "FAILED"));
                    System.exit(problems.isEmpty() ? 0 : 1);
                } catch (Exception e) {
                    PatchOps.fail("checkPlugins", e);
                }
                break;
            }
            default:
                System.err.println("usage: LauncherPatcher <command> [global flags] ...\n"
                    + "  global flags: --offline (skip channel network)  --ruleset=<resource> (pin ruleset)\n"
                    + "  patch  <launcher.exe> <installDir> [clientId=" + CONFIG.clientId
                    + "] [label=" + CONFIG.label + "]\n"
                    + "  install <launcher.exe> <installDir> [clientId] [label]  (idempotent patch; reinstall-safe)\n"
                    + "  dump   <launcher.exe> <outDir>                 (decrypt + extract the ZIP)\n"
                    + "  repack <dir> <base-launcher.exe> <out.exe>     (re-encrypt an edited folder)\n"
                    + "  verify <launcher.exe>                          (report the client list)\n"
                    + "  checkRules <launcher.exe> [rulesetResource]"
                    + "  (dry-run the declarative ruleset against the bundle; exit 0 = fits)\n"
                    + "  checkPlugins <launcher.exe>"
                    + "                    (dry-run every plugin on the classpath; exit 0 = all fit)\n"
                    + "  publishComponent <jar> <folder> [--min-engine=<n>] [--no-updates]\n"
                    + "  publishRule <ruleset.json> <folder> [--fingerprint=<sha256 or channel>] [--min-plugin=<x.y.z>]\n"
                    + "              [--jar=<the engine or plugin that it is for>]\n"
                    + "      both: [--current=<folder with the released manifest>] [--base-url=<url>]\n"
                    + "      (prepare a signed release; the key comes from BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY)\n"
                    + "  newSigningKey <folder>                         (make the key pair that signs the manifest)\n"
                    + "  selfUpdate [jarPath]"
                    + "  (best-effort jar update from the channel manifest's patcher.latest)\n"
                    + "  launch <installDir> [passthrough args...]"
                    + "  (start the launcher; adds the installed components again if an update removed them)\n"
                    + "  reapply <launcher.exe>"
                    + "                         (add the installed components again; the launcher's update runs this)\n"
                    + "  fetchUpdates                                   (download newer versions of the installed"
                    + " components; the launcher's update runs this)\n"
                    + "  prepareUpdate, swapUpdate, checkUpdates        (only for the launcher's own update and start)\n"
                    + "  component <list|add|remove> [id]               (add or remove a plugin's component)\n"
                    + "  <launcher.exe> can be 'installed' for dump, repack, verify, checkRules and checkPlugins, or a channel\n"
                    + "  of Jagex's update server, " + better.jagexlauncher.launcher.core.LauncherSource.CHANNELS
                    + ": a stock launcher, downloaded if needed");
                System.exit(2);
        }
    }

    /** {@code component <list|add|remove> [id]}; see {@link ComponentManager}. */
    private static void componentCmd(String[] args) throws Exception {
        String sub = args[1];
        // Where the client itself is installed; the installer passes its own target folder.
        String clientDir = System.getProperty("betterjagexlauncher.clientDir", "");
        ComponentManager cm = new ComponentManager(ComponentManager.defaultHome(),
            clientDir.isEmpty() ? null : Paths.get(clientDir));
        switch (sub) {
            case "list": {
                List<ComponentProvider> all = cm.discover();
                ComponentManager.State state = cm.loadState();
                System.out.println("components (" + all.size() + " available, " + state.installed.size() + " installed):");
                for (ComponentProvider c : all) {
                    String installed = state.installed.getOrDefault(c.id(), false) ? "installed" : "available";
                    System.out.printf("  %-16s %-14s [%s] — %s%n", c.id(), c.label(), installed, c.description());
                }
                break;
            }
            case "add": {
                PatchOps.require(args.length >= 3, "component add <componentId>");
                changeComponents(cm, args, () -> cm.add(args[2]));
                break;
            }
            case "remove": {
                PatchOps.require(args.length >= 3, "component remove <componentId>");
                changeComponents(cm, args, () -> cm.remove(args[2]));
                break;
            }
            case "choices": { // choices <folder with jars> <result file>  -- this and the next ones are for the installer; see PluginSetup
                PatchOps.require(args.length >= 4, "component choices <folder> <result file>");
                System.exit(setup(cm).choices(Paths.get(args[2]), Paths.get(args[3])));
                break;
            }
            case "install": {
                PatchOps.require(args.length >= 4, "component install <id or jar> [answers file] <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).install(args[2],
                    args.length > 4 ? Paths.get(args[3]) : null, Paths.get(args[args.length - 1]))));
                break;
            }
            case "questions": {
                PatchOps.require(args.length >= 4, "component questions <id or jar> <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).questions(args[2], Paths.get(args[3]))));
                break;
            }
            case "check": {
                PatchOps.require(args.length >= 5, "component check <id or jar> <answers file> <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).check(args[2], Paths.get(args[3]), Paths.get(args[4]))));
                break;
            }
            case "uninstall": {
                PatchOps.require(args.length >= 4, "component uninstall <id> <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).uninstall(args[2], Paths.get(args[3]))));
                break;
            }
            case "refresh": {
                PatchOps.require(args.length >= 3, "component refresh <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).refresh(ComponentManager.launcherExe(), Paths.get(args[2]))));
                break;
            }
            case "uninstallAll": {
                PatchOps.require(args.length >= 3, "component uninstallAll <result file>");
                changeComponents(cm, args, () -> System.exit(setup(cm).uninstallAll(Paths.get(args[2]))));
                break;
            }
            default:
                System.err.println("component: unknown subcommand '" + sub + "' (list|add|remove)");
                System.exit(1);
        }
    }

    private static better.jagexlauncher.launcher.core.PluginSetup setup(ComponentManager cm) {
        return new better.jagexlauncher.launcher.core.PluginSetup(cm, ComponentManager.defaultHome(),
            better.jagexlauncher.launcher.core.channel.PatchChannel.http());
    }

    /** Runs {@code change} when no other process is changing the launcher, with the newest engine there is. */
    private static void changeComponents(ComponentManager cm, String[] args, Runnable change) throws Exception {
        java.nio.file.Path newer = cm.newerEngine();
        if (newer != null) {
            int result = better.jagexlauncher.launcher.core.OtherEngine.run(newer, java.util.Arrays.asList(args));
            cm.cleanUp(); // It could not delete itself.
            System.exit(result);
        }
        try (better.jagexlauncher.launcher.core.ComponentLock lock =
                better.jagexlauncher.launcher.core.ComponentLock.take(ComponentManager.defaultHome(), 90)) {
            lock.waitForCheck(ComponentManager.defaultHome());
            change.run();
        } catch (java.io.IOException | IllegalStateException e) {
            PatchOps.fail("component", e);
        }
    }

    /**
     * Takes the global flags out of the arguments, wherever they are, and sets the system property of each:
     * {@code --offline} (no channel network), {@code --dry-run} (launch only reports) and
     * {@code --ruleset=<resource>} (use only that ruleset).
     */
    private static String[] stripGlobalFlags(String[] args) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String a : args) {
            if ("--offline".equals(a)) {
                System.setProperty("betterjagexlauncher.offline", "true");
            } else if ("--dry-run".equals(a)) {
                System.setProperty("betterjagexlauncher.dryRun", "true");
            } else if (a.startsWith("--ruleset=")) {
                System.setProperty("betterjagexlauncher.ruleset", a.substring("--ruleset=".length()));
            } else {
                out.add(a);
            }
        }
        return out.toArray(new String[0]);
    }

    // ---------------------------------------------------------------- one-shot patch

    /** Returns a patched copy of the launcher bytes. Does not touch disk. */
    public byte[] patch(byte[] data) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(data);
        byte[] zipBytes = Datastore.decryptZip(blob);
        if (zipBytes.length < 2 || zipBytes[0] != 'P' || zipBytes[1] != 'K') {
            throw new IllegalStateException("datastore did not decrypt to a ZIP (unexpected crypto scheme)");
        }

        Map<String, byte[]> entries = Datastore.readZip(zipBytes);
        String jsName = Datastore.findBundle(entries);
        if (jsName == null) {
            throw new IllegalStateException("SPA bundle assets/index-*.js not found");
        }

        String js = new String(entries.get(jsName), StandardCharsets.UTF_8);
        entries.put(jsName, inject(js).getBytes(StandardCharsets.UTF_8));
        // The engine has no workflows of its own; without a provider the client is only listed.
        for (WorkflowProvider provider : ServiceLoader.load(WorkflowProvider.class)) {
            for (Map.Entry<String, String> wf : provider.workflowYamls(clientId, label, installDir).entrySet()) {
                entries.put(wf.getKey(), wf.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }

        byte[] newZip = Datastore.writeZip(entries);
        byte[] newBlob = Datastore.encryptBlob(blob, newZip);
        return Bytes.concat(blob.prefix, newBlob);
    }

    public void patchInPlace(Path exe) throws Exception { PatchOps.patchInPlace(this, exe); }
    public void installPatch(Path exe) throws Exception { PatchOps.installPatch(this, exe); }

    // ---------------------------------------------------------------- SPA bundle edits

    /** Applies the SPA bundle edits; see {@link better.jagexlauncher.launcher.core.spa.SpaPatcher}. */
    String inject(String js) { return spa.inject(js); }

}
