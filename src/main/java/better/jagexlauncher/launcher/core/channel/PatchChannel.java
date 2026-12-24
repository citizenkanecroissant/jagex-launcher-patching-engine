package better.jagexlauncher.launcher.core.channel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.Json;
import better.jagexlauncher.launcher.core.Rule;
import better.jagexlauncher.launcher.core.RulesRepository;

/**
 * Fetches rulesets from the internet for a one-shot {@code patch} or {@code install}, so that a fixed
 * ruleset needs no new engine. Off unless {@code channel.url} is set. For components, {@link Updates} does this.
 * A {@code manifest.json} lists the rulesets (each pinned by sha256), entries carry a fingerprint
 * ({@code bundleSha256} for an exact match, or {@code any:true}), and resolution prefers the newest ruleset
 * that fits the decrypted bundle.
 *
 * <p>Hard rules (all of them fail-OPEN — a channel problem can never brick the launcher):
 * <ul>
 *   <li>HTTPS only; short timeouts (3 s connect / 8 s request); best-effort, never blocking.</li>
 *   <li>Every artifact is sha256-verified against the manifest before use, cache hits included.</li>
 *   <li>Cache at {@code ~/.betterjagexlauncher/patch-channel/} with a TTL (default 6 h): fresh cache is
 *       used as-is; stale cache is used when the network fails; no cache + no network → bundled
 *       rules. Order: override → remote/cache (newest first) → last-good → bundled.</li>
 *   <li>Offline ({@code --offline} / {@code betterjagexlauncher.offline}) skips the network entirely.</li>
 * </ul>
 *
 * <p>The ruleset the channel hands back is treated exactly like the bundled one: {@link
 * RulesRepository#parseRules} validates its schemaVersion, and the caller preflights it in memory
 * (RuleEngine all-or-nothing), falling through to the next candidate on a miss.
 */
public final class PatchChannel {

    /** Convenience overload: HTTPS {@link #http()} fetcher. */
    public static List<Candidate> candidates(String bundleSha256) {
        return candidates(bundleSha256, http());
    }

    /** Ruleset manifest schema versions this engine understands. */
    private static final int SUPPORTED_MANIFEST_SCHEMA = 1;

    /** Test seam: fetch a URL's bytes; the default is the HTTPS {@link #http()} client. */
    public interface Fetcher {
        String fetch(String url) throws Exception;

        /** Binary fetch (jar artifacts, signature files); fetchers that cannot serve binary throw. */
        default byte[] fetchBytes(String url) throws Exception {
            throw new UnsupportedOperationException("binary fetch not supported");
        }

        /** JSON POST (telemetry); fetchers that cannot post throw. */
        default String post(String url, String json) throws Exception {
            throw new UnsupportedOperationException("POST not supported");
        }
    }

    /** One ruleset artifact declared by the manifest. */
    public static final class Entry {
        public final int rulesetVersion;
        public final String bundleSha256; // null when any == true
        public final boolean any;
        public final String url;
        public final String sha256;
        /** The oldest plugin version it works with, or null for every version. */
        public final String minPluginVersion;

        Entry(int rulesetVersion, String bundleSha256, boolean any, String url, String sha256,
              String minPluginVersion) {
            this.minPluginVersion = minPluginVersion;
            this.rulesetVersion = rulesetVersion;
            this.bundleSha256 = bundleSha256;
            this.any = any;
            this.url = url;
            this.sha256 = sha256;
        }
    }

    /** A resolution candidate: named ruleset text ready to parse. */
    public static final class Candidate {
        public final String name;      // e.g. "channel v8 (exact fingerprint)"
        public final List<Rule> rules;
        public final String source;    // "override" | "remote" | "last-good" | "bundled"
        /** The raw ruleset text, when the candidate came from text we hold (remote/last-good);
         *  null for override/bundled. See {@link #recordLastGood}. */
        public final String text;

        Candidate(String name, List<Rule> rules, String source) {
            this(name, rules, source, null);
        }

        Candidate(String name, List<Rule> rules, String source, String text) {
            this.name = name;
            this.rules = rules;
            this.source = source;
            this.text = text;
        }
    }

    /** For a whole download, in seconds. The files are small. */
    private static final int MAX_SECONDS = 60;

    private PatchChannel() {}

