package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import better.jagexlauncher.launcher.core.channel.ManifestSigner;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SigningKey;
import better.jagexlauncher.launcher.core.channel.Updates;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The state of each row of the update screen, which the page shows as an icon. */
class UpdateScreenTest {

    private static final String ONE = "https://one.example/manifest.json";
    private static final String ENGINE = "https://engine.example/manifest.json";
    private static String privateKey;
    private static String publicKey;

    @TempDir
    Path folder;
    private final Map<String, byte[]> server = new ConcurrentHashMap<>();
    private UpdateScreen screen;

    @BeforeAll
    static void keys(@TempDir Path keys) throws Exception {
        SigningKey.create(keys.resolve("a"));
        privateKey = Files.readString(keys.resolve("a/signing-key.private")).trim();
        publicKey = Files.readString(keys.resolve("a/signing-key.public")).trim();
    }

    @BeforeEach
    void rows() {
        screen = new UpdateScreen(folder, 0).versions(versions());
        screen.show("Looking");
    }

    /** Plugin "one" and the engine have an address, and plugin "none" has not. */
    private static Map<String, Object> versions() {
        Map<String, Object> versions = new LinkedHashMap<>();
        List<Object> plugins = new ArrayList<>();
        for (String id : List.of("one", "none")) {
            plugins.add(new LinkedHashMap<>(Map.of("id", id, "name", id, "version", "1.0.0", "next", "", "state", "")));
        }
        versions.put("plugins", plugins);
        versions.put("engine", new LinkedHashMap<>(Map.of("version", "1.0.0", "next", "")));
        return versions;
    }

    @Test
    void upToDate() throws Exception {
        release(ONE, "\"components\":{\"one\":" + jar("https://one.example/one.jar", "1.0.0", "1.0.0") + "}");
        release(ENGINE, "\"rulesets\":[]");
        fetch(url -> { });
        assertEquals("one=ok none= engine=ok", states());
    }

