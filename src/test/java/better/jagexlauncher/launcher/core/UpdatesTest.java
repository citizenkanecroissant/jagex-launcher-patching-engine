package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import better.jagexlauncher.launcher.core.channel.ManifestSigner;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SigningKey;
import better.jagexlauncher.launcher.core.channel.Updates;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which manifests are accepted, and in which order their rulesets are tried. */
class UpdatesTest {

    private static final String URL = "https://github.com/owner/repo/releases/latest/download/manifest.json";
    private static final String PAGE = "ab".repeat(32);
    private static String privateKey;
    private static String publicKey;

    @TempDir
    Path folder;
    private final Map<String, byte[]> server = new HashMap<>();

    @BeforeAll
    static void key(@TempDir Path keys) throws Exception {
        SigningKey.create(keys);
        privateKey = Files.readString(keys.resolve(SigningKey.PRIVATE));
        publicKey = Files.readString(keys.resolve(SigningKey.PUBLIC));
    }

    @Test
    void anOlderManifestIsRefused() throws Exception {
        assertTrue(fetch("2026-01-02T00:00:00Z", URL, ruleset(2, null)));
        assertTrue(fetch("2026-01-02T00:00:00Z", URL, ruleset(2, null)), "the same one again");
        assertFalse(fetch("2026-01-01T00:00:00Z", URL, ruleset(1, null)));
        assertEquals(List.of(2), versions());
        assertFalse(fetch("", URL, ruleset(1, null)), "without a time");
        assertTrue(fetch("2026-01-03T00:00:00Z", URL, ruleset(3, null)));
        assertEquals(List.of(3), versions());
    }

    @Test
    void theManifestOfAnotherAddressIsRefused() throws Exception {
        assertFalse(fetch("2026-01-02T00:00:00Z", URL.replace("repo", "other"), ruleset(2, null)));
        assertFalse(fetch("2026-01-02T00:00:00Z", "", ruleset(2, null)));
        assertEquals(List.of(), versions());
        assertTrue(fetch("2026-01-02T00:00:00Z", URL.replace("owner", "Owner"), ruleset(2, null)), "GitHub ignores case");
    }

    @Test
    void theNewestRulesetComesFirst() throws Exception {
        assertTrue(fetch("2026-01-02T00:00:00Z", URL, ruleset(3, PAGE), ruleset(5, null), ruleset(4, PAGE),
            ruleset(6, "cd".repeat(32)), ruleset(1, null)));
        assertEquals(List.of("5", "4 exact", "3 exact", "1 own"), order());
        assertTrue(fetch("2026-01-02T00:00:01Z", URL, ruleset(5, null), ruleset(5, PAGE)));
        assertEquals(List.of("5 exact", "5", "1 own"), order());
    }

    // ----------------------------------------------------------------

    private Updates.Source source() {
        return Updates.source(folder, URL, publicKey);
    }

    private boolean fetch(String time, String address, String... rulesets) throws Exception {
        byte[] text = ("{\"schemaVersion\":1,\"generatedUtc\":\"" + time + "\",\"address\":\"" + address + "\",\"rulesets\":["
            + String.join(",", rulesets) + "]}").getBytes(StandardCharsets.UTF_8);
        server.put(URL, text);
        server.put(ManifestSigner.sigUrl(URL), ManifestSigner.sign(privateKey, text));
        return Updates.fetch(List.of(source()), List.of(), new PatchChannel.Fetcher() {
            @Override public String fetch(String url) {
                throw new UnsupportedOperationException();
            }

            @Override public byte[] fetchBytes(String url) throws Exception {
                if (!server.containsKey(url)) {
                    throw new IOException("not there: " + url);
                }
                return server.get(url);
            }
        }, (id, state) -> { });
    }

    /** A released ruleset, for the launcher with this {@code page} or for every launcher. */
    private String ruleset(int version, String page) {
        String text = text(version, page != null ? " exact" : "");
        String url = "https://x/" + version + (page != null ? "-exact" : "");
        server.put(url, text.getBytes(StandardCharsets.UTF_8));
        return "{\"rulesetVersion\":" + version + ",\"fingerprint\":{" + (page == null ? "\"any\":true"
            : "\"bundleSha256\":\"" + page + "\"") + "},\"url\":\"" + url + "\",\"sha256\":\""
            + Bytes.sha256Hex(text.getBytes(StandardCharsets.UTF_8)) + "\"}";
    }

    private static String text(int version, String comment) {
        return "{\"schemaVersion\":1,\"rulesetVersion\":" + version + ",\"comment\":\"" + version + comment + "\",\"rules\":[]}";
    }

    private List<Integer> versions() {
        return Updates.rulesets(source()).keySet().stream().map(e -> e.rulesetVersion).collect(Collectors.toList());
    }

    private List<String> order() {
        ComponentProvider plugin = new ComponentProvider() {
            @Override public String id() {
                return "one";
            }

            @Override public String label() {
                return "One";
            }

            @Override public String rulesetJson() {
                return text(1, " own");
            }

            @Override public String updateUrl() {
                return URL;
            }

            @Override public String updateKey() {
                return publicKey;
            }
        };
        return new Rulesets(folder).of(plugin, PAGE, "1.0.0").stream()
            .map(r -> String.valueOf(Json.object(r.text).get("comment"))).collect(Collectors.toList());
    }
}
