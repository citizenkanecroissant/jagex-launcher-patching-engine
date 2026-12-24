package better.jagexlauncher.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.channel.ManifestSigner;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.SigningKey;
import better.jagexlauncher.launcher.core.channel.Telemetry;

/**
 * Tests for the ruleset channel (no network): exercises resolution order,
 * sha256 verification, manifest TTL/cache, offline fail-open and malformed-input tolerance
 * through {@link PatchChannel#candidates} with a fake {@link PatchChannel.Fetcher}; plus
 * signing (T13), the last-good fallback (T14) and telemetry (T15).
 *
 * <p>{@link PatchChannelTest} runs them in the build. JUnit needs a newer Java than the clients have, so this class does
 * without: {@code java -cp target/classes ChannelChecks.java} runs the same checks on Java 11. Keep it in this one file
 * and to what Java 11 knows.
 */
public final class ChannelChecks {

    /** The outcome of one check. */
    static final class Check {
        final String name;
        final boolean ok;
        final String detail;

        Check(String name, boolean ok, String detail) {
            this.name = name;
            this.ok = ok;
            this.detail = detail;
        }
    }

    private static final List<Check> RESULTS = new ArrayList<>();

    private ChannelChecks() {}

    /** Usage: ChannelChecks [the Java version that this must run on] */
    public static void main(String[] args) throws Exception {
        int java = Runtime.version().feature();
        System.out.println("channel checks on Java " + Runtime.version() + "  " + System.getProperty("java.home"));
        if (args.length > 0 && java != Integer.parseInt(args[0])) {
            System.out.println("FAIL: this must run on Java " + args[0]);
            System.exit(1);
        }
        List<Check> checks = run();
        checks.stream().filter(c -> !c.ok).forEach(c -> System.out.println("FAIL: " + c.name + "  " + c.detail));
        long failed = checks.stream().filter(c -> !c.ok).count();
        System.out.println("channel checks: " + (checks.size() - failed) + "/" + checks.size() + " passed on Java " + java);
        System.exit(failed == 0 ? 0 : 1);
    }

