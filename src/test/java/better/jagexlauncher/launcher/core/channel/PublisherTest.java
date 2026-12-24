package better.jagexlauncher.launcher.core.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import better.jagexlauncher.launcher.TestComponentProvider;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.ComponentProvider;
import better.jagexlauncher.launcher.core.Json;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** Prepares releases one after the other, each from the manifest of the one before. */
class PublisherTest {

    private static final String BASE = "https://example.org/releases/download/x";
    private static String key;
    private static String otherKey;

    @TempDir
    Path dir;
    private int folders;

    @BeforeAll
    static void keys(@TempDir Path folder) throws Exception {
        SigningKey.create(folder.resolve("a"));
        SigningKey.create(folder.resolve("b"));
        key = Files.readString(folder.resolve("a/signing-key.private"));
        otherKey = Files.readString(folder.resolve("b/signing-key.private"));
    }

    @Test
    void theListOfPluginsIsRight() throws Exception {
        String list = Files.readString(Path.of("src/main/resources", PluginList.FILE));
        Map<String, Object> manifest = new java.util.LinkedHashMap<>();
        PluginList.addTo(manifest, list);
        List<PluginList.Plugin> plugins = PluginList.parse(Json.write(manifest));
        assertTrue(plugins.stream().anyMatch(p -> p.id.equals("mca") && p.name.equals("Multi-account")));
        assertThrows(IllegalStateException.class, () -> PluginList.addTo(manifest, list.replace("https:", "http:")));
        assertThrows(IllegalStateException.class, () -> PluginList.addTo(manifest, list.replace("\"mca\"", "\"a b\"")));
        assertThrows(IllegalStateException.class, () -> PluginList.addTo(manifest, list.replace("\"name\"", "\"nam\"")));
    }

    @Test
    void everyReleaseKeepsTheEntriesOfTheOneBefore() throws Exception {
        Path first = component(jar("0.0.1", TestComponentProvider.class), null);
        Path second = rules(ruleset(4), first, "", "0.0.1");
        Path third = component(jar("0.0.2", TestComponentProvider.class), second);
        Path fourth = next();
        Publisher.component(jar("0.0.6", Publisher.class, settings("https://example.org/latest/manifest.json", key)), fourth, third,
            BASE, key, false);

        Map<String, Object> m = manifest(fourth);
        String id = new TestComponentProvider().id();
        Map<?, ?> plugin = (Map<?, ?>) ((Map<?, ?>) m.get("components")).get(id);
        assertEquals("0.0.2", plugin.get("version"));
        assertEquals(BASE + "/" + id + "-0.0.2.jar", plugin.get("url"));
        assertEquals((double) SelfUpdate.ENGINE_VERSION, plugin.get("minEngineVersion"));
        assertEquals(Bytes.sha256Hex(Files.readAllBytes(third.resolve(id + "-0.0.2.jar"))), plugin.get("sha256"));

        Map<?, ?> rule = (Map<?, ?>) ((List<?>) m.get("rulesets")).get(0);
        assertEquals("0.0.1", rule.get("minPluginVersion"));
        assertEquals(BASE + "/rules-v4.json", rule.get("url"));

        String text = Files.readString(fourth.resolve("manifest.json"));
        assertEquals("0.0.6", SelfUpdate.parseLatest(text, null)[0]);
        assertTrue(Updates.timeOf(m).isAfter(Updates.timeOf(manifest(third))), "clients refuse an older one");
        assertTrue(PatchChannel.parseManifest(text).get(0).any);
        assertTrue(ManifestSigner.verify(ManifestSigner.publicKeyOf(key), text.getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(fourth.resolve("manifest.json.sig"))));

        // What is published can be downloaded.
        Updates.Source source = Updates.source(dir.resolve("components"), "https://example.org/latest/manifest.json",
            java.util.Base64.getEncoder().encodeToString(ManifestSigner.publicKeyOf(key)));
        List<Path> releases = List.of(fourth, third, second, first);
        Updates.fetch(List.of(source), List.of(new Updates.Wanted(source, id, "0.0.1", dir.resolve("pending"))),
            new PatchChannel.Fetcher() {
                @Override public String fetch(String url) {
                    throw new UnsupportedOperationException();
                }

                @Override public byte[] fetchBytes(String url) throws Exception {
                    String name = url.substring(url.lastIndexOf('/') + 1);
                    for (Path release : releases) {
                        if (Files.exists(release.resolve(name))) {
                            return Files.readAllBytes(release.resolve(name));
                        }
                    }
                    throw new java.io.FileNotFoundException(url);
                }
            }, (name, state) -> { });
        assertTrue(Updates.jar(source, id).is(dir.resolve("pending").resolve(id + ".jar")));
        assertEquals("0.0.6", Updates.jar(source, null).version);
        assertEquals("0.0.1", Updates.rulesets(source).keySet().iterator().next().minPluginVersion);
        try (var files = Files.list(fourth)) {
            assertEquals(3, files.count(), "only the new files are uploaded");
        }
    }

