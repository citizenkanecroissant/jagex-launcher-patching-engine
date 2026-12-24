package better.jagexlauncher.launcher.core.channel;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.jar.JarFile;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.ComponentLoader;
import better.jagexlauncher.launcher.core.ComponentManager;
import better.jagexlauncher.launcher.core.ComponentProvider;
import better.jagexlauncher.launcher.core.Json;
import better.jagexlauncher.launcher.core.LauncherSource;
import better.jagexlauncher.launcher.core.RulesRepository;

/**
 * Prepares a release: the files of one new version, and the signed {@code manifest.json} that tells clients about it. It
 * uploads nothing; {@code src/main/scripts/release.sh} does. See docs/RULESET_RELEASE.md.
 *
 * <pre>
 *   publishComponent &lt;jar&gt; &lt;empty folder&gt;           the engine or a plugin
 *       [--min-engine=&lt;n&gt;]                          engine level it needs (default: that of this engine)
 *       [--no-updates]                              a plugin that has no update address on purpose
 *   publishRule &lt;ruleset.json&gt; &lt;empty folder&gt;       only a ruleset
 *       [--fingerprint=&lt;sha256&gt;]                    only for the launcher whose page has this checksum;
 *                                                 the name of a channel is the launcher in it
 *       [--min-plugin=&lt;x.y.z&gt;]                      plugin version it needs
 *       [--jar=&lt;jar&gt;]                               the engine or plugin that it is for, to check its address and key;
 *                                                 required with --base-url
 *   both:
 *       [--current=&lt;folder&gt;]                        manifest.json and manifest.json.sig of the newest release
 *       [--base-url=&lt;url&gt;]                          where the files will be; without it only their names, to try it
 * </pre>
 *
 * <p>Clients only look at the newest release, so its manifest must have everything: the entries of the current one are
 * taken over. The private key is in {@code BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY}, never in an argument, which other
 * programs can see. The result is read back and checked as a client does it.
 *
 * <p>The address and the key in the jar must be those of this release: a client with wrong ones finds no later version either.
 * The address is in the manifest too, because one key can be used for several repositories: a client refuses the manifest of
 * another one.
 */
public final class Publisher {

    /** Older rulesets keep working for players with an older launcher, but every client downloads all of them. */
    private static final int MAX_RULESETS = 10;
    private static final String VERSION = "\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}";

    private final Path out;
    private final String baseUrl;
    private final String privateKey;
    private final Map<String, Object> manifest;

    private Publisher(Path out, Path current, String baseUrl, String privateKey) throws Exception {
        this.out = out;
        this.baseUrl = baseUrl;
        this.privateKey = privateKey;
        if (privateKey == null || privateKey.trim().isEmpty()) {
            throw new IllegalStateException("no signing key: set BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY; clients refuse"
                + " what is not signed");
        }
        if (!baseUrl.isEmpty() && !baseUrl.startsWith("https://")) {
            throw new IllegalArgumentException("clients only download over https: " + baseUrl);
        }
        if (Files.isDirectory(out)) {
            try (var files = Files.list(out)) {
                if (files.findAny().isPresent()) {
                    throw new IllegalStateException(out + " is not empty; everything in it would be uploaded");
                }
            }
        }
        Files.createDirectories(out);
        manifest = current == null ? newManifest() : readSigned(current, privateKey);
    }

    /** For {@code publishComponent} and {@code publishRule}. */
    public static void main(String command, List<String> args) throws Exception {
        main(command, args, System.getenv("BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY"));
    }

    static void main(String command, List<String> args, String privateKey) throws Exception {
        List<String> files = new ArrayList<>();
        Map<String, String> options = new LinkedHashMap<>();
        for (String a : args) {
            int is = a.indexOf('=');
            if (a.startsWith("--") && is > 0) {
                options.put(a.substring(2, is), a.substring(is + 1).trim());
            } else if (a.equals("--no-updates")) {
                options.put("no-updates", "true");
            } else if (a.startsWith("--")) {
                throw new IllegalArgumentException("unknown option " + a);
            } else {
                files.add(a);
            }
        }
        boolean component = "publishComponent".equals(command);
        List<String> known = component ? List.of("current", "base-url", "min-engine", "no-updates")
            : List.of("current", "base-url", "fingerprint", "min-plugin", "jar");
        for (String option : options.keySet()) {
            if (!known.contains(option)) {
                throw new IllegalArgumentException("unknown option --" + option + "; " + command + " has " + known);
            }
        }
        if (files.size() != 2) {
            throw new IllegalArgumentException(command + " <file> <empty folder> " + known);
        }
        String current = options.getOrDefault("current", "");
        Publisher p = new Publisher(Paths.get(files.get(1)), current.isEmpty() ? null : Paths.get(current),
            options.getOrDefault("base-url", ""), privateKey);
        Path file = Paths.get(files.get(0));
        if (component) {
            String level = options.getOrDefault("min-engine", "");
            p.component(file, level.isEmpty() ? SelfUpdate.ENGINE_VERSION : Integer.parseInt(level),
                options.containsKey("no-updates"));
        } else {
            String fingerprint = options.getOrDefault("fingerprint", "");
            if (LauncherSource.isChannel(fingerprint)) {
                fingerprint = ComponentManager.fingerprintOf(Files.readAllBytes(LauncherSource.get(fingerprint)));
            }
            String jar = options.getOrDefault("jar", "");
            if (!jar.isEmpty()) {
                p.checkAddress(Paths.get(jar), false);
            } else if (!p.baseUrl.isEmpty()) {
                throw new IllegalArgumentException("--jar is missing: the engine or plugin that the ruleset is for");
            }
            p.ruleset(file, fingerprint, options.getOrDefault("min-plugin", ""));
        }
    }