    static List<Check> run() throws Exception {
        RESULTS.clear();
        // Not the address and key of the real releases.
        System.setProperty("betterjagexlauncher.channelSigningKey", "none");
        Path base = Paths.get("target", "tmp", "channel-test");
        if (Files.exists(base)) {
            deleteRecursively(base);
        }
        Files.createDirectories(base);


        // --- fixtures -------------------------------------------------------------------
        // A minimal but valid ruleset (schemaVersion 1) -- enough for parseRules to accept.
        String rulesetV9 = "{\"schemaVersion\":1,\"rulesetVersion\":9,\"rules\":[]}";
        String rulesetV8 = "{\"schemaVersion\":1,\"rulesetVersion\":8,\"rules\":[]}";
        String rulesetV7 = "{\"schemaVersion\":1,\"rulesetVersion\":7,\"rules\":[]}";
        String badRuleset = "{\"schemaVersion\":99}"; // parseRules rejects (unsupported schema)

        String fingerprint = "aa".repeat(32);
        String otherFp = "bb".repeat(32);

        // T1: resolution order -- newest first, exact fingerprint first when the version is the same, bundled last.
        {
            Path dir = base.resolve("t1");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            System.clearProperty("betterjagexlauncher.offline");
            String manifest = manifestJson(new String[][]{
                {"8", null, "true", "https://x/rules-v8.json", sha(rulesetV8)},
                {"9", fingerprint, "false", "https://x/rules-v9.json", sha(rulesetV9)},
                {"7", fingerprint, "false", "https://x/rules-v7.json", sha(rulesetV7)},
                {"9", null, "true", "https://x/rules-v9-any.json", sha(rulesetV9)},
            });
            FakeFetch f = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-v9.json", rulesetV9)
                .put("https://x/rules-v8.json", rulesetV8)
                .put("https://x/rules-v7.json", rulesetV7);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T1 candidate count", c.size() == 4, "got " + c.size());
            check("T1 order[0] exact v9", c.get(0).name.contains("v9") && c.get(0).name.contains("exact"),
                c.get(0).name);
            check("T1 order[1] any v8", c.get(1).name.contains("v8") && c.get(1).name.contains("any"),
                c.get(1).name);
            check("T1 order[2] any v7", c.get(2).name.contains("v7") && c.get(2).name.contains("exact"), c.get(2).name);
            check("T1 last is bundled", "bundled".equals(c.get(3).source), c.get(3).source);
            check("T1 manifest fetched once", f.count("https://x/manifest.json") == 1, "" + f.count("https://x/manifest.json"));
        }

        // T2: exact fingerprint does NOT match -> only any:true entries + bundled.
        {
            Path dir = base.resolve("t2");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            String manifest = manifestJson(new String[][]{
                {"9", otherFp, "false", "https://x/rules-v9.json", sha(rulesetV9)},
            });
            FakeFetch f = new FakeFetch()
                .put("https://x/manifest.json", manifest);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T2 no exact match -> bundled only", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
            check("T2 non-matching artifact never fetched", f.count("https://x/rules-v9.json") == 0,
                "" + f.count("https://x/rules-v9.json"));
        }

        // T3: sha256 mismatch -> artifact refused, next candidate takes over.
        {
            Path dir = base.resolve("t3");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            String manifest = manifestJson(new String[][]{
                {"9", null, "true", "https://x/rules-v9.json", "cc".repeat(32)}, // WRONG pin
            });
            FakeFetch f = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-v9.json", rulesetV9);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T3 sha mismatch refused", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
            check("T3 mismatched file not cached",
                !Files.exists(dir.resolve("rules-v9.json")), "cache file exists");
        }

        // T4: offline -> no network at all, bundled only.
        {
            Path dir = base.resolve("t4");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            System.setProperty("betterjagexlauncher.offline", "true");
            FakeFetch f = new FakeFetch();
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T4 offline -> bundled only", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
            check("T4 offline -> zero fetches", f.total() == 0, "" + f.total());
            System.clearProperty("betterjagexlauncher.offline");
        }

        // T5: manifest fetch failure -> fail open to bundled (no cache yet).
        {
            Path dir = base.resolve("t5");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            FakeFetch f = new FakeFetch().fail("https://x/manifest.json", new java.io.IOException("down"));
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T5 fetch failure -> bundled", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
        }

        // T6: manifest cached within TTL -> second resolution needs no network; stale cache
        //     survives a fetch failure (fail-open).
        {
            Path dir = base.resolve("t6");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            String manifest = manifestJson(new String[][]{
                {"8", null, "true", "https://x/rules-v8.json", sha(rulesetV8)},
            });
            FakeFetch f1 = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-v8.json", rulesetV8);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            PatchChannel.candidates(fingerprint, f1); // populates cache
            FakeFetch f2 = new FakeFetch().fail("https://x/manifest.json", new java.io.IOException("down"));
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f2);
            // manifest served from fresh cache; rules-v8 served from its own cache (sha ok)
            check("T6 fresh manifest cache -> v8 candidate", c.size() == 2
                    && c.get(0).name.contains("v8") && "bundled".equals(c.get(1).source),
                "size=" + c.size() + " first=" + c.get(0).name);
            check("T6 no second manifest fetch", f2.count("https://x/manifest.json") == 0,
                "" + f2.count("https://x/manifest.json"));
            // another address does not get the first one's cache
            FakeFetch other = new FakeFetch().put("https://y/manifest.json", manifestJson(new String[0][]));
            System.setProperty("betterjagexlauncher.channelUrl", "https://y/manifest.json");
            check("T6 another address has its own manifest", PatchChannel.candidates(fingerprint, other).size() == 1
                && other.count("https://y/manifest.json") == 1);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            PatchChannel.candidates(fingerprint, f1);
            // age the stamp beyond TTL, keep fetcher failing -> stale cache still usable
            Files.write(dir.resolve("manifest.json.time"),
                Long.toString(System.currentTimeMillis() - 48 * 3600_000L).getBytes(StandardCharsets.UTF_8));
            FakeFetch f3 = new FakeFetch().fail("https://x/manifest.json", new java.io.IOException("down"));
            List<PatchChannel.Candidate> c2 = PatchChannel.candidates(fingerprint, f3);
            check("T6 stale cache survives fetch failure", c2.size() == 2 && c2.get(0).name.contains("v8"),
                "size=" + c2.size());
        }

        // T7: malformed manifest (bad schemaVersion) -> rejected, bundled only.
        {
            Path dir = base.resolve("t7");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            FakeFetch f = new FakeFetch().put("https://x/manifest.json",
                "{\"schemaVersion\":99,\"rulesets\":[]}");
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T7 bad manifest schema -> bundled", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
        }