    // ---------------------------------------------------------------- configuration

    /** Channel manifest URL (properties {@code channel.url}, sysprop/env override, {@code none} to turn it off); "" = disabled. */
    public static String manifestUrl() {
        String v = System.getProperty("betterjagexlauncher.channelUrl");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_CHANNEL_URL");
        }
        if (v == null || v.isEmpty()) {
            // Only an address that somebody names on purpose can do without a key.
            v = ManifestSigner.publicKey() == null ? "" : better.jagexlauncher.launcher.core.Config.load().channelUrl;
        }
        return v == null || v.trim().equals("none") ? "" : v.trim();
    }

    /** Cache TTL in hours ({@code channel.ttlHours}, default 6). */
    public static long ttlHours() {
        String v = System.getProperty("betterjagexlauncher.channelTtlHours");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_CHANNEL_TTL_HOURS");
        }
        if (v == null || v.isEmpty()) {
            v = better.jagexlauncher.launcher.core.Config.load().channelTtlHours;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (RuntimeException e) {
            return 6;
        }
    }

    /** Cache directory ({@code betterjagexlauncher.channelDir} override, then {@code channel.cacheDir},
     *  then {@code ~/.betterjagexlauncher/patch-channel}). */
    public static Path cacheDir() {
        String v = System.getProperty("betterjagexlauncher.channelDir");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_CHANNEL_DIR");
        }
        if (v == null || v.isEmpty()) {
            v = better.jagexlauncher.launcher.core.Config.load().channelCacheDir;
        }
        if (v != null && !v.isEmpty()) {
            return Paths.get(v);
        }
        return Paths.get(System.getProperty("user.home"), ".betterjagexlauncher", "patch-channel");
    }

    /** Whether network access is disabled ({@code --offline} sets this sysprop; env too). */
    public static boolean offline() {
        String v = System.getProperty("betterjagexlauncher.offline");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_OFFLINE");
        }
        return "true".equalsIgnoreCase(v == null ? "" : v.trim());
    }

    // ---------------------------------------------------------------- fetching

    /** Whether to download from {@code url}: only over HTTPS, or from this PC itself, for tests. */
    private static boolean allowed(String url) {
        return url.startsWith("https://") || url.startsWith("http://127.0.0.1:");
    }

    /** Client with short timeouts that only accepts addresses that are {@link #allowed}. */
    public static Fetcher http() {
        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
        return new Fetcher() {
            @Override
            public String fetch(String url) throws Exception {
                String s = send(url, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return s;
            }

            @Override
            public byte[] fetchBytes(String url) throws Exception {
                return send(url, HttpResponse.BodyHandlers.ofByteArray());
            }

            @Override
            public String post(String url, String json) throws Exception {
                if (!url.startsWith("https://")) {
                    throw new IllegalStateException("telemetry URL is not HTTPS (refusing): " + url);
                }
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "betterjagexlauncher-launcher-patcher/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) {
                    throw new IllegalStateException("HTTP " + resp.statusCode() + " for " + url);
                }
                return resp.body();
            }

            private <T> T send(String url, HttpResponse.BodyHandler<T> handler) throws Exception {
                if (!allowed(url)) {
                    throw new IllegalStateException("channel URL is not HTTPS (refusing): " + url);
                }
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "betterjagexlauncher-launcher-patcher/1.0")
                    .GET()
                    .build();
                HttpResponse<T> resp = inTime(client.sendAsync(req, handler));
                if (resp.statusCode() / 100 != 2) {
                    throw new IllegalStateException("HTTP " + resp.statusCode() + " for " + url);
                }
                return resp.body();
            }
        };
    }

    /** The time limit of a request ends when the answer starts. */
    private static <T> T inTime(CompletableFuture<T> answer) throws Exception {
        try {
            return answer.get(MAX_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            answer.cancel(true);
            throw new java.io.IOException("it took too long");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }

    /** Parse + validate a manifest document; returns entries in manifest order. */
    @SuppressWarnings("unchecked")
    public static List<Entry> parseManifest(String json) {
        Map<String, Object> doc = Json.object(json);
        Object sv = doc.get("schemaVersion");
        if (!(sv instanceof Number) || ((Number) sv).intValue() != SUPPORTED_MANIFEST_SCHEMA) {
            throw new IllegalStateException("unsupported manifest schemaVersion: " + sv);
        }
        Object rulesets = doc.get("rulesets");
        if (!(rulesets instanceof List)) {
            throw new IllegalStateException("manifest has no 'rulesets' array");
        }
        List<Entry> out = new ArrayList<>();
        for (Object o : (List<Object>) rulesets) {
            Map<String, Object> m = (Map<String, Object>) o;
            Object rv = m.get("rulesetVersion");
            String url = (String) m.get("url");
            String sha = (String) m.get("sha256");
            if (!(rv instanceof Number) || url == null || url.isEmpty()) {
                continue; // malformed entry: skip, never fatal
            }
            Map<String, Object> fp = m.get("fingerprint") instanceof Map
                ? (Map<String, Object>) m.get("fingerprint") : null;
            boolean any = fp != null && Boolean.TRUE.equals(fp.get("any"));
            String bundleSha = fp == null ? null : (String) fp.get("bundleSha256");
            out.add(new Entry(((Number) rv).intValue(), bundleSha, any, url, sha,
                (String) m.get("minPluginVersion")));
        }
        return out;
    }

    // ---------------------------------------------------------------- resolution

    /**
     * Ordered resolution candidates for a bundle (highest confidence first):
     * <ol>
     *   <li>{@code betterjagexlauncher.ruleset} override (a resource name, resolved like the bundled
     *       ruleset) — PIN: the single candidate, no channel/bundled fallback (an unusable pin
     *       must fail loudly, never silently test a different ruleset);</li>
     *   <li>manifest entries for this launcher or for any, newest first; with the same version, the one
     *       for exactly this launcher first; each fetched (sha256-verified) or served from cache;</li>
     *   <li>the last released ruleset that worked on this PC;</li>
     *   <li>the bundled default ruleset.</li>
     * </ol>
     * Every step is fail-open: a broken manifest, a sha mismatch, an offline flag or any IO error
     * simply drops that candidate (logged) and the next one takes over. Candidates are parsed
     * here so the caller only has to preflight-apply them.
     */
    public static List<Candidate> candidates(String bundleSha256, Fetcher fetcher) {
        List<Candidate> out = new ArrayList<>();
        // (0) explicit override: one candidate, no channel logic
        String override = System.getProperty("betterjagexlauncher.ruleset");
        if (override == null || override.isEmpty()) {
            override = System.getenv("BETTERJAGEXLAUNCHER_RULESET");
        }
        if (override != null && !override.isEmpty()) {
            // Pin: resolve and return immediately. A broken pin throws (loud) instead of
            // silently falling through to the channel/bundled ruleset.
            out.add(new Candidate("override " + override,
                RulesRepository.parseRules(RulesRepository.loadText(override)), "override"));
            return out;
        }
        // (1) channel: manifest -> newest first
        if (out.isEmpty() && !offline()) {
            String url = manifestUrl();
            if (!url.isEmpty()) {
                try {
                    List<Entry> entries = manifest(url, fetcher);
                    if (entries != null) {
                        addFitting(entries, bundleSha256, fetcher, out);
                    }
                } catch (RuntimeException e) {
                    System.out.println("  channel: manifest unusable (" + e.getMessage()
                        + "); falling through to cache/bundled");
                }
            }
        }
        // (1b) fallback: the last remote ruleset that actually applied on this
        // machine — tried after fresh channel candidates, before the bundled default.
        PatchChannel.Candidate lastGood = lastGoodCandidate();
        if (lastGood != null) {
            out.add(lastGood);
        }
        // (2) bundled default: always the last candidate
        try {
            out.add(new Candidate("bundled " + RulesRepository.DEFAULT_RESOURCE,
                RulesRepository.loadDefault(), "bundled"));
        } catch (RuntimeException e) {
            System.out.println("  channel: bundled ruleset unusable (" + e.getMessage() + ")");
        }
        return out;
    }

    /** Sort manifest entries (newest rulesetVersion first; an exact match before one for any launcher) and
     *  fetch/verify/parse each; appends to {@code out}. */
    private static void addFitting(List<Entry> entries, String bundleSha256, Fetcher fetcher,
                                   List<Candidate> out) {
        List<Entry> fitting = new ArrayList<>();
        for (Entry e : entries) {
            if (e.any || e.bundleSha256 != null && e.bundleSha256.equalsIgnoreCase(bundleSha256)) {
                fitting.add(e);
            }
        }
        fitting.sort(Comparator.comparingInt((Entry e) -> -e.rulesetVersion).thenComparing(e -> e.any));
        int before = -1;
        for (Entry e : fitting) {
            if (e.rulesetVersion == before) {
                continue;
            }
            before = e.rulesetVersion;
            String text = fetchVerified(e, fetcher);
            if (text == null) {
                continue;
            }
            try {
                List<Rule> rules = RulesRepository.parseRules(text);
                out.add(new Candidate("channel v" + e.rulesetVersion
                        + (e.any ? " (any)" : " (exact fingerprint)"),
                    rules, "remote", text));
            } catch (RuntimeException ex) {
                System.out.println("  channel: ruleset v" + e.rulesetVersion + " unusable ("
                    + ex.getMessage() + "); skipping");
            }
        }
    }

    /**
     * Fetch a ruleset artifact with sha256 verification: fresh cache hit (sha matches) → use;
     * otherwise network fetch → verify → write cache. Returns null on any failure (fail-open).
     */
    private static String fetchVerified(Entry e, Fetcher fetcher) {
        if (e.sha256 == null) {
            System.out.println("  channel: ruleset v" + e.rulesetVersion + " has no sha256 in the manifest; refusing");
            return null;
        }
        Path dir = cacheDir();
        Path file = dir.resolve("rules-v" + e.rulesetVersion + ".json");
        // cache hit (sha-verified against the manifest pin)
        if (Files.isRegularFile(file)) {
            try {
                String cached = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                if (e.sha256.equalsIgnoreCase(Bytes.sha256Hex(cached.getBytes(StandardCharsets.UTF_8)))) {
                    return cached;
                }
            } catch (Exception ignored) {
                // unreadable cache: fall through to network
            }
        }
        if (offline() || fetcher == null) {
            return null;
        }
        try {
            String text = fetcher.fetch(e.url);
            if (!e.sha256.equalsIgnoreCase(Bytes.sha256Hex(text.getBytes(StandardCharsets.UTF_8)))) {
                System.out.println("  channel: ruleset v" + e.rulesetVersion + " sha256 MISMATCH ("
                    + e.url + "); refusing");
                return null;
            }
            Files.createDirectories(dir);
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
            return text;
        } catch (Exception ex) {
            System.out.println("  channel: fetch of v" + e.rulesetVersion + " failed ("
                + ex.getMessage() + "); skipping");
            return null;
        }
    }

    // ---------------------------------------------------------------- last-good fallback

    /** The cached ruleset file that held the last remote ruleset that applied cleanly. */
    public static Path lastGoodFile() {
        return cacheDir().resolve("last-good.json");
    }

    /**
     * Records a ruleset that just applied cleanly (called by the SPA pipeline after a successful
     * REMOTE apply): if a later channel ruleset regresses (anchor moved, postAssert fails),
     * {@link #lastGoodCandidate()} keeps the launcher patchable with the known-good version.
     * Best-effort: any IO problem is logged and ignored.
     */
    public static void recordLastGood(String rulesetText) {
        try {
            Path dir = cacheDir();
            Files.createDirectories(dir);
            Path file = lastGoodFile();
            Path tmp = dir.resolve("last-good.json.tmp");
            Files.write(tmp, rulesetText.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.out.println("  channel: last-good record failed (" + e.getMessage() + "); ignored");
        }
    }

    /**
     * The cached last-good ruleset as a candidate, or null when absent/unusable (a corrupt
     * cache file is ignored, never fatal — the bundled ruleset remains the floor).
     */
    public static PatchChannel.Candidate lastGoodCandidate() {
        Path file = lastGoodFile();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return new Candidate("last-good (cached)", RulesRepository.parseRules(text),
                "last-good", text);
        } catch (Exception e) {
            System.out.println("  channel: cached last-good ruleset unusable (" + e.getMessage()
                + "); ignoring");
            return null;
        }
    }

    // ---------------------------------------------------------------- manifest fetching

    /**
     * The manifest entries: fresh cache (within TTL) first, else network fetch (which refreshes
     * the cache), else the stale cache, else null. Never throws.
     */
    public static List<Entry> manifest(String url, Fetcher fetcher) {
        String text = manifestText(url, fetcher);
        if (text == null) {
            return null;
        }
        try {
            return parseManifest(text);
        } catch (RuntimeException e) {
            System.out.println("  channel: cached manifest unusable (" + e.getMessage() + ")");
            return null;
        }
    }

    /**
     * The raw manifest text: fresh cache (within TTL) first, else network fetch (which refreshes
     * the cache), else the stale cache, else null. Never throws. Shared by ruleset resolution and
     * the patcher self-update ({@code patcher.latest} section).
     */
    public static String manifestText(String url, Fetcher fetcher) {
        Path dir = cacheDir();
        Path file = dir.resolve("manifest.json");
        Path stamp = dir.resolve("manifest.json.time");
        Path sigFile = dir.resolve("manifest.json.sig");
        Path urlFile = dir.resolve("manifest.json.url");
        if (!isFrom(url, urlFile)) {
            // The cache is of another address.
            for (Path old : List.of(file, stamp, sigFile, urlFile, lastGoodFile())) {
                try {
                    Files.deleteIfExists(old);
                } catch (java.io.IOException e) {
                    System.out.println("  channel: could not clear the cache of another address (" + e + ")");
                    return null;
                }
            }
        }
        // When a signing key is configured, the manifest is only accepted with a
        // valid detached signature (fresh or cached); otherwise signing is skipped.
        byte[] key = ManifestSigner.publicKey();
        long now = System.currentTimeMillis();
        // fresh cache within TTL (signature-checked too, when configured)
        if (Files.isRegularFile(file) && Files.isRegularFile(stamp)) {
            try {
                long age = now - Long.parseLong(new String(Files.readAllBytes(stamp), StandardCharsets.UTF_8).trim());
                if (age >= 0 && age < ttlHours() * 3600_000L
                        && (key == null || sigVerifies(sigFile, file, key))) {
                    return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                }
            } catch (Exception ignored) {
                // fall through to network
            }
        }
        if (!offline() && fetcher != null) {
            try {
                String text = fetcher.fetch(url);
                parseManifest(text); // validate BEFORE caching (shape only)
                byte[] sig = null;
                if (key != null) {
                    sig = fetcher.fetchBytes(ManifestSigner.sigUrl(url));
                    if (!ManifestSigner.verify(key, text.getBytes(StandardCharsets.UTF_8), sig)) {
                        // A configured pin that does not verify is refused outright — including
                        // the stale cache, whose signature we cannot re-trust after a rejection.
                        System.out.println("  channel: manifest signature INVALID/absent — refusing"
                            + " manifest and cached copy");
                        return null;
                    }
                }
                Files.createDirectories(dir);
                Files.write(file, text.getBytes(StandardCharsets.UTF_8));
                Files.write(urlFile, url.getBytes(StandardCharsets.UTF_8));
                Files.write(stamp, Long.toString(now).getBytes(StandardCharsets.UTF_8));
                if (sig != null) {
                    Files.write(sigFile, sig); // raw signature bytes, verified above
                }
                return text;
            } catch (Exception ex) {
                System.out.println("  channel: manifest fetch failed (" + ex.getMessage() + ")");
            }
        }
        // stale cache is still better than nothing (fail-open) — but only signature-checked
        // when signing is configured, and never after a rejection above.
        if (Files.isRegularFile(file)) {
            try {
                if (key != null && !sigVerifies(sigFile, file, key)) {
                    System.out.println("  channel: cached manifest signature missing/invalid — refusing");
                    return null;
                }
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /** Whether the cache is of {@code url}. A cache without a noted address counts too. */
    private static boolean isFrom(String url, Path urlFile) {
        try {
            return !Files.isRegularFile(urlFile)
                || url.equals(new String(Files.readAllBytes(urlFile), StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** True when {@code sigFile} holds a valid signature of {@code manifestFile}. */
    private static boolean sigVerifies(Path sigFile, Path manifestFile, byte[] key) {
        try {
            if (!Files.isRegularFile(sigFile)) {
                return false;
            }
            byte[] data = Files.readAllBytes(manifestFile);
            return ManifestSigner.verify(key, data, Files.readAllBytes(sigFile));
        } catch (Exception e) {
            return false;
        }
    }
}
