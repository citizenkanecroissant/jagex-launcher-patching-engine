package better.jagexlauncher.launcher;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.Datastore;
import better.jagexlauncher.launcher.core.Json;
import better.jagexlauncher.launcher.core.Reapply;
import better.jagexlauncher.launcher.core.channel.ManifestSigner;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.SigningKey;

/**
 * Updates copies of a launcher in target/download-matrix while a server on this PC has signed new versions of the engine, of
 * plugins and of rulesets. It checks that the new ones are used, and that the current ones are when something is wrong with
 * them. The situations are independent and run at the same time. The launcher that is copied is only read.
 */
public final class DownloadMatrix {

    private static final List<String> FAILED = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> CHECKS = Collections.synchronizedList(new ArrayList<>());

    private static final int FACTOR = Reapply.TIME_FACTOR;

    private static byte[] stock;
    private static String page;
    private static Path root;
    private static Path engine;
    private static Path installer;
    private static Path sources;
    private static String java;
    private static String privateKey;
    private static String publicKey;
    private static String otherKey;

    private DownloadMatrix() {}

    private interface Situation {
        void run(String name) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: DownloadMatrix <stock JagexLauncher.exe> <engine.jar> <java that runs the engine>"
                + " <src/main/java> [only this situation, or a test build of the installer]");
            System.exit(2);
        }
        Path source = ContainerMatrix.stockLauncher(args[0]);
        stock = Files.readAllBytes(source);
        Map<String, byte[]> files = Datastore.readZip(Datastore.decryptZip(Datastore.splitBlob(stock)));
        page = Bytes.sha256Hex(files.get(Datastore.findBundle(files)));
        root = Path.of(System.getProperty("user.dir"));
        engine = Path.of(args[1]).toAbsolutePath();
        java = args[2];
        sources = Path.of(args[3]);
        // Outside the repository: that is where keys are made.
        Path keys = Files.createTempDirectory("download-matrix");
        try {
            SigningKey.create(keys.resolve("a"));
            SigningKey.create(keys.resolve("b"));
            privateKey = Files.readString(keys.resolve("a/signing-key.private")).trim();
            publicKey = Files.readString(keys.resolve("a/signing-key.public")).trim();
            otherKey = Files.readString(keys.resolve("b/signing-key.private")).trim();
        } finally {
            for (String file : List.of("a/signing-key.private", "a/signing-key.public", "b/signing-key.private",
                    "b/signing-key.public", "a", "b", "")) {
                Files.deleteIfExists(keys.resolve(file));
            }
        }

        // One by one on a small PC: they check time limits, which an overloaded PC does not meet.
        Map<String, Situation> situations = new LinkedHashMap<>();
        situations.put("new engine that hangs", DownloadMatrix::engineThatHangs);
        situations.put("stalled download", DownloadMatrix::stalledDownload);
        situations.put("file in use", DownloadMatrix::fileInUse);
        situations.put("without the small window", DownloadMatrix::withoutTheWindow);
        situations.put("launcher replaces itself", DownloadMatrix::launcherDoesIt);
        situations.put("swap that fails halfway", DownloadMatrix::swapThatFails);
        situations.put("everything new", DownloadMatrix::everythingNew);
        situations.put("rulesets", DownloadMatrix::rulesets);
        situations.put("refused", DownloadMatrix::refused);
        situations.put("rulesets of the engine", DownloadMatrix::engineRulesets);
        situations.put("new engine that breaks things", DownloadMatrix::engineThatBreaksThings);
        situations.put("new engine that is worse", DownloadMatrix::engineThatIsWorse);
        situations.put("at the same time", DownloadMatrix::atTheSameTime);
        situations.put("fix after the update", DownloadMatrix::fixAfterTheUpdate);
        situations.put("release while the launcher is open", DownloadMatrix::releaseWhileOpen);
        situations.put("check gives way", DownloadMatrix::checkGivesWay);
        situations.put("commands of the installer", DownloadMatrix::installerCommands);
        situations.put("plugin with questions", DownloadMatrix::questions);
        situations.put("missing jars and stops", DownloadMatrix::missingJarsAndStops);
        if (args.length > 4 && !args[4].endsWith(".exe")) {
            situations.keySet().retainAll(List.of(args[4]));
        } else if (args.length > 4) {
            installer = Path.of(args[4]).toAbsolutePath();
            situations.clear();
            situations.put("installer", DownloadMatrix::installer);
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        Map<String, Future<?>> running = new LinkedHashMap<>();
        for (Map.Entry<String, Situation> s : situations.entrySet()) {
            running.put(s.getKey(), pool.submit(() -> {
                long start = System.nanoTime();
                s.getValue().run(s.getKey());
                System.out.println(s.getKey() + ": " + (System.nanoTime() - start) / 1_000_000_000 + " s");
                return null;
            }));
            if (LauncherMatrices.SMALL_PC) {
                try {
                    running.get(s.getKey()).get();
                } catch (ExecutionException e) {
                    // Reported below.
                }
            }
        }
        for (Map.Entry<String, Future<?>> r : running.entrySet()) {
            try {
                r.getValue().get();
            } catch (Exception e) {
                e.printStackTrace(System.out);
                check(r.getKey(), "runs to the end", false);
            }
        }
        pool.shutdown();
        check("all", "the launcher that was copied is untouched", Arrays.equals(stock, Files.readAllBytes(source)));
        CHECKS.stream().sorted().forEach(System.out::println);
        for (String situation : new TreeSet<>(FAILED)) {
            printLogs(situation);
        }
        System.out.println("downloadMatrix: " + (CHECKS.size() - FAILED.size()) + "/" + CHECKS.size() + " checks passed");
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    // ---------------------------------------------------------------- situations

    private static void everythingNew(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            Path one = plugin(copy, maker, "one", "1.0.0", true, "");
            Path two = plugin(copy, maker, "two", "1.0.0", true, "");
            check(name, "added", copy.component("add", "one", one) == 0 && copy.component("add", "two", two) == 0);
            byte[] first = Files.readAllBytes(copy.exe);

            own.engine("9.0.0", newEngine(copy, "9.0.0", Map.of("ENGINE_VERSION = 2;", "ENGINE_VERSION = 3;")));
            maker.plugin("one", "2.0.0", 3, plugin(copy, maker, "one", "2.0.0", true, ""));
            maker.ruleset(2, "\"any\":true", null, LauncherCopy.ruleset(2, "rules-v2", true));
            check(name, "downloading succeeds", copy.run(copy.fetchStep()) == 0);
            check(name, "downloading changes nothing", Arrays.equals(first, Files.readAllBytes(copy.exe))
                && SelfUpdate.versionOf(copy.stored("one")).equals("1.0.0") && copy.engines().size() == 1);
            String screen = Files.readString(copy.components.resolve("update-screen.json"));
            check(name, "the update screen has the old and new versions", screen.matches("(?s).*\"version\": \"1.0.0\",\\s+\"next\": \"\".*")
                && screen.contains("\"next\": \"9.0.0\"") && screen.contains("self-update.json") && screen.contains("Downloading"));
            icons(name, "when everything is downloaded", copy.screen(), "launcher=downloading one=ok two=ok engine=ok");
            List<String> step = copy.applyStep();
            Files.write(copy.exe, stock);
            check(name, "the update succeeds", copy.run(step) == 0);
            check(name, "then the screen has nothing to say", !Files.exists(copy.components.resolve("update-screen.json")));
            check(name, "one log of both steps", copy.log().contains("updates: done") && copy.log().contains("reapply: done"));
            check(name, "a plugin that needs the new engine is new too", SelfUpdate.versionOf(copy.stored("one")).equals("2.0.0"));
            // Both plugins have the same manifest here, so its ruleset is for both.
            check(name, "the new ruleset is used", copy.has("rules-v2") && !copy.has("one-1.0.0") && !copy.has("two-1.0.0"));
            check(name, "the next update runs the new engine", copy.applyStep().toString().contains("launcher-patcher-9.0.0.jar")
                && copy.fetchStep().toString().contains("launcher-patcher-9.0.0.jar"));

            copy.run(copy.fetchStep());
            step = copy.applyStep();
            Files.write(copy.exe, stock);
            check(name, "the update after that succeeds", copy.run(step) == 0 && copy.has("rules-v2"));
            check(name, "then the old engine is gone", copy.engines().equals(List.of("launcher-patcher-9.0.0.jar")));
            check(name, "nothing is left to install", listing(copy.components.resolve("pending")).isEmpty());

            // An installer with the old engine and the old plugin.
            check(name, "an older installer succeeds", copy.component("add", "one", one) == 0);
            check(name, "and replaces nothing by something older", SelfUpdate.versionOf(copy.stored("one")).equals("2.0.0")
                && copy.engines().equals(List.of("launcher-patcher-9.0.0.jar"))
                && copy.applyStep().toString().contains("launcher-patcher-9.0.0.jar"));

            check(name, "removed", copy.component("remove", "one", one) == 0 && copy.component("remove", "two", two) == 0);
            check(name, "removed: the stock launcher, byte for byte", Arrays.equals(stock, Files.readAllBytes(copy.exe)));
            check(name, "removed: nothing else is left", copy.engines().isEmpty()
                && !Files.exists(copy.components.resolve("pending")) && !Files.exists(copy.components.resolve("channel"))
                && !Files.exists(copy.components.resolve("rules")));
        }
    }

    private static void rulesets(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            // As after a launcher update: the plugin's own rules do not fit any more.
            Files.write(copy.stored("one"), Files.readAllBytes(plugin(copy, maker, "one", "1.0.0", false, "")));
            update(copy);
            check(name, "no ruleset fits: only our steps are in", !copy.applyStep().isEmpty() && !copy.has("one-1.0.0"));
            icons(name, "for an engine without an address", copy.afterFetch, "launcher=downloading one=ok engine=");
            icons(name, "for a plugin that does not fit", copy.afterPrepare, "launcher=ok one=failed engine=ok");

            maker.ruleset(2, "\"any\":true", null, LauncherCopy.ruleset(2, "v2", true));
            maker.ruleset(3, "\"any\":true", null, LauncherCopy.ruleset(3, "v3", false));
            check(name, "one that fits is used, although there is a newer one", update(copy) == 0 && copy.has("v2"));

            maker.ruleset(4, "\"bundleSha256\":\"" + page + "\"", null, LauncherCopy.ruleset(4, "v4-exact", true));
            maker.ruleset(5, "\"any\":true", null, LauncherCopy.ruleset(5, "v5-any", true));
            maker.ruleset(6, "\"bundleSha256\":\"" + "0".repeat(64) + "\"", null, LauncherCopy.ruleset(6, "v6-other", true));
            check(name, "the newest one comes first, also after one for exactly this launcher", update(copy) == 0
                && copy.has("v5-any") && !copy.has("v4-exact") && !copy.has("v6-other"));

            maker.ruleset(7, "\"any\":true", "2.0.0", LauncherCopy.ruleset(7, "v7", true));
            maker.rulesets.remove(6);
            check(name, "one that needs a newer plugin is skipped", update(copy) == 0 && copy.has("v5-any") && !copy.has("v7"));

            // The plugin that is added again by its installer keeps the ruleset that fits.
            check(name, "adding it again keeps that ruleset",
                copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", false, "")) == 0 && copy.has("v5-any"));

            maker.rulesets.clear();
            check(name, "the last one that worked is kept", update(copy) == 0 && copy.has("v5-any"));

            maker.plugin("one", "1.1.0", 1, plugin(copy, maker, "one", "1.1.0", false, ""));
            Files.delete(copy.components.resolve("rules/one.json"));
            maker.ruleset(8, "\"any\":true", null, LauncherCopy.ruleset(8, "v8", false));
            check(name, "a new version that does not fit is not installed", update(copy) == 1
                && SelfUpdate.versionOf(copy.stored("one")).equals("1.0.0"));
            maker.ruleset(9, "\"any\":true", null, LauncherCopy.ruleset(9, "v9", true));
            check(name, "until a ruleset makes it fit", update(copy) == 0 && copy.has("v9")
                && SelfUpdate.versionOf(copy.stored("one")).equals("1.1.0"));
        }
    }

    private static void refused(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            Path one = plugin(copy, maker, "one", "1.5.0", true, "");
            copy.component("add", "one", one);
            Path newer = plugin(copy, maker, "one", "2.0.0", true, "");

            maker.plugin("one", "2.0.0", 1, newer);
            maker.key = otherKey;
            own.engine("9.0.0", engine);
            own.key = otherKey;
            stays(name, "signed with another key", copy, "1.5.0", "one=failed engine=failed");
            maker.key = null;
            own.key = null;
            stays(name, "not signed", copy, "1.5.0", "one=failed engine=failed");
            maker.key = privateKey;
            own.key = privateKey;
            maker.address = own.url("/manifest.json");
            own.address = maker.url("/manifest.json");
            stays(name, "the manifest of another address", copy, "1.5.0", "one=failed engine=failed");
            maker.address = maker.url("/manifest.json");
            own.address = own.url("/manifest.json");
            stays(name, "the engine is not the version that the manifest says", copy, "2.0.0", "one=ok engine=failed");

            copy = copy(name + ", plugin only", null);
            copy.component("add", "one", one);
            maker.files.put("/one.jar", "changed".getBytes(StandardCharsets.UTF_8));
            stays(name, "wrong checksum", copy, "1.5.0", "one=failed engine=");
            maker.plugin("one", "1.4.0", 1, plugin(copy, maker, "one", "1.4.0", true, ""));
            stays(name, "older", copy, "1.5.0", "one=ok engine=");
            maker.plugin("one", "2.0.0", 1, plugin(copy, maker, "two", "2.0.0", true, ""));
            stays(name, "another plugin", copy, "1.5.0", "one=failed engine=");
            maker.plugin("one", "2.0.0", SelfUpdate.ENGINE_VERSION + 1, newer);
            stays(name, "needs a newer engine", copy, "1.5.0", "one=ok engine=");

            // Changed on this PC after it was downloaded.
            maker.plugin("one", "2.0.0", 1, newer);
            copy.run(copy.fetchStep());
            Files.write(copy.components.resolve("pending/one.jar"), Files.readAllBytes(one));
            List<String> step = copy.applyStep();
            Files.write(copy.exe, stock);
            check(name, "changed after the download", copy.run(step) == 0 && copy.has("one-1.5.0"));

            update(copy);
            check(name, "a correct one is accepted", copy.has("one-2.0.0"));
        }
        LauncherCopy copy = copy(name + ", no connection", null);
        Server gone = new Server();
        copy.component("add", "one", plugin(copy, gone, "one", "1.5.0", true, ""));
        gone.close();
        long start = System.nanoTime();
        stays(name, "no connection", copy, "1.5.0", "one=failed engine=");
        check(name, "no connection: does not wait long", System.nanoTime() - start < 15_000_000_000L * FACTOR);
    }

    /**
     * Whether everything still works after an update, with {@code version} of the plugin.
     *
     * @param states what the icons say when the downloading is over
     */
    private static void stays(String name, String situation, LauncherCopy copy, String version, String states) throws Exception {
        check(name, situation, update(copy) == 0 && copy.has("one-" + version) && copy.engines().size() == 1
            && !copy.engines().get(0).contains("9.0.0") && SelfUpdate.versionOf(copy.stored("one")).equals(version));
        icons(name, "after downloading, " + situation, copy.afterFetch, "launcher=downloading " + states);
        icons(name, "when it is ready, " + situation, copy.afterPrepare, "launcher=ok one=ok engine=ok");
    }

    /** What the installer asks the engine; see PluginSetup. */
    private static void installerCommands(String name) throws Exception {
        try (Server own = new Server(); Server one = new Server(); Server two = new Server(); Server gone = new Server()) {
            LauncherCopy copy = copy(name, own);
            offer(own, "one", one, "");
            offer(own, "two", two, "");
            offer(own, "gone", gone, "");
            offer(own, "stranger", two, publicKey.replace(publicKey.charAt(20), publicKey.charAt(20) == 'A' ? 'B' : 'A'));
            one.plugin("one", "1.0.0", 1, plugin(copy, one, "one", "1.0.0", true, ""));
            two.plugin("two", "1.0.0", 1, plugin(copy, two, "two", "1.0.0", false, ""));
            two.plugin("stranger", "1.0.0", 1, plugin(copy, two, "stranger", "1.0.0", true, ""));
            gone.close();
            Path folder = Files.createDirectories(copy.dir.resolve("next to it"));
            Path file = folder.resolve("my plugin.jar");
            Files.copy(plugin(copy, one, "local", "3.0.0", true, "  static { System.out.println(\"code of local\"); }\n"), file);
            Files.writeString(folder.resolve("other.jar"), "not a jar");

            List<String> choices = setup(copy, 0, "choices", folder.toString());
            check(name, "the list: " + choices, choices.equals(List.of("", "online\t0\tone\t1.0.0\tPlugin one\tAbout one\t",
                "online\t0\ttwo\t1.0.0\tPlugin two\tAbout two\t", "missing\t0\tgone\t\tPlugin gone\tAbout gone\t",
                "missing\t0\tstranger\t\tPlugin stranger\tAbout stranger\t", "file\t0\t" + file + "\t3.0.0\tmy plugin.jar\t\t")));
            check(name, "a file is not run before it is chosen", !output(copy).contains("code of local"));

            check(name, "installs one", setup(copy, 0, "install", "one").equals(List.of("")) && copy.has("one-1.0.0"));
            // The installer gets the list only once, and first removes what was unticked.
            check(name, "removes the only one", setup(copy, 0, "uninstall", "one").equals(List.of("")) && !copy.has("one-1.0.0"));
            List<String> after = setup(copy, 0, "install", "one");
            check(name, "installs one after that: " + after, after.equals(List.of("")) && copy.has("one-1.0.0"));
            String problem = setup(copy, 1, "install", "two").get(0);
            check(name, "one that does not fit: " + problem, problem.contains("does not fit") && copy.has("one-1.0.0"));
            for (String id : List.of("gone", "stranger")) {
                check(name, id + " is refused", setup(copy, 1, "install", id).equals(List.of("It could not be downloaded."))
                    && copy.has("one-1.0.0"));
            }
            check(name, "installs a file", setup(copy, 0, "install", file.toString()).equals(List.of("")) && copy.has("local-3.0.0"));
            says(file, Map.of("Plugin-Id", "local", "Plugin-Name", "Local one", "Plugin-Description", "About local"));
            check(name, "another file of it replaces it", setup(copy, 0, "choices", folder.toString()).contains(
                "file\t0\t" + file + "\t3.0.0\tLocal one\tReplaces version 3.0.0, which is installed.\t"));
            check(name, "installs that", setup(copy, 0, "install", file.toString()).equals(List.of("")) && copy.has("local-3.0.0"));
            choices = setup(copy, 0, "choices", folder.toString());
            check(name, "the file that is installed is there once: " + choices,
                choices.stream().filter(c -> c.contains("local")).count() == 1 && choices.contains("missing\t1\tlocal\t3.0.0\tlocal\t\t"));
            Path liar = Files.copy(file, folder.resolve("liar.jar"));
            says(liar, Map.of("Plugin-Id", "one"));
            check(name, "refuses a file that says it is another plugin", setup(copy, 1, "install", liar.toString()).get(0)
                .equals("This file says that it is one, but it is local."));
            check(name, "refuses another file", setup(copy, 1, "install", folder.resolve("other.jar").toString()).get(0)
                .equals("This is not a file with one plugin."));
            check(name, "nothing is left of the download", !Files.exists(copy.components.resolve("incoming")));

            one.plugin("one", "1.1.0", 1, plugin(copy, one, "one", "1.1.0", true, ""));
            choices = setup(copy, 0, "choices", copy.dir.resolve("no such folder").toString());
            check(name, "the list says what is there: " + choices, choices.contains("online\t1\tone\t1.1.0\tPlugin one\tAbout one\t1.0.0")
                && choices.contains("missing\t1\tlocal\t3.0.0\tlocal\t\t"));
            check(name, "installs the newer version", setup(copy, 0, "install", "one").equals(List.of("")) && copy.has("one-1.1.0")
                && !copy.has("one-1.0.0") && copy.has("local-3.0.0"));
            one.plugin("one", "9.0.0", 99, plugin(copy, one, "one", "9.0.0", true, ""));
            check(name, "refuses one for a newer engine", setup(copy, 1, "install", "one").get(0).contains("newer version of this")
                && copy.has("one-1.1.0"));

            for (String engine : copy.engines()) {
                Files.delete(copy.components.resolve(engine));
            }
            Files.write(copy.exe, stock);
            check(name, "refresh puts everything in the launcher again, with this engine", setup(copy, 0, "refresh").equals(List.of(""))
                && copy.has("one-1.1.0") && copy.has("local-3.0.0") && copy.engines().size() == 1);

            copy.component("add", "other", plugin(copy, one, "other", "1.0.0", true, ""));
            check(name, "removes one", setup(copy, 0, "uninstall", "local").equals(List.of("")) && !copy.has("local-3.0.0"));
            check(name, "removes the rest", setup(copy, 0, "uninstallAll").equals(List.of("")) && !copy.has("one-1.1.0"));
            check(name, "but not what it did not install", copy.has("other-1.0.0"));
            own.offered.clear();
            own.close();
            check(name, "without internet it says so", setup(copy, 0, "choices", "x").get(0).startsWith("The list of plugins could"));
        }
    }

    /** One plugin, installed twice with other answers. */
    private static void questions(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            offer(own, "multi", maker, "");
            maker.plugin("multi", "1.0.0", 1, asking(copy, maker, "1.0.0", ""));
            setup(copy, 0, "choices", "x");
            List<String> asked = setup(copy, 0, "questions", "multi");
            check(name, "says what it asks: " + asked, asked.equals(List.of("", "name\tTEXT\t1\tfirst\t\tWhich name?",
                "file\tFILE\t1\t\ttxt\tWhich file?")));
            Path file = Files.writeString(copy.dir.resolve("chosen.txt"), "chosen");
            Path a = Files.writeString(copy.dir.resolve("a.txt"), "name\ta\nfile\t" + file + "\n");
            Path b = Files.writeString(copy.dir.resolve("b.txt"), "name\tb\nfile\t" + file + "\n");
            Path bad = Files.writeString(copy.dir.resolve("bad.txt"), "name\tbad\nfile\t" + file + "\n");
            check(name, "the plugin refuses an answer", setup(copy, 1, "install", "multi", bad.toString()).equals(List.of("Not this name."))
                && !Files.exists(copy.dir.resolve("plugins/multi-bad")));
            check(name, "without answers", setup(copy, 1, "install", "multi").get(0).startsWith("Not filled in"));
            maker.plugin("multi", "1.0.0", 1, asking(copy, maker, "1.0.0", "", false));
            check(name, "one that does not say so", setup(copy, 0, "install", "multi", a.toString()).equals(List.of(""))
                && setup(copy, 1, "install", "multi", b.toString()).get(0).contains("only once") && copy.has("multi-1.0.0")
                && !Files.exists(copy.dir.resolve("plugins/multi-b")));
            check(name, "the same answers replace it", setup(copy, 0, "install", "multi", a.toString()).equals(List.of("")));
            own.offered.clear();
            offer(own, "multi", maker, "");
            check(name, "then the list has it once", setup(copy, 0, "choices", "x").equals(List.of("",
                "online\t1\tmulti-a\t1.0.0\tMulti a\t\t")));
            own.offered.clear();
            offer(own, "multi", maker, "", "Adds one more");
            setup(copy, 0, "choices", "x");
            maker.plugin("multi", "1.0.0", 1, asking(copy, maker, "1.0.0", ""));
            check(name, "installed twice", setup(copy, 0, "install", "multi", a.toString()).equals(List.of(""))
                && setup(copy, 0, "install", "multi", b.toString()).equals(List.of("")) && copy.has("multi-1.0.0"));
            Files.delete(file);
            check(name, "both have their files", made(copy, "a").equals("1.0.0 chosen") && made(copy, "b").equals("1.0.0 chosen"));
            List<String> choices = setup(copy, 0, "choices", "x");
            check(name, "the list has both, and the plugin for another one: " + choices, choices.equals(List.of("",
                "online\t1\tmulti-a\t1.0.0\tMulti a\t\t", "online\t1\tmulti-b\t1.0.0\tMulti b\t\t",
                "online\t0\tmulti\t1.0.0\tPlugin multi\tAdds one more\t")));

            maker.plugin("multi", "2.0.0", 1, asking(copy, maker, "2.0.0", ""));
            check(name, "an update of the launcher", update(copy) == 0 && copy.has("multi-2.0.0") && !copy.has("multi-1.0.0"));
            icons(name, "for both", copy.afterFetch, "launcher=downloading multi-a=ok multi-b=ok engine=ok");
            check(name, "both are new, with the same answers", made(copy, "a").equals("2.0.0 chosen") && made(copy, "b").equals("2.0.0 chosen")
                && SelfUpdate.versionOf(copy.stored("multi-a")).equals("2.0.0") && SelfUpdate.versionOf(copy.stored("multi-b")).equals("2.0.0"));
            check(name, "nothing is left to install", listing(copy.components.resolve("pending")).isEmpty());

            maker.plugin("multi", "3.0.0", 1, asking(copy, maker, "3.0.0", "color"));
            check(name, "one with a new question waits", update(copy) == 0 && copy.has("multi-2.0.0") && !copy.has("multi-3.0.0")
                && copy.log().contains("has a new question"));
            asked = setup(copy, 0, "questions", "multi-a");
            check(name, "the installer asks only what is new: " + asked, asked.size() == 4 && asked.get(1).contains("\ta\t")
                && asked.get(3).startsWith("color\tCHOICE\t1\t\tred|blue\t"));
            check(name, "without an answer it stays", setup(copy, 1, "install", "multi-a").get(0).startsWith("Not filled in")
                && made(copy, "a").equals("2.0.0 chosen"));
            Files.writeString(a, "name\ta\nfile\t" + copy.dir.resolve("plugins/multi-a/file.txt") + "\ncolor\tblue\n");
            check(name, "with it, it is new", setup(copy, 0, "install", "multi-a", a.toString()).equals(List.of(""))
                && made(copy, "a").equals("3.0.0 chosen") && made(copy, "b").equals("2.0.0 chosen"));

            check(name, "removes one", setup(copy, 0, "uninstall", "multi-a").equals(List.of(""))
                && !Files.exists(copy.dir.resolve("plugins/multi-a")) && made(copy, "b").equals("2.0.0 chosen"));
            check(name, "removes the rest", setup(copy, 0, "uninstallAll").equals(List.of(""))
                && !Files.exists(copy.dir.resolve("plugins/multi-b")) && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
        }
    }

    private static String made(LauncherCopy copy, String name) throws IOException {
        return Files.readString(copy.dir.resolve("plugins/multi-" + name + "/made.txt"));
    }

    /** @param more the key of another question, or "" */
    private static Path asking(LauncherCopy copy, Server server, String version, String more) throws Exception {
        return asking(copy, server, version, more, true);
    }

    private static Path asking(LauncherCopy copy, Server server, String version, String more, boolean again) throws Exception {
        String core = "better.jagexlauncher.launcher.core.";
        Path jar = plugin(copy, server, "multi", version, true, "  public java.util.List<" + core + "Question> questions() {\n"
            + "    return java.util.List.of(" + core + "Question.text(\"name\", \"Which name?\", \"first\"), "
            + core + "Question.file(\"file\", \"Which file?\", \"txt\")"
            + (more.isEmpty() ? "" : ", " + core + "Question.choice(\"" + more + "\", \"Which " + more + "?\", \"red\", \"blue\")") + ");\n  }\n"
            + "  public String check(" + core + "Answers a) { return a.get(\"name\").equals(\"bad\") ? \"Not this name.\" : null; }\n"
            + "  public " + core + "ComponentProvider configure(" + core + "Answers a) {\n"
            + "    return new TestPlugin_multi() {\n"
            + "      public String id() { return \"multi-\" + a.get(\"name\"); }\n"
            + "      public String label() { return \"Multi \" + a.get(\"name\"); }\n"
            + "      public void prepare() throws Exception { java.nio.file.Files.writeString(a.folder().resolve(\"made.txt\"), \""
            + version + " \" + java.nio.file.Files.readString(java.nio.file.Path.of(a.get(\"file\")))); }\n"
            + "    };\n  }\n");
        says(jar, Map.of("Plugin-Id", "multi", "Plugin-Add-Again", again ? "Adds one more" : ""));
        return jar;
    }

    /** Puts {@code properties} in the manifest of {@code jar}. */
    private static void says(Path jar, Map<String, String> properties) throws IOException {
        Path changed = jar.resolveSibling(jar.getFileName() + ".new");
        try (JarFile from = new JarFile(jar.toFile())) {
            Manifest manifest = new Manifest(from.getManifest());
            properties.forEach(manifest.getMainAttributes()::putValue);
            try (JarOutputStream to = new JarOutputStream(Files.newOutputStream(changed), manifest)) {
                for (JarEntry entry : Collections.list(from.entries())) {
                    if (!entry.getName().equals(JarFile.MANIFEST_NAME)) {
                        to.putNextEntry(new JarEntry(entry.getName()));
                        from.getInputStream(entry).transferTo(to);
                    }
                }
            }
        }
        Files.move(changed, jar, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void offer(Server own, String id, Server server, String key) {
        offer(own, id, server, key, "");
    }

    private static void offer(Server own, String id, Server server, String key, String again) {
        own.offered.add("{\"id\":\"" + id + "\",\"name\":\"Plugin " + id + "\",\"description\":\"About " + id + "\",\"addAgain\":\"" + again + "\",\"url\":\""
            + server.url("/manifest.json") + "\",\"key\":\"" + key + "\"}");
    }

    private static List<String> setup(LauncherCopy copy, int code, String... command) throws Exception {
        Path result = copy.dir.resolve("answer.txt");
        Files.deleteIfExists(result);
        List<String> all = new ArrayList<>(List.of(java, "-Dbetterjagexlauncher.installDir=" + copy.components.getParent(),
            "-Dbetterjagexlauncher.exe=" + copy.exe, "-Dbetterjagexlauncher.clientDir=" + copy.dir.resolve("app"), "-cp",
            engine.toString(), "better.jagexlauncher.launcher.LauncherPatcher", "component"));
        all.addAll(List.of(command));
        all.add(result.toString());
        int got = copy.run(all);
        if (!Files.exists(result)) {
            return List.of("no answer, code " + got);
        }
        List<String> lines = new ArrayList<>(Files.readAllLines(result));
        lines.set(0, lines.get(0).replace("\uFEFF", ""));
        return got == code ? lines : List.of("code " + got + ": " + lines);
    }

    private static String output(LauncherCopy copy) throws IOException {
        return Files.readString(copy.dir.resolve("output.txt"));
    }

    /** The installer itself, without its windows. It must be a test build: its id is in Windows' list of programs meanwhile. */
    private static void installer(String name) throws Exception {
        try (Server own = new Server(); Server one = new Server(); Server two = new Server()) {
            // As for a user with these letters in the name: Java cannot read them on its command line, and does not run from there.
            LauncherCopy copy = copy(Files.createTempDirectory("\u0141ukasz \u0436 "), own);
            offer(own, "one", one, "");
            offer(own, "two", two, "");
            one.plugin("one", "1.0.0", 1, plugin(copy, one, "one", "1.0.0", true, ""));
            two.plugin("two", "1.0.0", 1, plugin(copy, two, "two", "1.0.0", true, ""));
            copy.environment.put("TMP", copy.environment.get("TEMP"));
            check(name, "refuses a folder where Java does not run", setupExe(copy, copy.dir.resolve("app"), "/PLUGINS=one") != 0
                && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
            Path app = root.resolve(name + " app folder");
            check(name, "installs two, and the launcher keeps its name", setupExe(copy, app, "/PLUGINS=one,two") == 0 && copy.has("one-1.0.0") && copy.has("two-1.0.0")
                && copy.exe.toRealPath().endsWith("JagexLauncher.exe"));
            List<String> step = copy.applyStep();
            check(name, "the launcher's update uses its Java", !step.isEmpty()
                && Files.isSameFile(Path.of(step.get(0)), app.resolve("engine\\jre\\bin\\javaw.exe")));
            check(name, "a plugin that is not there is not a success", setupExe(copy, app, "/PLUGINS=one,two,nothing") == 1
                && copy.has("one-1.0.0") && copy.has("two-1.0.0"));
            Files.write(copy.exe, stock);
            check(name, "they come back after an update of the launcher", copy.run(step) == 0 && copy.has("one-1.0.0")
                && copy.has("two-1.0.0"));
            one.plugin("one", "1.1.0", 1, plugin(copy, one, "one", "1.1.0", true, ""));
            check(name, "run again: newest versions", setupExe(copy, app) == 0 && copy.has("one-1.1.0") && copy.has("two-1.0.0"));
            check(name, "removes one", setupExe(copy, app, "/PLUGINS=two") == 0 && !copy.has("one-1.1.0") && copy.has("two-1.0.0"));
            check(name, "replaces the only one by another", setupExe(copy, app, "/PLUGINS=one") == 0 && copy.has("one-1.1.0")
                && !copy.has("two-1.0.0"));
            check(name, "and back", setupExe(copy, app, "/PLUGINS=two") == 0 && !copy.has("one-1.1.0") && copy.has("two-1.0.0"));
            offer(own, "multi", two, "");
            two.plugin("multi", "1.0.0", 1, asking(copy, two, "1.0.0", ""));
            Path file = Files.writeString(copy.dir.resolve("chosen.txt"), "chosen");
            Path answers = Files.writeString(copy.dir.resolve("answers.txt"), "name\ta\nfile\t" + file + "\n");
            check(name, "installs one with answers", setupExe(copy, app, "/PLUGINS=two,multi", "/ANSWERS=" + answers) == 0
                && copy.has("multi-1.0.0") && Files.exists(app.resolve("plugins/multi-a/made.txt")));
            two.plugin("two", "2.0.0", 1, plugin(copy, two, "two", "2.0.0", false, ""));
            check(name, "says that one failed, and does the other", setupExe(copy, app, "/PLUGINS=one,two") == 1
                && copy.has("one-1.1.0") && copy.has("two-1.0.0"));
            Path uninstaller = app.resolve("unins000.exe");
            check(name, "uninstalls", copy.run(List.of(uninstaller.toString(), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART")) == 0);
            for (int i = 0; i < 100 && Files.exists(app); i++) {
                Thread.sleep(100);
            }
            check(name, "nothing is left", !Files.exists(app) && !copy.has("one-1.1.0") && !copy.has("two-1.0.0"));
            LauncherCopy.deleteRecursively(copy.dir);
        }
    }

    private static int setupExe(LauncherCopy copy, Path app, String... more) throws Exception {
        List<String> all = new ArrayList<>(List.of(installer.toString(), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART",
            "/LOG=" + copy.dir.resolve("setup.log"), "/DIR=" + app, "/LAUNCHER=" + copy.exe));
        all.addAll(List.of(more));
        return copy.run(all);
    }

    /** One released ruleset of the engine repairs every client without rules of its own. */
    private static void engineRulesets(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            String client = "  public boolean engineRules() { return true; }\n"
                + "  public java.util.Map<String, String> workflowYamls(String id, String label, String dir) {\n"
                + "    return java.util.Map.of(id + \".yaml\", \"dir: \" + dir + \"\\n\"); }\n"
                + "  public String rulesetJson() {\n"
                + "    return better.jagexlauncher.launcher.core.RulesRepository.loadText(\"patch-rules.json\"); }\n";
            for (String id : List.of("firstclient", "secondclient")) {
                check(name, "added " + id, copy.component("add", id, copy.plugin(id, id, "1.0.0", client)) == 0);
            }
            copy.component("add", "own", plugin(copy, maker, "own", "1.0.0", true, ""));
            String rules = Files.readString(sources.resolve("../resources/patch-rules.json"), StandardCharsets.UTF_8);
            Map<String, Object> doc = Json.object(rules);
            doc.put("rulesetVersion", 99);
            String text = Json.write(doc);
            int end = text.lastIndexOf(']');
            own.ruleset(99, "\"any\":true", null, text.substring(0, end) + ","
                + LauncherCopy.rule("engine-v99", true).replace("engine-v99", "{{clientId}}-v99") + text.substring(end));
            check(name, "the update succeeds", update(copy) == 0);
            check(name, "both clients use it", copy.has("firstclient-v99") && copy.has("secondclient-v99"));
            check(name, "both clients are there", copy.launcherFiles().keySet().containsAll(
                Set.of("firstclient.yaml", "secondclient.yaml")) && copy.page().contains("\"firstclient\"")
                && copy.page().contains("\"secondclient\""));
            check(name, "the launcher can remember both as the last one", Pattern.compile("\\[[\\w$]+\\([\\w$]+\\.OSRS_EHC\\),"
                + "(?=[^\\]]*\\.FIRSTCLIENT\\))(?=[^\\]]*\\.SECONDCLIENT\\))").matcher(copy.page()).find());
            check(name, "a plugin with its own rules does not", copy.has("own-1.0.0"));
        }
    }

    /** It damages the launcher and our files, and then stops. */
    private static void engineThatBreaksThings(String name) throws Exception {
        brokenEngine(name, "java.nio.file.Files.write(java.nio.file.Paths.get(args[1]), new byte[5]);"
            + "java.nio.file.Path c = java.nio.file.Paths.get(System.getProperty(\"betterjagexlauncher.installDir\"), \"components\");"
            + "java.nio.file.Files.write(c.resolve(\"state.json\"), new byte[5]);"
            + "java.nio.file.Files.write(c.resolve(\"launcher-patcher-9.0.0.jar\"), new byte[5]);"
            + "java.nio.file.Files.delete(c.resolve(\"jars/one.jar\")); System.exit(3);", "stopped with code 3");
    }

    private static void engineThatHangs(String name) throws Exception {
        brokenEngine(name, "Thread.sleep(1000000);", "took too long");
    }

    private static void brokenEngine(String name, String main, String reason) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            Path classes = Files.createDirectories(copy.dir.resolve("classes/broken"));
            LauncherCopy.compile(Map.of("better.jagexlauncher.launcher.LauncherPatcher", "package better.jagexlauncher.launcher;"
                + "public class LauncherPatcher { public static void main(String[] args) throws Exception { " + main + " } }"),
                engine.toString(), classes);
            Path broken = copy.dir.resolve("broken.jar");
            LauncherCopy.jar(broken, "9.0.0", classes, Map.of());
            own.engine("9.0.0", broken);
            maker.plugin("one", "2.0.0", 1, plugin(copy, maker, "one", "2.0.0", true, ""));
            long start = System.nanoTime();
            check(name, "the current engine does the work", update(copy) == 0 && copy.has("one-2.0.0"));
            check(name, "within a minute", System.nanoTime() - start < 60_000_000_000L * FACTOR);
            check(name, "says why", copy.log().contains(reason));
            icons(name, "when the new engine is downloaded", copy.afterFetch, "launcher=downloading one=ok engine=ok");
            icons(name, "when it did not work", copy.afterPrepare, "launcher=ok one=ok engine=failed");
            check(name, "the current engine stays", copy.engines().size() == 1 && !copy.engines().get(0).contains("9.0.0")
                && !copy.applyStep().toString().contains("9.0.0"));
        }
    }

    private static void engineThatIsWorse(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            own.engine("9.0.0", newEngine(copy, "9.0.0", Map.of("Names names = new Names(bundle, rules, vars);",
                "if (true) { throw new IllegalStateException(\"broken\"); } Names names = null;")));
            check(name, "it adds nothing: the result of the current engine is kept", update(copy) == 0
                && copy.has("one-1.0.0") && !copy.applyStep().toString().contains("9.0.0"));

            // Now nothing fits, whichever engine does it. The new one may bring the fix, so that one stays.
            Files.write(copy.stored("one"), Files.readAllBytes(plugin(copy, maker, "one", "1.0.0", false, "")));
            own.engine("9.0.1", newEngine(copy, "9.0.1", Map.of()));
            check(name, "both do the same: the new engine is kept", update(copy) == 1
                && copy.applyStep().toString().contains("9.0.1"));
            icons(name, "for that new engine", copy.afterPrepare, "launcher=ok one=failed engine=ok");
        }
    }

    private static void stalledDownload(String name) throws Exception {
        try (Server slow = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, slow);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            slow.engine("9.0.0", engine);
            slow.stall = "/engine.jar";
            maker.plugin("one", "2.0.0", 1, plugin(copy, maker, "one", "2.0.0", true, ""));
            long start = System.nanoTime();
            CompletableFuture<Integer> fetch = later(() -> copy.run(copy.fetchStep()));
            String busy = "";
            while (!fetch.isDone() && !busy.equals("launcher= one=ok engine=downloading")) {
                Thread.sleep(50);
                // The program may be replacing the file.
                try {
                    busy = LauncherCopy.states(copy.screen());
                } catch (IOException e) {
                    continue;
                }
            }
            check(name, "icons while one is still coming: " + busy, !fetch.isDone());
            fetch.get();
            double seconds = (System.nanoTime() - start) / 1e9;
            icons(name, "after 20 seconds", copy.screen(), "launcher=downloading one=ok engine=failed");
            check(name, "nothing is left of writing the screen", !Files.exists(copy.components.resolve("update-screen.tmp")));
            check(name, "stops after " + 20 * FACTOR + " seconds (" + Math.round(seconds) + ")",
                seconds > 15 * FACTOR && seconds < 24 * FACTOR);
            List<String> step = copy.applyStep();
            Files.write(copy.exe, stock);
            check(name, "what did arrive is used", copy.run(step) == 0 && copy.has("one-2.0.0") && copy.engines().size() == 1);
        }
    }

    /** An installer runs during the launcher's update, or two at once. */
    private static void atTheSameTime(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            Path one = plugin(copy, maker, "one", "1.0.0", true, "");
            Path two = plugin(copy, maker, "two", "1.0.0", true, "");
            Path three = plugin(copy, maker, "three", "1.0.0", true, "");
            copy.component("add", "one", one);
            List<String> step = copy.applyStep();
            Files.write(copy.exe, stock);
            CompletableFuture<Integer> update = later(() -> copy.run(step));
            CompletableFuture<Integer> installer = later(() -> copy.component("add", "two", two));
            CompletableFuture<Integer> another = later(() -> copy.component("add", "three", three));
            check(name, "all succeed", update.get() == 0 && installer.get() == 0 && another.get() == 0);
            check(name, "all plugins are there", copy.has("one-1.0.0") && copy.has("two-1.0.0") && copy.has("three-1.0.0"));

            Files.write(copy.exe, stock);
            CompletableFuture<Integer> waiting;
            try (FileChannel lock = FileChannel.open(copy.components.resolve("lock"), StandardOpenOption.WRITE)) {
                lock.lock();
                waiting = later(() -> copy.run(step));
                Thread.sleep(4000);
                check(name, "it waits while something else is busy", !waiting.isDone()
                    && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
            }
            check(name, "and goes on after that", waiting.get() == 0 && copy.has("one-1.0.0") && copy.has("two-1.0.0"));
        }
    }

    /** A launcher update broke a plugin. The fix is released later, while the launcher is open. */
    private static void fixAfterTheUpdate(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            copy.component("add", "two", plugin(copy, maker, "two", "1.0.0", true, ""));
            check(name, "nothing to tell when all is well", !copy.page().contains("plugin-notice"));
            Files.write(copy.stored("one"), Files.readAllBytes(plugin(copy, maker, "one", "1.0.0", false, "")));
            update(copy);
            check(name, "the player is told that it waits", !copy.has("one-1.0.0") && copy.has("two-1.0.0")
                && copy.has("plugin-notice") && copy.page().contains("one does not work with this version"));

            byte[] before = Files.readAllBytes(copy.exe);
            Path last = copy.components.resolve("last-check");
            check(name, "without a fix it stops at once", copy.run(copy.checkStep()) == 0 && Files.exists(last)
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));
            maker.ruleset(2, "\"any\":true", null, LauncherCopy.ruleset(2, "fix", true));
            check(name, "it does not look again within 10 minutes", copy.run(copy.checkStep()) == 0
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));

            Files.setLastModifiedTime(last, longAgo());
            CompletableFuture<Integer> check;
            Path selfUpdate = Files.createDirectories(copy.dir.resolve("temp/" + "0a".repeat(20))).resolve("self-update.json");
            List<String> step = copy.checkStep();
            try (FileChannel open = openLauncher(copy)) {
                check = later(() -> copy.run(step));
                Thread.sleep(6000);
                check(name, "it waits while the launcher is open", !check.isDone()
                    && Arrays.equals(before, Files.readAllBytes(copy.exe)));
                check(name, "only one waits", copy.run(step) == 0 && !check.isDone());
                check(name, "the player is told that there is a fix", tells(copy, "ready one:1.0.0:ok:a fix was downloaded"
                    + " two:1.0.0:ok:a fix was downloaded engine:" + SelfUpdate.versionOf(engine) + ":ok"));
                Files.write(selfUpdate, new byte[0]);
            }
            Thread.sleep(4000);
            check(name, "it waits while the launcher replaces itself", !check.isDone()
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));
            Files.delete(selfUpdate);
            check(name, "then the plugin is back", check.get() == 0 && copy.has("fix"));
            check(name, "and the message is gone", !copy.page().contains("plugin-notice"));
            check(name, "and that the fix is installed", tells(copy, "done one:1.0.0:ok:the fix is installed"
                + " two:1.0.0:ok:the fix is installed engine:" + SelfUpdate.versionOf(engine) + ":ok"));

            before = Files.readAllBytes(copy.exe);
            check(name, "after that there is nothing to do", copy.run(copy.checkStep()) == 0
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));

            own.engine("9.0.0", newEngine(copy, "9.0.0", Map.of()));
            maker.plugin("two", "2.0.0", 1, plugin(copy, maker, "two", "2.0.0", true, ""));
            maker.rulesets.clear();
            Files.delete(last);
            check(name, "a new engine and plugin come the same way", copy.run(copy.checkStep()) == 0 && copy.has("fix")
                && SelfUpdate.versionOf(copy.stored("two")).equals("2.0.0") && copy.checkStep().toString().contains("9.0.0"));
            before = Files.readAllBytes(copy.exe);
            check(name, "the player is told what is new", tells(copy, "done one:1.0.0:ok: two:1.0.0>2.0.0:ok:"
                + " engine:" + SelfUpdate.versionOf(engine) + ">9.0.0:ok"));
            check(name, "and then there is nothing to do", copy.run(copy.checkStep()) == 0
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));
            check(name, "what the player did not see yet stays", notice(copy).startsWith("done "));

            maker.plugin("two", "3.0.0", 1, plugin(copy, maker, "two", "3.0.0", true,
                "public void prepare() { throw new IllegalStateException(\"broken\"); }"));
            Files.delete(last);
            check(name, "a new version that does not fit is not used", copy.run(copy.checkStep()) == 0
                && SelfUpdate.versionOf(copy.stored("two")).equals("2.0.0"));
            check(name, "and there is nothing to tell", notice(copy).isEmpty());
            maker.plugin("one", "1.1.0", 1, plugin(copy, maker, "one", "1.1.0", true, ""));
            Files.delete(last);
            check(name, "the other plugin is updated", copy.run(copy.checkStep()) == 0
                && SelfUpdate.versionOf(copy.stored("one")).equals("1.1.0"));
            check(name, "the player is told which one was not", tells(copy, "done one:1.0.0>1.1.0:ok:"
                + " two:2.0.0>3.0.0:failed:not installed; 2.0.0 still works engine:9.0.0:ok"));
        }
    }

    /** The launcher is open all the time, and two versions of a plugin are released after each other. */
    private static void releaseWhileOpen(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            byte[] before = Files.readAllBytes(copy.exe);
            Path last = copy.components.resolve("last-check");
            List<String> step = copy.checkStep();
            CompletableFuture<Integer> check;
            try (FileChannel open = openLauncher(copy)) {
                check = later(() -> copy.run(step));
                check(name, "it looks when the launcher opens", waitFor(() -> Files.exists(last)));
                Thread.sleep(3000);
                check(name, "it stays, and tells nothing", !check.isDone() && notice(copy).isEmpty());
                for (String version : List.of("1.1.0", "1.2.0")) {
                    maker.plugin("one", version, 1, plugin(copy, maker, "one", version, true, ""));
                    Files.setLastModifiedTime(last, longAgo());
                    String expected = "ready one:1.0.0>" + version + ":ok: engine:" + SelfUpdate.versionOf(engine) + ":ok";
                    check(name, "10 minutes later there is a card for " + version, waitFor(() -> notice(copy).equals(expected)));
                }
                String card = Files.readString(copy.components.resolve("update-notice.json"));
                Files.setLastModifiedTime(last, longAgo());
                check(name, "it looks again", waitFor(() -> Files.getLastModifiedTime(last).compareTo(longAgo()) > 0));
                Thread.sleep(3000);
                check(name, "the same news does not come back after the player closed it",
                    card.equals(Files.readString(copy.components.resolve("update-notice.json"))));
                check(name, "the launcher that is open does not change", !check.isDone()
                    && Arrays.equals(before, Files.readAllBytes(copy.exe)));
            }
            check(name, "when it closes, the newest version is added", check.get() == 0 && copy.has("one-1.2.0")
                && notice(copy).startsWith("done one:1.0.0>1.2.0:ok"));

            before = Files.readAllBytes(copy.exe);
            try (FileChannel open = openLauncher(copy)) {
                check = later(() -> copy.run(copy.checkStep()));
                Thread.sleep(3000);
                check(name, "it stays without news too", !check.isDone());
            }
            check(name, "and stops when the launcher closes", check.get(10L * FACTOR, TimeUnit.SECONDS) == 0
                && Arrays.equals(before, Files.readAllBytes(copy.exe)));
            check(name, "it does not stay when it may not change the launcher", copy.exe.toFile().setReadOnly()
                && later(() -> copy.run(copy.checkStep())).get(10L * FACTOR, TimeUnit.SECONDS) == 0);
            copy.exe.toFile().setWritable(true);
        }
    }

    /** As the time of a check: the next one is due. */
    private static FileTime longAgo() {
        return FileTime.fromMillis(System.currentTimeMillis() - 11 * 60_000L);
    }

    private interface Condition {
        boolean holds() throws Exception;
    }

    private static boolean waitFor(Condition condition) throws Exception {
        for (int i = 0; i < 100 * FACTOR; i++) {
            try {
                if (condition.holds()) {
                    return true;
                }
            } catch (IOException | RuntimeException e) {
                // Being written at this moment.
            }
            Thread.sleep(200);
        }
        return false;
    }

    /** The new launcher is made while the old one is open, and put in place when that has closed. */
    private static void withoutTheWindow(String name) throws Exception {
        try (Server own = new Server(); Server maker = new Server()) {
            LauncherCopy copy = copy(name, own);
            Path one = plugin(copy, maker, "one", "1.0.0", true, "");
            Path two = plugin(copy, maker, "two", "1.0.0", true, "");
            copy.component("add", "one", one);
            copy.component("add", "two", two);
            maker.plugin("one", "2.0.0", 1, plugin(copy, maker, "one", "2.0.0", true, ""));
            byte[] before = Files.readAllBytes(copy.exe);
            Map<String, String> records = records(copy);
            copy.downloadLauncher();
            copy.run(copy.fetchStep());
            List<String> step = copy.prepareStep();
            try (FileChannel open = openLauncher(copy)) {
                long start = System.nanoTime();
                check(name, "the new launcher is ready", copy.run(step) == 0 && copy.isReady());
                System.out.println(name + ": preparing took " + (System.nanoTime() - start) / 1_000_000 + " ms");
                Thread.sleep(1500);
                Map<String, String> now = records(copy);
                now.keySet().removeIf(f -> f.startsWith("pending") || f.startsWith("channel"));
                records.keySet().removeIf(f -> f.startsWith("pending") || f.startsWith("channel"));
                check(name, "nothing changes while the launcher is open", Arrays.equals(before, Files.readAllBytes(copy.exe))
                    && copy.hasFiles(false) && now.equals(records) && !Files.exists(copy.exe.resolveSibling("started.txt")));
                String screen = Files.readString(copy.components.resolve("update-screen.json"));
                check(name, "the update screen says how it went", screen.contains("Restarting") && screen.contains("\"next\": \"2.0.0\"")
                    && screen.contains("works with test") && !screen.contains("does not work"));
                icons(name, "when the new launcher is ready", copy.screen(), "launcher=ok one=ok two=ok engine=ok");
            }
            check(name, "after it closed the new one is started", copy.waitForStart());
            check(name, "all its files are new", copy.hasFiles(true)
                && Files.readString(copy.metafile()).contains("\"version\":\"test\""));
            check(name, "the plugins are in it, one of them new", copy.has("one-2.0.0") && copy.has("two-1.0.0")
                && SelfUpdate.versionOf(copy.stored("one")).equals("2.0.0"));
            check(name, "the next update does the same", step.equals(copy.prepareStep()) && !copy.applyStep().isEmpty());
            check(name, "nothing is left to repair", !copy.page().contains("plugin-notice")
                && !Files.exists(copy.components.resolve("swap-tried")) && copy.log().contains("swap: done"));

            own.engine("9.0.0", newEngine(copy, "9.0.0", Map.of()));
            check(name, "with a newer engine", update(copy) == 0 && copy.has("one-2.0.0")
                && copy.prepareStep().toString().contains("home\\components\\launcher-patcher-9.0.0.jar")
                && !copy.prepareStep().toString().contains("components-next"));
            check(name, "and that one can do the next update", update(copy) == 0 && copy.log().contains("swap: done")
                && copy.engines().equals(List.of("launcher-patcher-9.0.0.jar")));

            check(name, "removed: the stock launcher, byte for byte", copy.component("remove", "one", one) == 0
                && copy.component("remove", "two", two) == 0 && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
        }
    }

    /** Preparing is not possible, so the launcher goes on with its own steps. */
    private static void launcherDoesIt(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            byte[] before = Files.readAllBytes(copy.exe);

            copy.downloadLauncher();
            try (var pieces = Files.walk(copy.download().resolve("pieces"))) {
                Path piece = pieces.filter(Files::isRegularFile).sorted().findFirst().orElseThrow();
                byte[] data = Files.readAllBytes(piece);
                data[data.length / 2] ^= 1;
                Files.write(piece, data);
            }
            copy.run(copy.fetchStep());
            check(name, "a damaged piece", isRefused(copy, before) && copy.log().contains("is missing or damaged"));
            icons(name, "when it is not possible", copy.screen(), "launcher=ok one=ok engine=");

            copy.downloadLauncher();
            copy.update.put("SU_REMOTE_DIGEST", "0".repeat(64));
            check(name, "another list of files", isRefused(copy, before));

            copy.downloadLauncher();
            Map<String, byte[]> files = new LinkedHashMap<>(LauncherCopy.NEW_FILES);
            files.put("../outside.dll", new byte[10]);
            files.put("JagexLauncher.exe", stock);
            copy.writePieces(files);
            check(name, "a file outside the folder", isRefused(copy, before)
                && copy.log().contains("outside the launcher's folder"));

            copy.downloadLauncher();
            String target = copy.update.remove("SU_TARGET_DIR");
            check(name, "a launcher that does not say where it is", isRefused(copy, before));
            copy.update.put("SU_TARGET_DIR", target);

            copy.downloadLauncher();
            try (FileChannel lock = FileChannel.open(copy.components.resolve("lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE)) {
                lock.lock();
                check(name, "an installer is busy", isRefused(copy, before));
            }
            List<String> apply = copy.applyStep();
            Files.write(copy.exe, stock);
            check(name, "then the plugins come back as before", copy.run(apply) == 0 && copy.has("one-1.0.0")
                && !copy.prepareStep().isEmpty());
        }
    }

    private static boolean isRefused(LauncherCopy copy, byte[] before) throws Exception {
        return copy.run(copy.prepareStep()) == 1 && !copy.isReady() && copy.hasFiles(false) && Arrays.equals(before, Files.readAllBytes(copy.exe))
            && !Files.exists(copy.exe.resolveSibling("components-next"))
            && !Files.exists(copy.exe.resolveSibling("started.txt"));
    }

    /** The list of files cannot be written, after most files have been replaced. */
    private static void swapThatFails(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            maker.plugin("one", "2.0.0", 1, plugin(copy, maker, "one", "2.0.0", true, ""));
            copy.downloadLauncher();
            Files.delete(copy.metafile());
            Files.createDirectories(copy.metafile());
            copy.run(copy.fetchStep());
            goesBack(name, copy, "swap: failed");
            thenTheOtherWay(name, copy);
            check(name, "says that it put everything back", !copy.log().contains("could not put something back"));
        }
    }

    /** A virus scanner, or another program, keeps a file of the launcher open. */
    private static void fileInUse(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            copy.component("add", "one", plugin(copy, maker, "one", "1.0.0", true, ""));
            copy.downloadLauncher();
            try (FileChannel open = FileChannel.open(copy.exe.resolveSibling("changed.dll"), StandardOpenOption.READ,
                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                goesBack(name, copy, "still in use");
            }
            thenTheOtherWay(name, copy);
        }
    }

    /** The old launcher is started again as it was. */
    private static void goesBack(String name, LauncherCopy copy, String reason) throws Exception {
        byte[] before = Files.readAllBytes(copy.exe);
        Map<String, String> records = records(copy);
        List<String> step = copy.prepareStep();
        check(name, "the new launcher is ready", copy.run(step) == 0 && copy.isReady());
        check(name, "the old launcher is started", copy.waitForStart() && copy.log().contains(reason));
        records.put("swap-tried", "");
        Map<String, String> now = records(copy);
        now.put("swap-tried", "");
        check(name, "everything is as it was", Arrays.equals(before, Files.readAllBytes(copy.exe)) && records.equals(now));
        for (String file : List.of("same.pak", "changed.dll", "obsolete.dll")) {
            check(name, file + " is there", Files.isRegularFile(copy.exe.resolveSibling(file)));
        }
    }

    /** The next try is the launcher's own way. */
    private static void thenTheOtherWay(String name, LauncherCopy copy) throws Exception {
        copy.downloadLauncher();
        check(name, "the same version is not tried again", copy.run(copy.prepareStep()) == 1 && !copy.isReady());
        List<String> apply = copy.applyStep();
        Files.write(copy.exe, stock);
        check(name, "the launcher's own way works then", copy.run(apply) == 0
            && (copy.has("one-1.0.0") || copy.has("one-2.0.0")) && !Files.exists(copy.components.resolve("swap-tried")));
    }

    /** Our files with their checksums, without the logs, the stock copies and what is only there to wait. */
    private static Map<String, String> records(LauncherCopy copy) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var files = Files.walk(copy.components)) {
            for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
                String name = copy.components.relativize(file).toString();
                if (!name.endsWith("log") && !name.endsWith("lock") && !name.startsWith("backup") && !name.equals("update-screen.json")) {
                    out.put(name, Bytes.sha256Hex(Files.readAllBytes(file)));
                }
            }
        }
        return out;
    }

    /** An uninstaller, and a launcher that another program changed. */
    private static void checkGivesWay(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            Path one = plugin(copy, maker, "one", "1.0.0", true, "");
            Path two = plugin(copy, maker, "two", "1.0.0", true, "");
            copy.component("add", "one", one);
            copy.component("add", "two", two);
            Files.write(copy.stored("two"), Files.readAllBytes(plugin(copy, maker, "two", "1.0.0", false, "")));
            update(copy);
            maker.ruleset(2, "\"any\":true", "9.0.0", LauncherCopy.ruleset(2, "fix", true));
            List<String> step = copy.checkStep();
            CompletableFuture<Integer> check;
            CompletableFuture<Integer> remove;
            try (FileChannel open = openLauncher(copy); FileChannel lock = FileChannel.open(
                    copy.components.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                check = later(() -> copy.run(step));
                Thread.sleep(4000);
                check(name, "it waits", !check.isDone());
                lock.lock();
                remove = later(() -> copy.component("remove", "one", one));
                check(name, "it stops for something else", check.get() == 0);
                check(name, "and does not say any more that something is ready", notice(copy).isEmpty());
            }
            check(name, "a plugin can be removed while another one waits for a fix", remove.get() == 0
                && !copy.has("one-1.0.0") && !copy.applyStep().isEmpty());
            Files.deleteIfExists(copy.components.resolve("last-check"));
            maker.ruleset(3, "\"any\":true", null, LauncherCopy.ruleset(3, "later-fix", true));
            check(name, "and that one still comes back", copy.run(copy.checkStep()) == 0 && copy.has("later-fix"));
            check(name, "all removed: the stock launcher, byte for byte", copy.component("remove", "two", two) == 0
                && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
            check(name, "all removed: nothing is left of the check", listing(copy.components).stream()
                .map(f -> Path.of(f).getFileName().toString()).noneMatch(f -> f.contains("check") || f.contains("tried") || f.contains("notice")
                    || f.contains("launcher-patcher")));
        }
    }

    /** What a virus scanner or a power cut can leave behind. Removing must still work. */
    private static void missingJarsAndStops(String name) throws Exception {
        try (Server maker = new Server()) {
            LauncherCopy copy = copy(name, null);
            Path none = Files.createDirectories(copy.dir.resolve("none"));
            Path one = plugin(copy, maker, "one", "1.0.0", true, "");
            Path two = plugin(copy, maker, "two", "1.0.0", true, "");
            Path three = plugin(copy, maker, "three", "1.0.0", true, "");
            copy.component("add", "one", one);
            copy.component("add", "two", two);
            copy.component("add", "three", three);
            Files.delete(copy.stored("one"));
            check(name, "another plugin can be removed without the jar of one", copy.component("remove", "three", none) == 0
                && !copy.has("three-1.0.0") && copy.has("two-1.0.0"));
            check(name, "and that one too", copy.component("remove", "one", none) == 0 && !copy.has("one-1.0.0")
                && copy.has("two-1.0.0"));
            // Stopped after the launcher was changed, and before that was recorded.
            Path list = copy.components.resolve("state.json");
            Map<String, Object> state = Json.object(Files.readString(list));
            state.put("nextStock", state.remove("stock"));
            state.put("nextPatched", state.remove("patched"));
            Files.writeString(list, Json.write(state));
            check(name, "after a stop it can still be removed, byte for byte", copy.component("remove", "two", none) == 0
                && Arrays.equals(stock, Files.readAllBytes(copy.exe)));
        }
    }

    /** What the page tells about our own update, as {@code ready one:1.0.0>1.0.1:ok:note engine:0.0.1:ok}; empty without it. */
    private static String notice(LauncherCopy copy) throws IOException {
        Path file = copy.components.resolve("update-notice.json");
        if (!Files.exists(file)) {
            return "";
        }
        Map<String, Object> notice = Json.object(Files.readString(file));
        StringBuilder out = new StringBuilder().append(notice.get("kind"));
        for (Object plugin : (List<?>) notice.get("plugins")) {
            Map<?, ?> row = (Map<?, ?>) plugin;
            out.append(' ').append(row.get("id")).append(':').append(versions(row)).append(':').append(row.get("note"));
        }
        return out.append(" engine:").append(versions((Map<?, ?>) notice.get("engine"))).toString();
    }

    /** Says what the page tells when that is something else. */
    private static boolean tells(LauncherCopy copy, String expected) throws IOException {
        String notice = notice(copy);
        if (!notice.equals(expected)) {
            System.out.println("notice: " + notice + "\n   not: " + expected);
        }
        return notice.equals(expected);
    }

    private static String versions(Map<?, ?> row) {
        return row.get("version") + ("".equals(row.get("next")) ? "" : ">" + row.get("next")) + ":" + row.get("state");
    }

    /** As Windows does for an exe that runs: nothing can write to it. */
    private static FileChannel openLauncher(LauncherCopy copy) throws IOException {
        return FileChannel.open(copy.exe, StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
    }

    // ---------------------------------------------------------------- tools

    private static LauncherCopy copy(String name, Server engineServer) throws IOException {
        return copy(root.resolve(name), engineServer);
    }

    private static LauncherCopy copy(Path dir, Server engineServer) throws IOException {
        LauncherCopy copy = new LauncherCopy(dir, stock, engine, java);
        copy.environment.put("TEMP", Files.createDirectories(copy.dir.resolve("temp")).toString());
        if (engineServer != null) {
            copy.environment.put("BETTERJAGEXLAUNCHER_CHANNEL_URL", engineServer.url("/manifest.json"));
            copy.environment.put("BETTERJAGEXLAUNCHER_CHANNEL_SIGNING_KEY", publicKey);
        }
        return copy;
    }

    /** A launcher update as it normally goes, and otherwise the launcher's own way. Returns 0 when every plugin was added. */
    private static int update(LauncherCopy copy) throws Exception {
        List<String> step = copy.applyStep();
        copy.run(copy.fetchStep());
        copy.afterFetch = copy.screen();
        copy.downloadLauncher();
        int prepared;
        try (FileChannel open = openLauncher(copy)) {
            prepared = copy.run(copy.prepareStep());
            copy.afterPrepare = copy.screen();
        }
        if (prepared == 0) {
            return copy.waitForStart() && copy.log().contains("swap: done") && !copy.log().contains("prepare: failed:") ? 0 : 1;
        }
        Files.write(copy.exe, stock);
        return copy.run(step);
    }

    /** A plugin that updates from {@code server}. Its own ruleset, version 1, adds {@code id-version} to the page. */
    private static Path plugin(LauncherCopy copy, Server server, String id, String version, boolean fits, String more)
            throws Exception {
        return copy.plugin(id + "-" + version + (fits ? "" : "-broken"), id, version,
            LauncherCopy.returns("rulesetJson", LauncherCopy.ruleset(1, id + "-" + version, fits))
                + LauncherCopy.returns("updateUrl", server.url("/manifest.json"))
                + LauncherCopy.returns("updateKey", publicKey) + more);
    }

    /** This engine as another version, compiled from its sources with {@code changes}. */
    private static Path newEngine(LauncherCopy copy, String version, Map<String, String> changes) throws Exception {
        Map<String, String> code = new TreeMap<>();
        int changed = 0;
        try (var walk = Files.walk(sources)) {
            for (Path file : walk.filter(f -> f.toString().endsWith(".java")).collect(Collectors.toList())) {
                String text = Files.readString(file);
                for (Map.Entry<String, String> change : changes.entrySet()) {
                    if (text.contains(change.getKey())) {
                        text = text.replace(change.getKey(), change.getValue());
                        changed++;
                    }
                }
                code.put(sources.relativize(file).toString().replace('\\', '.').replaceAll("\\.java$", ""), text);
            }
        }
        if (changed != changes.size()) {
            throw new IllegalStateException("the engine's sources have changed: " + changes.keySet());
        }
        Path classes = Files.createDirectories(copy.dir.resolve("classes/engine-" + version));
        LauncherCopy.compile(code, engine.toString(), classes);
        Map<String, byte[]> resources = new TreeMap<>();
        try (var walk = Files.walk(sources.resolve("../resources").normalize())) {
            for (Path file : walk.filter(Files::isRegularFile).collect(Collectors.toList())) {
                resources.put(sources.resolve("../resources").normalize().relativize(file).toString().replace('\\', '/'),
                    Files.readAllBytes(file));
            }
        }
        Path jar = copy.dir.resolve("engine-" + version + ".jar");
        LauncherCopy.jar(jar, version, classes, resources);
        return jar;
    }

    private static List<String> listing(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return List.of();
        }
        try (var files = Files.list(folder)) {
            return files.map(Path::toString).collect(Collectors.toList());
        }
    }

    private interface Command {
        int run() throws Exception;
    }

    private static CompletableFuture<Integer> later(Command command) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return command.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, task -> new Thread(task).start());
    }

    /** What the icons on the update screen say. */
    private static void icons(String situation, String when, Map<String, Object> screen, String expected) {
        String states = LauncherCopy.states(screen);
        check(situation, "icons " + when + (states.equals(expected) ? "" : ": " + states + " instead of " + expected),
            states.equals(expected));
    }

    private static void check(String situation, String what, boolean ok) {
        CHECKS.add((ok ? "  [ ok ] " : "  [FAIL] ") + situation + ": " + what);
        if (!ok) {
            FAILED.add(situation);
        }
    }

    /** What the commands of a failed situation wrote. */
    private static void printLogs(String situation) throws IOException {
        try (var folders = Files.list(root)) {
            for (Path folder : folders.filter(f -> f.getFileName().toString().startsWith(situation))
                    .collect(Collectors.toList())) {
                for (Path log : List.of(folder.resolve("output.txt"), folder.resolve("home/components/check.log"),
                        folder.resolve("home/components/update.log"))) {
                    if (Files.exists(log)) {
                        List<String> lines = Files.readAllLines(log);
                        System.out.println("---- " + root.relativize(log));
                        lines.subList(Math.max(0, lines.size() - 60), lines.size()).forEach(System.out::println);
                    }
                }
            }
        }
    }

    /** The releases of one repository. It signs its manifest with {@link #key}, or not when that is null. */
    private static final class Server implements AutoCloseable {
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final Map<Integer, String> rulesets = new TreeMap<>();
        private final Map<String, String> plugins = new TreeMap<>();
        final List<String> offered = new ArrayList<>();
        private final HttpServer server;
        private String engineEntry;
        volatile String key = privateKey;
        volatile String time = "2026-01-02T00:00:00Z";
        volatile String address;
        volatile String stall = "";

        Server() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task);
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                byte[] body = path.startsWith("/manifest.json") ? manifest(path.endsWith(".sig")) : files.get(path);
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, body.length);
                    if (path.equals(stall)) {
                        exchange.getResponseBody().write(body, 0, 10);
                        exchange.getResponseBody().flush();
                        try {
                            Thread.sleep(60_000L * FACTOR);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    exchange.getResponseBody().write(body);
                }
                exchange.close();
            });
            server.start();
            address = url("/manifest.json");
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        void engine(String version, Path jar) throws IOException {
            engineEntry = jar("/engine.jar", version, 0, jar);
        }

        void plugin(String id, String version, int minEngine, Path jar) throws IOException {
            plugins.put(id, jar("/" + id + ".jar", version, minEngine, jar));
        }

        private String jar(String path, String version, int minEngine, Path jar) throws IOException {
            files.put(path, Files.readAllBytes(jar));
            return "{\"version\":\"" + version + "\",\"minEngineVersion\":" + minEngine + "," + address(path) + "}";
        }

        void ruleset(int version, String fingerprint, String minPlugin, String text) {
            String path = "/rules-v" + version + ".json";
            files.put(path, text.getBytes(StandardCharsets.UTF_8));
            rulesets.put(version, "{\"rulesetVersion\":" + version + ",\"fingerprint\":{" + fingerprint + "},"
                + (minPlugin == null ? "" : "\"minPluginVersion\":\"" + minPlugin + "\",") + address(path) + "}");
        }

        private String address(String path) {
            return "\"url\":\"" + url(path) + "\",\"sha256\":\"" + Bytes.sha256Hex(files.get(path)) + "\"";
        }

        private byte[] manifest(boolean signature) {
            byte[] text = ("{\"schemaVersion\":1,\"generatedUtc\":\"" + time + "\",\"address\":\"" + address
                + "\",\"rulesets\":[" + String.join(",", rulesets.values()) + "]"
                + (engineEntry == null ? "" : ",\"patcher\":{\"latest\":" + engineEntry + "}") + ",\"components\":{"
                + plugins.entrySet().stream().map(p -> "\"" + p.getKey() + "\":" + p.getValue())
                    .collect(Collectors.joining(",")) + "},\"plugins\":[" + String.join(",", offered) + "]}").getBytes(StandardCharsets.UTF_8);
            try {
                return !signature ? text : key == null ? null : ManifestSigner.sign(key, text);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