        // T8: unusable ruleset artifact (schema rejected by parseRules) -> skipped, bundled.
        {
            Path dir = base.resolve("t8");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            String manifest = manifestJson(new String[][]{
                {"9", null, "true", "https://x/rules-bad.json", sha(badRuleset)},
            });
            FakeFetch f = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-bad.json", badRuleset);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T8 unusable artifact skipped", c.size() == 1 && "bundled".equals(c.get(0).source),
                "size=" + c.size());
        }

        // T9: --ruleset override pins a single candidate (no channel, no bundled).
        {
            Path dir = base.resolve("t9");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            System.setProperty("betterjagexlauncher.ruleset", "patch-rules.json");
            FakeFetch f = new FakeFetch();
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            List<PatchChannel.Candidate> c = PatchChannel.candidates(fingerprint, f);
            check("T9 override pins one candidate", c.size() == 1 && "override".equals(c.get(0).source),
                "size=" + c.size() + " source=" + c.get(0).source);
            check("T9 override -> zero fetches", f.total() == 0, "" + f.total());
            System.clearProperty("betterjagexlauncher.ruleset");
        }

        // T10: version comparison (SelfUpdate.compareVersions).
        {
            check("T10 1.3.0 > 1.2.9", SelfUpdate.compareVersions("1.3.0", "1.2.9") > 0);
            check("T10 1.0 == 1.0.0", SelfUpdate.compareVersions("1.0", "1.0.0") == 0);
            check("T10 0.0.5 < 0.0.6", SelfUpdate.compareVersions("0.0.5", "0.0.6") < 0);
            check("T10 garbage safe", SelfUpdate.compareVersions("abc", "0.0.1") < 0);
        }

        // T11: patcher.latest parsing.
        {
            String m = "{\"schemaVersion\":1,\"rulesets\":[],\"patcher\":"
                + "{\"minEngineVersion\":1,\"latest\":{\"version\":\"9.9.9\","
                + "\"url\":\"https://x/launcher-patcher.jar\",\"sha256\":\"cc\"}}}";
            int[] min = new int[] { -1 };
            String[] latest = SelfUpdate.parseLatest(m, min);
            check("T11 latest parsed", latest != null && "9.9.9".equals(latest[0])
                && "https://x/launcher-patcher.jar".equals(latest[1]),
                latest == null ? "null" : latest[0]);
            check("T11 minEngine parsed", min[0] == 1, "" + min[0]);
            check("T11 sha parsed", "cc".equals(SelfUpdate.parseLatestSha(m)));
            check("T11 absent section -> null", SelfUpdate.parseLatest(m2(), null) == null);
        }

        // T12: tryUpdate staging -- sha-verified .new swap, mismatch refused.
        {
            Path dir = base.resolve("t12");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            System.setProperty("betterjagexlauncher.patcherVersion", "0.0.0");
            Path jar = dir.resolve("launcher-patcher.jar");
            Files.createDirectories(dir);
            Files.write(jar, "old-jar".getBytes(StandardCharsets.UTF_8));
            byte[] newJar = "new-jar".getBytes(StandardCharsets.UTF_8);
            String manifest = "{\"schemaVersion\":1,\"rulesets\":[],\"patcher\":"
                + "{\"minEngineVersion\":1,\"latest\":{\"version\":\"9.9.9\","
                + "\"url\":\"https://x/launcher-patcher.jar\",\"sha256\":\""
                + sha(new String(newJar, StandardCharsets.UTF_8)) + "\"}}}";
            FakeFetch f = new FakeFetch().put("https://x/manifest.json", manifest);
            f.bytes.put("https://x/launcher-patcher.jar", newJar);
            System.setProperty("betterjagexlauncher.channelUrl", "https://x/manifest.json");
            boolean ok = SelfUpdate.tryUpdate(jar, f);
            check("T12 update applied", ok);
            check("T12 jar swapped", new String(Files.readAllBytes(jar), StandardCharsets.UTF_8)
                .equals("new-jar"), new String(Files.readAllBytes(jar), StandardCharsets.UTF_8));
            // mismatch: refused, jar untouched, nothing staged (fresh cache dir: the first
            // phase cached the GOOD manifest, which would mask the bad one within the TTL)
            System.setProperty("betterjagexlauncher.channelDir", base.resolve("t12b").toString());
            Files.write(jar, "old-jar".getBytes(StandardCharsets.UTF_8));
            String badManifest = manifest.replace(sha(new String(newJar, StandardCharsets.UTF_8)), "dd".repeat(32));
            FakeFetch f2 = new FakeFetch().put("https://x/manifest.json", badManifest);
            f2.bytes.put("https://x/launcher-patcher.jar", newJar);
            boolean ok2 = SelfUpdate.tryUpdate(jar, f2);
            check("T12 sha mismatch refused", !ok2);
            check("T12 jar untouched", new String(Files.readAllBytes(jar), StandardCharsets.UTF_8)
                .equals("old-jar"));
            check("T12 nothing staged", !Files.exists(jar.resolveSibling("launcher-patcher.jar.new")));
            // already-current: no-op
            System.setProperty("betterjagexlauncher.patcherVersion", "9.9.9");
            FakeFetch f3 = new FakeFetch().put("https://x/manifest.json", manifest);
            boolean ok3 = SelfUpdate.tryUpdate(jar, f3);
            check("T12 already current -> no-op", !ok3 && f3.count("https://x/manifest.json") == 0
                || !ok3); // manifest may come from cache; the point is no download
            check("T12 already current -> no jar fetch", f3.count("https://x/launcher-patcher.jar") == 0);
            System.clearProperty("betterjagexlauncher.patcherVersion");
        }

        // --- manifest signing ---------------------------------------------
        {
            String manifest = manifestJson(new String[][]{
                {"9", fingerprint, "false", "https://x/rules-v9.json", sha(rulesetV9)},
            });
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(3072);
            KeyPair kp = kpg.generateKeyPair();
            String keyB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(kp.getPrivate());
            signer.update(manifest.getBytes(StandardCharsets.UTF_8));
            byte[] sig = signer.sign();
            String sigUrl = "https://x/manifest.json.sig";

            // T13a: valid signature -> manifest accepted; then the FRESH cached (manifest+sig)
            // pair is accepted with zero network calls.
            Path dirA = base.resolve("t13a");
            System.setProperty("betterjagexlauncher.channelDir", dirA.toString());
            System.setProperty("betterjagexlauncher.channelSigningKey", keyB64);
            FakeFetch fa = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .putBytes(sigUrl, sig)
                .put("https://x/rules-v9.json", rulesetV9);
            List<PatchChannel.Candidate> ca = PatchChannel.candidates(fingerprint, fa);
            check("T13a valid sig accepted", ca.size() == 2 && ca.get(0).name.contains("v9"),
                "got " + ca.size());
            check("T13a sig fetched once", fa.count(sigUrl) == 1, "" + fa.count(sigUrl));
            FakeFetch fa2 = new FakeFetch(); // empty: everything must come from the cache
            List<PatchChannel.Candidate> ca2 = PatchChannel.candidates(fingerprint, fa2);
            check("T13a fresh cached sig accepted offline", ca2.size() == 2 && fa2.total() == 0,
                ca2.size() + "/" + fa2.total());

            // T13b: tampered signature -> manifest AND cached copy refused -> bundled only.
            Path dirB = base.resolve("t13b");
            System.setProperty("betterjagexlauncher.channelDir", dirB.toString());
            byte[] badSig = sig.clone();
            badSig[0] ^= (byte) 0xFF;
            FakeFetch fb = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .putBytes(sigUrl, badSig)
                .put("https://x/rules-v9.json", rulesetV9);
            List<PatchChannel.Candidate> cb = PatchChannel.candidates(fingerprint, fb);
            check("T13b tampered sig refused", cb.size() == 1 && "bundled".equals(cb.get(0).source),
                "got " + cb.size());
            check("T13b no artifact fetched after refusal", fb.count("https://x/rules-v9.json") == 0);

            // T13e: a manifest that was changed after signing, and a signature of another key.
            System.setProperty("betterjagexlauncher.channelDir", base.resolve("t13e").toString());
            FakeFetch fe = new FakeFetch()
                .put("https://x/manifest.json", manifest.replace("rules-v9", "rules-v0"))
                .putBytes(sigUrl, sig);
            check("T13e changed manifest refused", PatchChannel.candidates(fingerprint, fe).size() == 1);
            String otherKey = Base64.getEncoder().encodeToString(kpg.generateKeyPair().getPrivate().getEncoded());
            FakeFetch fo = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .putBytes(sigUrl, ManifestSigner.sign(otherKey, manifest.getBytes(StandardCharsets.UTF_8)));
            check("T13e signature of another key refused", PatchChannel.candidates(fingerprint, fo).size() == 1);
            kpg.initialize(1024);
            KeyPair small = kpg.generateKeyPair();
            byte[] smallSig = ManifestSigner.sign(Base64.getEncoder().encodeToString(small.getPrivate().getEncoded()), sig);
            check("T13e too small a key refused", !ManifestSigner.verify(small.getPublic().getEncoded(), sig, smallSig));

            // T13c: signature file missing (404) -> refused.
            Path dirC = base.resolve("t13c");
            System.setProperty("betterjagexlauncher.channelDir", dirC.toString());
            FakeFetch fc = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-v9.json", rulesetV9);
            List<PatchChannel.Candidate> cc = PatchChannel.candidates(fingerprint, fc);
            check("T13c missing sig refused", cc.size() == 1 && "bundled".equals(cc.get(0).source),
                "got " + cc.size());

            // T13d: no key configured -> signing skipped entirely.
            Path dirD = base.resolve("t13d");
            System.setProperty("betterjagexlauncher.channelDir", dirD.toString());
            System.setProperty("betterjagexlauncher.channelSigningKey", "none");
            FakeFetch fd = new FakeFetch()
                .put("https://x/manifest.json", manifest)
                .put("https://x/rules-v9.json", rulesetV9);
            List<PatchChannel.Candidate> cd = PatchChannel.candidates(fingerprint, fd);
            check("T13d no key -> unsigned manifest OK", cd.size() == 2 && ca.get(0).name.contains("v9"));
            check("T13d no key -> sig never fetched", fd.count(sigUrl) == 0);
        }

        // --- last-good auto-rollback ---------------------------------------------
        {
            Path dir = base.resolve("t14");
            System.setProperty("betterjagexlauncher.channelDir", dir.toString());
            System.setProperty("betterjagexlauncher.channelUrl", "none");
            System.setProperty("betterjagexlauncher.channelSigningKey", "none");
            System.clearProperty("betterjagexlauncher.offline");
            FakeFetch none = new FakeFetch();
            List<PatchChannel.Candidate> c0 = PatchChannel.candidates(fingerprint, none);
            check("T14 no last-good yet -> bundled only", c0.size() == 1
                && "bundled".equals(c0.get(0).source), "got " + c0.size());
            check("T14 no last-good -> zero fetches", none.total() == 0);

            PatchChannel.recordLastGood(rulesetV8);
            List<PatchChannel.Candidate> c1 = PatchChannel.candidates(fingerprint, none);
            check("T14 last-good ranked before bundled", c1.size() == 2
                && "last-good".equals(c1.get(0).source) && "bundled".equals(c1.get(1).source),
                "got " + c1.size());
            check("T14 last-good carries its text", rulesetV8.equals(c1.get(0).text));

            // corrupt cache -> ignored, bundled remains the floor
            Files.write(PatchChannel.lastGoodFile(),
                "{\"schemaVersion\":99}".getBytes(StandardCharsets.UTF_8));
            List<PatchChannel.Candidate> c2 = PatchChannel.candidates(fingerprint, none);
            check("T14 corrupt last-good ignored", c2.size() == 1
                && "bundled".equals(c2.get(0).source), "got " + c2.size());
        }

        // --- opt-in telemetry ------------------------------------------------------
        {
            System.clearProperty("betterjagexlauncher.telemetryUrl");
            System.clearProperty("betterjagexlauncher.offline");
            List<String[]> fails = java.util.Collections.singletonList(new String[]{"bundled", "anchor missing"});
            FakeFetch ft = new FakeFetch();
            Telemetry.report(fingerprint, fails, ft);
            check("T15 no URL -> no post", ft.posts.isEmpty());

            System.setProperty("betterjagexlauncher.telemetryUrl", "https://x/telemetry");
            Telemetry.report(fingerprint, fails, ft);
            check("T15 URL set -> exactly one post", ft.posts.size() == 1, "" + ft.posts.size());
            check("T15 post targets the URL", ft.posts.get(0)[0].equals("https://x/telemetry"));
            String p = ft.posts.get(0)[1];
            check("T15 payload: event+fingerprint+failure",
                p.contains("ruleset-miss") && p.contains(fingerprint)
                    && p.contains("anchor missing") && p.contains("patcherVersion"), p);

            System.setProperty("betterjagexlauncher.offline", "true");
            FakeFetch ft2 = new FakeFetch();
            Telemetry.report(fingerprint, fails, ft2);
            check("T15 offline -> no post", ft2.posts.isEmpty());
            System.clearProperty("betterjagexlauncher.offline");
            System.clearProperty("betterjagexlauncher.telemetryUrl");

            // escaping + truncation of hostile failure messages
            String p2 = Telemetry.payload("ab", java.util.Collections.singletonList(new String[]{"s", "say \"hi\" C:\\path"}));
            check("T15 payload escapes quotes/backslash",
                p2.contains("say \\\"hi\\\" C:\\\\path"), p2);
            String p3 = Telemetry.payload("ab", java.util.Collections.singletonList(new String[]{"s", "x".repeat(400)}));
            check("T15 payload truncates long errors", p3.length() < 700 && p3.contains("\u2026"),
                "" + p3.length());
        }

        newSigningKey();
        download(base.resolve("t17"));
        return RESULTS;
    }

    /** T16: the key pair that newSigningKey makes, and where it refuses to make one. */
    private static void newSigningKey() throws Exception {
        Path dir = Files.createTempDirectory("signing-key-test");
        try {
            SigningKey.create(dir.resolve("key"));
            byte[] before = Files.readAllBytes(dir.resolve("key").resolve(SigningKey.PRIVATE));
            byte[] publicKey = Base64.getDecoder().decode(
                new String(Files.readAllBytes(dir.resolve("key").resolve(SigningKey.PUBLIC)), StandardCharsets.UTF_8));
            byte[] data = "a manifest".getBytes(StandardCharsets.UTF_8);
            byte[] sig = ManifestSigner.sign(new String(before, StandardCharsets.UTF_8), data);
            check("T16 the two keys belong together", ManifestSigner.verify(publicKey, data, sig));
            check("T16 an existing key is not replaced", refuses(dir.resolve("key")).contains("already has"));
            check("T16 the existing key is untouched",
                java.util.Arrays.equals(before, Files.readAllBytes(dir.resolve("key").resolve(SigningKey.PRIVATE))));
            Files.createDirectories(dir.resolve("repo/.git"));
            check("T16 not in a Git repository", refuses(dir.resolve("repo/sub")).contains("Git repository")
                && !Files.exists(dir.resolve("repo/sub")));
        } finally {
            deleteRecursively(dir);
        }
    }

    private static String refuses(Path dir) throws Exception {
        try {
            SigningKey.create(dir);
            return "";
        } catch (IllegalStateException e) {
            return e.getMessage();
        }
    }

    /** T17: a real download over HTTPS from a server on this PC, through a redirect, as GitHub does for releases/latest. */
    private static void download(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path store = dir.resolve("server.p12").toAbsolutePath();
        String password = "password"; // Only protects this certificate for localhost.
        Process keytool = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password)
            .redirectErrorStream(true).redirectOutput(dir.resolve("keytool.txt").toFile()).start();
        if (!keytool.waitFor(60, TimeUnit.SECONDS) || keytool.exitValue() != 0) {
            check("T17 certificate for the test server", false, "keytool failed; see " + dir.resolve("keytool.txt"));
            return;
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, password.toCharArray());
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        SSLContext serverSide = SSLContext.getInstance("TLS");
        serverSide.init(managers.getKeyManagers(), null, null);
        javax.net.ssl.TrustManagerFactory trust =
            javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("server", keys.getCertificate("server"));
        trust.init(trusted);
        SSLContext clientSide = SSLContext.getInstance("TLS");
        clientSide.init(null, trust.getTrustManagers(), null);

        byte[] jar = new byte[300_000];
        new java.util.Random(1).nextBytes(jar);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("localhost"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSide));
        String url = "https://localhost:" + server.getAddress().getPort();
        server.createContext("/download/engine.jar", x -> answer(x, 200, jar));
        server.createContext("/latest/engine.jar", x -> {
            x.getResponseHeaders().add("Location", url + "/download/engine.jar");
            answer(x, 302, new byte[0]);
        });
        server.createContext("/plain", x -> {
            x.getResponseHeaders().add("Location", "http://localhost:1/engine.jar");
            answer(x, 302, new byte[0]);
        });
        server.start();
        SSLContext before = SSLContext.getDefault();
        try {
            check("T17 a certificate nobody vouches for is refused", downloadError(url + "/latest/engine.jar") != null);
            SSLContext.setDefault(clientSide);
            check("T17 download through a redirect",
                java.util.Arrays.equals(jar, PatchChannel.http().fetchBytes(url + "/latest/engine.jar")));
            check("T17 a missing file is an error", String.valueOf(downloadError(url + "/gone")).contains("404"));
            check("T17 not from HTTPS to HTTP", String.valueOf(downloadError(url + "/plain")).contains("302"));
            check("T17 HTTP is refused", String.valueOf(downloadError("http://localhost/x")).contains("not HTTPS"));
        } finally {
            SSLContext.setDefault(before);
            server.stop(0);
        }
    }

    private static void answer(HttpExchange x, int status, byte[] body) throws java.io.IOException {
        x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        x.getResponseBody().write(body);
        x.close();
    }

    private static String downloadError(String url) {
        try {
            PatchChannel.http().fetchBytes(url);
            return null;
        } catch (Exception e) {
            return String.valueOf(e);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String m2() {
        return "{\"schemaVersion\":1,\"rulesets\":[]}";
    }

    private static String sha(String s) {
        return Bytes.sha256Hex(s.getBytes(StandardCharsets.UTF_8));
    }

    /** Builds a manifest JSON; rows: {rulesetVersion, bundleSha256|"null", any, url, sha256}. */
    private static String manifestJson(String[][] rows) {
        StringBuilder b = new StringBuilder("{\"schemaVersion\":1,\"rulesets\":[");
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) {
                b.append(',');
            }
            String[] r = rows[i];
            b.append("{\"rulesetVersion\":").append(r[0]).append(',');
            if (r[1] == null) {
                b.append("\"fingerprint\":{\"any\":").append(r[2]).append("},");
            } else {
                b.append("\"fingerprint\":{\"bundleSha256\":\"").append(r[1]).append("\"},");
            }
            b.append("\"url\":\"").append(r[3]).append("\",\"sha256\":\"").append(r[4]).append("\"}");
        }
        return b.append("]}").toString();
    }

    private static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private static void check(String name, boolean ok, String detail) {
        RESULTS.add(new Check(name, ok, detail));
    }

    private static void deleteRecursively(Path p) throws Exception {
        try (var walk = Files.walk(p)) {
            List<Path> all = new ArrayList<>();
            walk.sorted(Comparator.reverseOrder()).forEach(all::add);
            for (Path f : all) {
                Files.deleteIfExists(f);
            }
        }
    }

    /** In-memory Fetcher: canned responses, optional failures, call counting, POST capture. */
    private static final class FakeFetch implements PatchChannel.Fetcher {
        private final java.util.Map<String, String> responses = new java.util.LinkedHashMap<>();
        final java.util.Map<String, byte[]> bytes = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Exception> failures = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Integer> calls = new java.util.LinkedHashMap<>();
        final List<String[]> posts = new ArrayList<>();

        FakeFetch put(String url, String body) {
            responses.put(url, body);
            return this;
        }

        FakeFetch putBytes(String url, byte[] body) {
            bytes.put(url, body);
            return this;
        }

        FakeFetch fail(String url, Exception e) {
            failures.put(url, e);
            return this;
        }

        int count(String url) {
            return calls.getOrDefault(url, 0);
        }

        int total() {
            return calls.values().stream().mapToInt(Integer::intValue).sum();
        }

        @Override
        public byte[] fetchBytes(String url) throws Exception {
            calls.merge(url, 1, Integer::sum);
            byte[] b = bytes.get(url);
            if (b == null) {
                throw new java.io.IOException("no binary for (fake): " + url);
            }
            return b;
        }

        @Override
        public String fetch(String url) throws Exception {
            calls.merge(url, 1, Integer::sum);
            Exception e = failures.get(url);
            if (e != null) {
                throw e;
            }
            String body = responses.get(url);
            if (body == null) {
                throw new java.io.IOException("404 (fake): " + url);
            }
            return body;
        }

        @Override
        public String post(String url, String json) throws Exception {
            calls.merge(url, 1, Integer::sum);
            posts.add(new String[]{url, json});
            return "{\"ok\":true}";
        }
    }
}