    @Test
    void newerVersion() throws Exception {
        release(ONE, "\"components\":{\"one\":" + jar("https://one.example/one.jar", "2.0.0", "2.0.0") + "}");
        release(ENGINE, "\"patcher\":{\"latest\":" + jar("https://engine.example/engine.jar", "2.0.0", "2.0.0") + "}");
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        fetch(url -> seen.add(url + " " + states()));
        assertEquals("one=ok none= engine=ok", states());
        assertTrue(seen.stream().filter(s -> s.startsWith(ONE)).allMatch(s -> s.contains("one=checking none=")), seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("https://one.example/one.jar") && s.contains("one=downloading none=")),
            seen.toString());
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("https://engine.example/engine.jar") && s.contains("engine=downloading")),
            seen.toString());

        seen.clear();
        fetch(url -> seen.add(url + " " + states()));
        assertEquals("one=ok none= engine=ok", states());
        assertTrue(seen.stream().noneMatch(s -> s.contains("downloading")), "it is here already: " + seen);
    }

    @Test
    void notReachable() throws Exception {
        release(ENGINE, "\"rulesets\":[]");
        fetch(url -> { });
        assertEquals("one=failed none= engine=ok", states());
    }

    @Test
    void refused() throws Exception {
        String url = "https://one.example/one.jar";
        release(ONE, "\"components\":{\"one\":" + jar(url, "2.0.0", "2.0.0") + "}");
        server.put(url, new byte[] {1});
        release(ENGINE, "\"patcher\":{\"latest\":" + jar("https://engine.example/engine.jar", "2.0.0", "1.9.0") + "}");
        fetch(asked -> { });
        assertEquals("one=failed none= engine=failed", states(), "a wrong checksum, and another version than it says");

        release(ONE, "\"components\":{\"one\":{\"version\":\"2.0.0\"}}");
        server.put(ENGINE + ".sig", new byte[64]);
        fetch(asked -> { });
        assertEquals("one=failed none= engine=failed", states(), "an entry that is not complete, and no valid signature");
    }

    /** The rulesets are of the same source, so one that does not come is a download that failed. */
    @Test
    void aRulesetThatDoesNotCome() throws Exception {
        release(ONE, "\"rulesets\":[{\"rulesetVersion\":2,\"fingerprint\":{\"any\":true},\"url\":\"https://one.example/r.json\","
            + "\"sha256\":\"" + "0".repeat(64) + "\"}]");
        release(ENGINE, "\"rulesets\":[]");
        fetch(url -> { });
        assertEquals("one=failed none= engine=ok", states());
    }

    @Test
    void takesTooLong() throws Exception {
        String url = "https://one.example/one.jar";
        release(ONE, "\"components\":{\"one\":" + jar(url, "2.0.0", "2.0.0") + "}");
        release(ENGINE, "\"rulesets\":[]");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        CompletableFuture<Void> fetch = CompletableFuture.runAsync(() -> fetch(asked -> {
            if (asked.equals(url)) {
                started.countDown();
                goOn.await(20, TimeUnit.SECONDS);
            }
        }));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        screen.settle().launcherState(UpdateScreen.DOWNLOADING).show("Downloading the new launcher...");
        assertTrue(states().startsWith("one=failed none= engine="), states());
        goOn.countDown();
        fetch.get(20, TimeUnit.SECONDS);
        assertTrue(states().startsWith("one=failed none= engine="), "what comes later changes nothing: " + states());
        assertEquals("downloading", read().get("launcherState"));
    }

    /** The program was stopped, so the next one ends what it was doing. */
    @Test
    void theNextProgramEndsWhatIsOver() throws Exception {
        screen.state("one", UpdateScreen.DOWNLOADING);
        screen.state(null, UpdateScreen.CHECKING);
        new UpdateScreen(folder, 0).settle().launcherState(UpdateScreen.OK).show("Adding");
        assertEquals("one=failed none= engine=failed", states());
        new UpdateScreen(folder, 0).versions(versions()).show("Adding");
        assertEquals("one=failed none= engine=failed", states(), "the versions leave the state as it is");
        new UpdateScreen(folder, 0).startOver().versions(versions()).show("Looking");
        assertEquals("one= none= engine=", states(), "the next update starts without");
        assertFalse(read().containsKey("launcherState"));
    }

    @Test
    void worksWithTheNewLauncherOrNot() throws Exception {
        screen.results(List.of("none"), "3", true).show("Restarting");
        assertEquals("one=ok none=failed engine=ok", states());
        screen.results(List.of(), "3", false).show("Restarting");
        assertEquals("one=ok none=ok engine=failed", states());
    }

    @Test
    void readsTheFileOfAnOlderEngine() throws Exception {
        for (String file : List.of("{\"plugins\":[{\"id\":\"one\"}],\"engine\":{\"version\":\"1\"}}", "{\"plugins\":[1,null],\"engine\":2}",
                "{\"plugins\":[{\"id\"", "[]", "")) {
            Files.writeString(folder.resolve(UpdateScreen.FILE), file);
            UpdateScreen other = new UpdateScreen(folder, 0).settle();
            other.state("one", UpdateScreen.OK);
            other.results(List.of(), "3", true).versions(versions()).show("Adding");
            assertTrue(states().endsWith(file.contains("version") ? "engine=ok" : "engine="), file + ": " + states());
        }
    }

    /** Otherwise nobody can see it. Rows do not wait for each other. */
    @Test
    void everythingStaysForAMoment() throws Exception {
        screen = new UpdateScreen(folder, 300).versions(versions());
        long start = System.nanoTime();
        screen.show("Looking");
        screen.state("one", UpdateScreen.CHECKING);
        screen.state("none", UpdateScreen.CHECKING);
        screen.state(null, UpdateScreen.CHECKING);
        assertTrue(millisSince(start) < 290, "the first of everything is there at once");
        screen.state("one", UpdateScreen.OK);
        assertTrue(millisSince(start) >= 299);
        screen.show("Downloading");
        assertTrue(millisSince(start) >= 598);
        screen.stayFor(500);
        assertTrue(millisSince(start) >= 1097);
        assertEquals("one=ok none=checking engine=checking", states());
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** The page reads the file while several downloads write it. */
    @Test
    void isAlwaysAWholeFile() throws Exception {
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (String id : new String[] {"one", "none", null}) {
            writers.add(CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 100; i++) {
                    screen.state(id, UpdateScreen.CHECKING);
                    screen.state(id, UpdateScreen.OK);
                }
            }));
        }
        CompletableFuture<Void> all = CompletableFuture.allOf(writers.toArray(new CompletableFuture<?>[0]));
        while (!all.isDone()) {
            String text;
            try {
                text = Files.readString(folder.resolve(UpdateScreen.FILE));
            } catch (IOException e) {
                continue; // Windows can refuse it at the moment that it is replaced.
            }
            assertEquals("Looking", Json.object(text).get("step"));
        }
        all.get();
        assertEquals("one=ok none=ok engine=ok", states());
        assertFalse(Files.exists(folder.resolve(UpdateScreen.PART)));
    }

    // ---------------------------------------------------------------- tools

    private interface Asked {
        void url(String url) throws Exception;
    }

    private void fetch(Asked asked) {
        Updates.Source one = Updates.source(folder, ONE, publicKey);
        Updates.Source engine = Updates.source(folder, ENGINE, publicKey);
        Path pending = folder.resolve("pending");
        Updates.fetch(List.of(one, engine), List.of(new Updates.Wanted(one, "one", "1.0.0", pending),
            new Updates.Wanted(engine, null, "1.0.0", pending)), new PatchChannel.Fetcher() {
                @Override public String fetch(String url) {
                    throw new UnsupportedOperationException();
                }

                @Override public byte[] fetchBytes(String url) throws Exception {
                    asked.url(url);
                    if (!server.containsKey(url)) {
                        throw new IOException("not reachable");
                    }
                    return server.get(url);
                }
            }, screen::state);
    }

    private void release(String url, String content) throws Exception {
        byte[] text = ("{\"schemaVersion\":1,\"address\":\"" + url + "\"," + (content.contains("rulesets") ? "" : "\"rulesets\":[],") + content + "}")
            .getBytes(StandardCharsets.UTF_8);
        server.put(url, text);
        server.put(ManifestSigner.sigUrl(url), ManifestSigner.sign(privateKey, text));
    }

    /** Puts a jar with version {@code real} at {@code url}, and returns what a manifest says about it. */
    private String jar(String url, String version, String real) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, real);
        ByteArrayOutputStream jar = new ByteArrayOutputStream();
        new JarOutputStream(jar, manifest).close();
        server.put(url, jar.toByteArray());
        return "{\"version\":\"" + version + "\",\"url\":\"" + url + "\",\"sha256\":\"" + Bytes.sha256Hex(jar.toByteArray()) + "\"}";
    }

    private Map<String, Object> read() throws IOException {
        for (int i = 0; ; i++) {
            try {
                return Json.object(Files.readString(folder.resolve(UpdateScreen.FILE)));
            } catch (IOException e) {
                // Windows can refuse it at the moment that another thread replaces it.
                if (i == 1000) {
                    throw e;
                }
                Thread.onSpinWait();
            }
        }
    }

    private String states() throws IOException {
        Map<String, Object> shown = read();
        List<String> out = new ArrayList<>();
        for (Object plugin : (List<?>) shown.get("plugins")) {
            out.add(((Map<?, ?>) plugin).get("id") + "=" + ((Map<?, ?>) plugin).get("state"));
        }
        out.add("engine=" + ((Map<?, ?>) shown.get("engine")).get("state"));
        return String.join(" ", out);
    }
}