    static void component(Path jar, Path out, Path current, String baseUrl, String privateKey, boolean noUpdates)
            throws Exception {
        new Publisher(out, current, baseUrl, privateKey).component(jar, SelfUpdate.ENGINE_VERSION, noUpdates);
    }

    static void ruleset(Path file, Path out, Path current, String baseUrl, String privateKey, String fingerprint,
                        String minPlugin) throws Exception {
        new Publisher(out, current, baseUrl, privateKey).ruleset(file, fingerprint, minPlugin);
    }

    // ---------------------------------------------------------------- the new version

    private void component(Path jar, int minEngine, boolean noUpdates) throws Exception {
        String id = checkAddress(jar, noUpdates);
        String version = SelfUpdate.versionOf(jar);
        if (!version.matches(VERSION)) {
            throw new IllegalStateException(jar + ": its version is " + version + "; a release needs x.y.z");
        }
        String name = (id == null ? "launcher-patcher" : id) + "-" + version + ".jar";
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("version", version);
        if (id != null) {
            entry.put("minEngineVersion", minEngine);
        }
        Map<String, Object> parent = section(manifest, id == null ? "patcher" : "components");
        String key = id == null ? "latest" : id;
        Object old = parent.get(key);
        if (old instanceof Map) {
            String before = String.valueOf(((Map<?, ?>) old).get("version"));
            if (SelfUpdate.compareVersions(version, before) <= 0) {
                throw new IllegalStateException("version " + version + " is not higher than " + before
                    + ", the released one; raise it first");
            }
        }
        parent.put(key, entry);
        store(jar, name, entry);
        finish("v" + version, name, entry);
    }

    private void ruleset(Path file, String fingerprint, String minPlugin) throws Exception {
        String text = Files.readString(file);
        RulesRepository.parseRules(text); // As a client does it: a mistake must stop here.
        Object number = Json.object(text).get("rulesetVersion");
        if (!(number instanceof Number) || ((Number) number).intValue() < 1) {
            throw new IllegalStateException(file + " has no rulesetVersion");
        }
        int version = ((Number) number).intValue();
        if (!fingerprint.isEmpty() && !fingerprint.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("--fingerprint must be a sha256 or a channel: " + fingerprint);
        }
        if (!minPlugin.isEmpty() && !minPlugin.matches(VERSION)) {
            throw new IllegalArgumentException("--min-plugin must be x.y.z: " + minPlugin);
        }
        List<Object> rulesets = rulesets();
        for (Object o : rulesets) {
            int before = versionOf(o);
            if (version <= before) {
                throw new IllegalStateException("rulesetVersion " + version + " is not higher than " + before
                    + ", which is released; raise it first");
            }
        }
        String name = "rules-v" + version + ".json";
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("rulesetVersion", version);
        entry.put("fingerprint", fingerprint.isEmpty() ? Map.of("any", true)
            : Map.of("bundleSha256", fingerprint.toLowerCase(java.util.Locale.ROOT)));
        if (!minPlugin.isEmpty()) {
            entry.put("minPluginVersion", minPlugin);
        }
        rulesets.add(entry);
        rulesets.sort(Comparator.comparingInt(Publisher::versionOf));
        while (rulesets.size() > MAX_RULESETS) {
            System.out.println("publish: left out the oldest ruleset, v" + versionOf(rulesets.remove(0)));
        }
        store(file, name, entry);
        finish("rules-v" + version, name, entry);
    }