    @Test
    void aVersionMustBeHigherThanTheReleasedOne() throws Exception {
        Path plugin = component(jar("0.0.10", TestComponentProvider.class), null);
        refused("not higher", () -> component(jar("0.0.10", TestComponentProvider.class), plugin));
        refused("not higher", () -> component(jar("0.0.9", TestComponentProvider.class), plugin));
        refused("needs x.y.z", () -> component(jar("0.0.11-SNAPSHOT", TestComponentProvider.class), plugin));

        Path rules = rules(ruleset(4), null, "", "");
        refused("not higher", () -> rules(ruleset(4), rules, "", ""));
        refused("not higher", () -> rules(ruleset(3), rules, "ab".repeat(32), ""));
    }

    @Test
    void theKeyMustBeThereAndBeTheSame() throws Exception {
        Path jar = jar("0.0.1", TestComponentProvider.class);
        refused("no signing key", () -> Publisher.component(jar, next(), null, BASE, " ", true));
        Path first = component(jar, null);
        refused("not signed with this key", () -> Publisher.component(jar("0.0.2", TestComponentProvider.class),
            next(), first, BASE, otherKey, true));
        Files.writeString(first.resolve("manifest.json"),
            Files.readString(first.resolve("manifest.json")).replace("0.0.1", "0.0.0"));
        refused("not signed with this key", () -> component(jar, first));
    }

    /** A client with a wrong address or key does not find any later version either. */
    @Test
    void theAddressAndTheKeyInTheJarMustBeThoseOfTheRelease() throws Exception {
        String base = "https://github.com/owner/repo/releases/download/v1";
        String url = "https://github.com/owner/repo/releases/latest/download/manifest.json";
        String publicKey = java.util.Base64.getEncoder().encodeToString(ManifestSigner.publicKeyOf(key));
        String other = java.util.Base64.getEncoder().encodeToString(ManifestSigner.publicKeyOf(otherKey));
        Publisher.component(engine(url, publicKey), next(), null, base, key, false);
        Publisher.component(engine("https://example.org/manifest.json", publicKey), next(), null, base, key, false);

        refused("not filled in", () -> Publisher.component(engine("", ""), next(), null, base, key, true));
        Path plugin = jar("0.0.1", TestComponentProvider.class);
        refused("--no-updates", () -> Publisher.component(plugin, next(), null, base, key, false));
        refused("the address is not", () -> Publisher.component(engine("", publicKey), next(), null, base, key, false));
        refused("the public key is not", () -> Publisher.component(engine(url, ""), next(), null, base, key, false));
        refused("does not belong", () -> Publisher.component(engine(url, other), next(), null, base, key, false));
        refused("does not belong", () -> Publisher.component(engine(url, "no key"), next(), null, base, key, false));
        refused("over https", () -> Publisher.component(engine(url.replace("https", "http"), publicKey), next(), null, base, key, false));
        Path first = next();
        Publisher.component(engine("https://example.org/manifest.json", publicKey), first, null, base, key, false);
        refused("still look there", () -> Publisher.component(jar("0.0.2", Publisher.class, settings(url, key)), next(), first,
            base, key, false));
        refused("--jar is missing", () -> Publisher.main("publishRule", List.of("a", dir.resolve("b").toString(),
            "--base-url=" + base), key));
        refused("is found at", () -> Publisher.component(engine(url.replace("repo", "old"), publicKey), next(), null, base, key, false));
    }