    /**
     * Checks where the engine or plugin in {@code jar} looks for new versions, and with which key.
     *
     * @return the id of the plugin, or null when it is the engine
     */
    private String checkAddress(Path jar, boolean noUpdates) throws Exception {
        String id = null;
        String url;
        String key;
        try (JarFile f = new JarFile(jar.toFile()); ComponentLoader loader = new ComponentLoader(jar)) {
            if (f.getEntry(Publisher.class.getName().replace('.', '/') + ".class") != null) {
                Properties settings = new Properties();
                if (f.getEntry("launcher-patcher.properties") != null) {
                    try (InputStream in = f.getInputStream(f.getEntry("launcher-patcher.properties"))) {
                        settings.load(in);
                    }
                }
                if (f.getEntry(PluginList.FILE) != null) {
                    try (InputStream in = f.getInputStream(f.getEntry(PluginList.FILE))) {
                        PluginList.addTo(manifest, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                url = settings.getProperty("channel.url");
                key = settings.getProperty("channel.signingKey");
            } else {
                List<ComponentProvider> plugins = new ArrayList<>();
                ServiceLoader.load(ComponentProvider.class, loader).forEach(plugins::add);
                if (plugins.size() != 1 || !plugins.get(0).id().matches("[A-Za-z0-9_.-]+")) {
                    throw new IllegalStateException(jar + ": expected the engine or one plugin, found " + plugins);
                }
                id = plugins.get(0).id();
                url = plugins.get(0).updateUrl();
                key = plugins.get(0).updateKey();
            }
        }
        checkAddress(url == null ? "" : url.trim(), key == null ? "" : key.trim(), id != null && noUpdates);
        return id;
    }

    private void checkAddress(String url, String key, boolean noUpdates) throws Exception {
        if (url.isEmpty() && key.isEmpty()) {
            if (noUpdates) {
                return;
            }
            throw new IllegalStateException("the update address and the public key are not filled in, so whoever installs this"
                + " version gets no later one; a plugin that wants that needs --no-updates");
        }
        if (url.isEmpty() || key.isEmpty()) {
            throw new IllegalStateException("the update " + (url.isEmpty() ? "key is filled in, but the address"
                : "address is filled in, but the public key") + " is not; clients need both");
        }
        if (!Arrays.equals(ManifestSigner.publicKeyOf(privateKey), decoded(key))) {
            throw new IllegalStateException("the private key does not belong to the public key in the settings, so clients"
                + " would refuse this release");
        }
        if (!url.startsWith("https://")) {
            throw new IllegalStateException("clients only download over https: " + url);
        }
        // Another host can be right: it can send clients on to these releases.
        String releases = baseUrl.replaceAll("/releases/download/.*", "/releases/");
        if (url.startsWith("https://github.com/") && !baseUrl.isEmpty()
                && !url.equalsIgnoreCase(releases + "latest/download/manifest.json")) {
            throw new IllegalStateException("the update address is " + url + ", but this release is found at " + releases
                + "latest/download/manifest.json");
        }
        Object before = manifest.put("address", url);
        if (before != null && !url.equalsIgnoreCase(String.valueOf(before))) {
            throw new IllegalStateException("the update address was " + before + "; installed versions still look there, and"
                + " refuse a manifest for " + url);
        }
    }

    private static byte[] decoded(String key) {
        try {
            return Base64.getDecoder().decode(key);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    // ---------------------------------------------------------------- files

    private void store(Path source, String name, Map<String, Object> entry) throws Exception {
        byte[] data = Files.readAllBytes(source);
        Files.write(out.resolve(name), data);
        entry.put("url", baseUrl.isEmpty() ? name : baseUrl.replaceAll("/+$", "") + "/" + name);
        entry.put("sha256", Bytes.sha256Hex(data));
    }

    private void finish(String tag, String name, Map<String, Object> entry) throws Exception {
        // Clients refuse one that is older than what they have.
        Instant before = Updates.timeOf(manifest);
        Instant now = Instant.now();
        manifest.put("generatedUtc", (now.isAfter(before) ? now : before.plusSeconds(1)).toString());
        byte[] text = (Json.write(manifest) + "\n").getBytes(StandardCharsets.UTF_8);
        Files.write(out.resolve("manifest.json"), text);
        Files.write(out.resolve("manifest.json.sig"), ManifestSigner.sign(privateKey, text));

        // Read everything back, as a client does.
        String written = Json.write(readSigned(out, privateKey));
        if (!written.contains((String) entry.get("url"))
                || !Bytes.sha256Hex(Files.readAllBytes(out.resolve(name))).equals(entry.get("sha256"))) {
            throw new IllegalStateException("the prepared files do not match the manifest");
        }
        System.out.println("publish: prepared " + tag + " in " + out.toAbsolutePath());
        System.out.println(written);
        System.out.println("publish: tag=" + tag);
    }

    private static Map<String, Object> newManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", 1);
        m.put("generatedUtc", "");
        m.put("rulesets", new ArrayList<>());
        return m;
    }

    private static Map<String, Object> readSigned(Path folder, String privateKey) throws Exception {
        byte[] text = Files.readAllBytes(folder.resolve("manifest.json"));
        byte[] signature = Files.readAllBytes(folder.resolve("manifest.json.sig"));
        if (!ManifestSigner.verify(ManifestSigner.publicKeyOf(privateKey), text, signature)) {
            throw new IllegalStateException(folder + ": manifest.json was not signed with this key");
        }
        String json = new String(text, StandardCharsets.UTF_8);
        PatchChannel.parseManifest(json);
        return Json.object(json);
    }

    @SuppressWarnings("unchecked")
    private List<Object> rulesets() {
        return (List<Object>) manifest.get("rulesets");
    }

    private static int versionOf(Object ruleset) {
        return ((Number) ((Map<?, ?>) ruleset).get("rulesetVersion")).intValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> manifest, String name) {
        return (Map<String, Object>) manifest.computeIfAbsent(name, k -> new LinkedHashMap<String, Object>());
    }
}