    @Test
    void mistakesAreRefused() throws Exception {
        Path broken = Files.writeString(dir.resolve("broken.json"), "{\"schemaVersion\":1,\"rulesetVersion\":5}");
        assertThrows(RuntimeException.class, () -> rules(broken, null, "", ""));
        refused("sha256", () -> rules(ruleset(5), null, "abc", ""));
        refused("x.y.z", () -> rules(ruleset(5), null, "", "2"));
        refused("https", () -> Publisher.ruleset(ruleset(5), next(), null, "http://example.org", key, "", ""));
        refused("not empty", () -> Publisher.ruleset(ruleset(5), dir, null, BASE, key, "", ""));
        refused("one plugin", () -> component(jar("0.0.1", Json.class), null));
        refused("unknown option", () -> Publisher.main("publishRule", List.of("a", "b", "--min-engine=2")));
    }

    @Test
    void onlyTheNewestTenRulesetsAreKept() throws Exception {
        Path current = null;
        for (int version = 1; version <= 11; version++) {
            current = rules(ruleset(version), current, version == 11 ? "AB".repeat(32) : "", "");
        }
        List<PatchChannel.Entry> entries =
            PatchChannel.parseManifest(Files.readString(current.resolve("manifest.json")));
        assertEquals(10, entries.size());
        assertEquals(2, entries.get(0).rulesetVersion);
        assertFalse(entries.get(9).any);
        assertEquals("ab".repeat(32), entries.get(9).bundleSha256);
    }

    // ----------------------------------------------------------------

    private Path component(Path jar, Path current) throws Exception {
        Path out = next();
        Publisher.component(jar, out, current, BASE, key, true);
        return out;
    }

    private Path rules(Path file, Path current, String fingerprint, String minPlugin) throws Exception {
        Path out = next();
        Publisher.ruleset(file, out, current, BASE, key, fingerprint, minPlugin);
        return out;
    }

    private static void refused(String reason, Executable release) {
        Exception e = assertThrows(Exception.class, release);
        assertTrue(String.valueOf(e.getMessage()).contains(reason), e.toString());
    }

    private Path next() {
        return dir.resolve("release" + folders++);
    }

    private static Map<String, Object> manifest(Path release) throws Exception {
        return Json.object(Files.readString(release.resolve("manifest.json")));
    }

    private Path ruleset(int version) throws Exception {
        return Files.writeString(dir.resolve("rules.json"),
            "{\"schemaVersion\":1,\"rulesetVersion\":" + version + ",\"rules\":[]}");
    }

    private Path engine(String url, String publicKey) throws Exception {
        return jar("0.0.1", Publisher.class, "channel.url=" + url + "\nchannel.signingKey=" + publicKey);
    }

    private static String settings(String url, String privateKey) throws Exception {
        return "channel.url=" + url + "\nchannel.signingKey="
            + java.util.Base64.getEncoder().encodeToString(ManifestSigner.publicKeyOf(privateKey));
    }

    private Path jar(String version, Class<?> content) throws Exception {
        return jar(version, content, "");
    }

    private Path jar(String version, Class<?> content, String settings) throws Exception {
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        Path jar = dir.resolve("built-" + version + ".jar");
        String name = content.getName().replace('.', '/') + ".class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), mf);
             InputStream in = content.getResourceAsStream("/" + name)) {
            out.putNextEntry(new JarEntry(name));
            in.transferTo(out);
            out.putNextEntry(new JarEntry("launcher-patcher.properties"));
            out.write(settings.getBytes(StandardCharsets.UTF_8));
            if (ComponentProvider.class.isAssignableFrom(content)) {
                out.putNextEntry(new JarEntry("META-INF/services/" + ComponentProvider.class.getName()));
                out.write(content.getName().getBytes(StandardCharsets.UTF_8));
            }
        }
        return jar;
    }
}
