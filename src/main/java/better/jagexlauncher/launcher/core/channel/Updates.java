package better.jagexlauncher.launcher.core.channel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.Json;
import better.jagexlauncher.launcher.core.UpdateScreen;

/**
 * Downloads newer versions of the engine, the plugins and their rulesets, for the components in the launcher.
 *
 * <p>Every {@link Source} is an address with a manifest and the key it is signed with. What was downloaded from it is in
 * a folder of its own. Unlike {@link PatchChannel}, a signature is required: no key, no updates. The manifest must also be
 * the one of that address, and not older than the one that is here. Everything is checked when it is downloaded and again
 * when it is used.
 */
public final class Updates {

    private static final String VERSION = "\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}";

    private Updates() {}

    /** An address with updates. */
    public static final class Source {
        final String url;
        final byte[] key;
        final Path dir;

        Source(String url, byte[] key, Path dir) {
            this.url = url;
            this.key = key;
            this.dir = dir;
        }
    }

    /** A released jar. */
    public static final class Jar {
        public final String version;
        public final int minEngineVersion;
        final String url;
        final String sha256;

        Jar(String version, int minEngineVersion, String url, String sha256) {
            this.version = version;
            this.minEngineVersion = minEngineVersion;
            this.url = url;
            this.sha256 = sha256;
        }

        /** Whether {@code file} is this jar, complete and unchanged. */
        public boolean is(Path file) throws IOException {
            return Files.isRegularFile(file) && sha256.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(file)))
                && version.equals(SelfUpdate.versionOf(file));
        }
    }

    /** A jar to download when a newer version of it is released. */
    public static final class Wanted {
        final Source source;
        final String id;
        final String version;
        final Path folder;

        /**
         * @param id the plugin, or null for the engine
         * @param version the version there is now
         * @param folder where the download goes, as {@link #fileName}
         */
        public Wanted(Source source, String id, String version, Path folder) {
            this.source = source;
            this.id = id;
            this.version = version;
            this.folder = folder;
        }
    }

    /** The name of a downloaded jar. The engine's has its version, because it cannot replace itself while it runs. */
    public static String fileName(String id, String version) {
        return id == null ? "launcher-patcher-" + version + ".jar" : id + ".jar";
    }

    /** The source at {@code url}, or null when it cannot be used: no address, or no key to check it with. */
    public static Source source(Path components, String url, String key) {
        try {
            return key == null || key.trim().isEmpty() ? null
                : source(components, url, Base64.getDecoder().decode(key.trim()));
        } catch (IllegalArgumentException e) {
            System.out.println("updates: the key for " + url + " is not valid base64; no updates from there");
            return null;
        }
    }

    /** The source of the engine itself, and of the rulesets for clients without rules of their own; or null. */
    public static Source engineSource(Path components) {
        return source(components, PatchChannel.manifestUrl(), ManifestSigner.publicKey());
    }

    private static Source source(Path components, String url, byte[] key) {
        if (url == null || url.trim().isEmpty() || key == null || key.length == 0) {
            return null;
        }
        String address = url.trim();
        String name = Bytes.sha256Hex(address.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        return new Source(address, key, components.resolve("channel").resolve(name));
    }

    // ---------------------------------------------------------------- what was downloaded

    /** The downloaded manifest of {@code source}, or null when there is none that was signed with its key. */
    private static String manifest(Source source) {
        if (source == null) {
            return null;
        }
        try {
            Path file = source.dir.resolve("manifest.json");
            if (!Files.isRegularFile(file)) {
                return null;
            }
            byte[] text = Files.readAllBytes(file);
            String wrong = wrong(source, text, Files.readAllBytes(source.dir.resolve("manifest.json.sig")));
            if (wrong == null) {
                return new String(text, StandardCharsets.UTF_8);
            }
            System.out.println("updates: the downloaded manifest of " + source.url + " " + wrong + "; not used");
        } catch (IOException e) {
            System.out.println("updates: could not read the downloaded manifest of " + source.url + " (" + e + ")");
        }
        return null;
    }

    /** What is wrong with a manifest from {@code source}, or null. */
    private static String wrong(Source source, byte[] text, byte[] signature) {
        if (!ManifestSigner.verify(source.key, text, signature)) {
            return "has no valid signature";
        }
        Object address = Json.object(new String(text, StandardCharsets.UTF_8)).get("address");
        return source.url.equalsIgnoreCase(String.valueOf(address)) ? null : "is for another address, " + address;
    }

    /** When {@code manifest} was made; long ago when it does not say so. */
    static Instant timeOf(Map<String, Object> manifest) {
        try {
            return Instant.parse(String.valueOf(manifest.get("generatedUtc")));
        } catch (DateTimeException e) {
            return Instant.EPOCH;
        }
    }

    /** The plugins in the manifest of {@code engine}; null without a manifest. */
    public static List<PluginList.Plugin> plugins(Source engine) {
        String manifest = manifest(engine);
        return manifest == null ? null : PluginList.parse(manifest);
    }

    /** The jar that {@code source} has released of plugin {@code id}, or of the engine when that is null; or null. */
    public static Jar jar(Source source, String id) {
        String manifest = manifest(source);
        return manifest == null ? null : jar(manifest, id);
    }

    private static Object entry(String manifest, String id) {
        Object section = Json.object(manifest).get(id == null ? "patcher" : "components");
        return section instanceof Map ? ((Map<?, ?>) section).get(id == null ? "latest" : id) : null;
    }

    private static Jar jar(String manifest, String id) {
        Object entry = entry(manifest, id);
        if (!(entry instanceof Map)) {
            return null;
        }
        Map<?, ?> e = (Map<?, ?>) entry;
        Object min = e.get("minEngineVersion");
        if (!(e.get("version") instanceof String) || !((String) e.get("version")).matches(VERSION)
                || !(e.get("url") instanceof String) || !(e.get("sha256") instanceof String)) {
            System.out.println("updates: the manifest entry of " + (id == null ? "the engine" : id) + " is not complete");
            return null;
        }
        return new Jar((String) e.get("version"), min instanceof Number ? ((Number) min).intValue() : 0,
            (String) e.get("url"), (String) e.get("sha256"));
    }

    /** The downloaded rulesets of {@code source}, with their text, in the order of its manifest. */
    public static Map<PatchChannel.Entry, String> rulesets(Source source) {
        Map<PatchChannel.Entry, String> out = new LinkedHashMap<>();
        String manifest = manifest(source);
        if (manifest == null) {
            return out;
        }
        for (PatchChannel.Entry e : PatchChannel.parseManifest(manifest)) {
            try {
                Path file = rulesetFile(source, e);
                if (file != null && Files.isRegularFile(file)) {
                    byte[] text = Files.readAllBytes(file);
                    if (e.sha256.equalsIgnoreCase(Bytes.sha256Hex(text))) {
                        out.put(e, new String(text, StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ex) {
                System.out.println("updates: could not read ruleset v" + e.rulesetVersion + " (" + ex + ")");
            }
        }
        return out;
    }

    private static Path rulesetFile(Source source, PatchChannel.Entry e) {
        return e.sha256 == null || !e.sha256.matches("[0-9a-fA-F]{64}") ? null
            : source.dir.resolve("rules-v" + e.rulesetVersion + "-" + e.sha256.substring(0, 8) + ".json");
    }

    // ---------------------------------------------------------------- downloading

    /**
     * Downloads from all sources at the same time, and waits for it. What fails is reported and does not stop the rest.
     * It has no time limit of its own: the time limits of Java's HTTP client do not cover a download that stalls.
     *
     * @param progress gets the id of what is wanted, null for the engine, and its state, one of {@link UpdateScreen}. The
     *     rulesets of a source count for everything that is wanted from it. Several threads call it.
     * @return whether everything that is released is here now
     */
    public static boolean fetch(List<Source> sources, List<Wanted> wanted, PatchChannel.Fetcher fetcher,
            BiConsumer<String, String> progress) {
        Map<Path, Source> different = new LinkedHashMap<>();
        sources.forEach(s -> different.putIfAbsent(s.dir, s));
        ExecutorService pool = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "updates");
            thread.setDaemon(true);
            return thread;
        });
        AtomicBoolean complete = new AtomicBoolean(true);
        List<CompletableFuture<?>> all = new ArrayList<>();
        for (Source source : different.values()) {
            List<Wanted> here = wanted.stream().filter(w -> w.source.dir.equals(source.dir)).collect(Collectors.toList());
            here.forEach(w -> progress.accept(w.id, UpdateScreen.CHECKING));
            all.add(CompletableFuture.supplyAsync(() -> fetchManifest(source, fetcher), pool).thenCompose(manifest -> {
                List<CompletableFuture<Boolean>> files = new ArrayList<>();
                if (manifest == null) {
                    complete.set(false);
                    here.forEach(w -> progress.accept(w.id, UpdateScreen.FAILED));
                } else {
                    for (PatchChannel.Entry e : PatchChannel.parseManifest(manifest)) {
                        Path file = rulesetFile(source, e);
                        if (file != null) {
                            files.add(CompletableFuture.supplyAsync(() ->
                                download(e.url, e.sha256, file, "ruleset v" + e.rulesetVersion, fetcher,
                                    () -> here.forEach(w -> progress.accept(w.id, UpdateScreen.DOWNLOADING))), pool));
                        }
                    }
                    List<CompletableFuture<Boolean>> rulesets = new ArrayList<>(files);
                    for (Wanted w : here) {
                        Jar jar = jar(manifest, w.id);
                        List<CompletableFuture<Boolean>> own = new ArrayList<>(rulesets);
                        if (jar != null && SelfUpdate.compareVersions(jar.version, w.version) > 0) {
                            Path file = w.folder.resolve(fileName(w.id, jar.version));
                            CompletableFuture<Boolean> download = CompletableFuture.supplyAsync(() ->
                                download(jar.url, jar.sha256, file, (w.id == null ? "the engine" : w.id) + " " + jar.version,
                                    fetcher, () -> progress.accept(w.id, UpdateScreen.DOWNLOADING)), pool);
                            files.add(download);
                            own.add(download.thenApply(done -> done && isUsable(jar, file)));
                        }
                        boolean readable = jar != null || entry(manifest, w.id) == null;
                        files.add(all(own).thenApply(done -> {
                            progress.accept(w.id, done && readable ? UpdateScreen.OK : UpdateScreen.FAILED);
                            return true;
                        }));
                    }
                }
                return all(files).thenAccept(done -> {
                    if (!done) {
                        complete.set(false);
                    }
                });
            }));
        }
        CompletableFuture.allOf(all.toArray(new CompletableFuture<?>[0])).join();
        pool.shutdown();
        return complete.get();
    }

    /** Whether all of them succeed, when the last one is done. */
    private static CompletableFuture<Boolean> all(List<CompletableFuture<Boolean>> files) {
        return CompletableFuture.allOf(files.toArray(new CompletableFuture<?>[0]))
            .thenApply(done -> files.stream().allMatch(CompletableFuture::join));
    }

    private static boolean isUsable(Jar jar, Path file) {
        try {
            return jar.is(file);
        } catch (IOException e) {
            return false;
        }
    }

    /** Downloads and stores the manifest. Null when that fails; the one from last time is then still there. */
    private static String fetchManifest(Source source, PatchChannel.Fetcher fetcher) {
        try {
            byte[] text = fetcher.fetchBytes(source.url);
            byte[] signature = fetcher.fetchBytes(ManifestSigner.sigUrl(source.url));
            String wrong = wrong(source, text, signature);
            String manifest = new String(text, StandardCharsets.UTF_8);
            String here = manifest(source);
            if (wrong == null && here != null && timeOf(Json.object(manifest)).isBefore(timeOf(Json.object(here)))) {
                wrong = "is older than the one from last time";
            }
            if (wrong != null) {
                System.out.println("updates: " + source.url + " " + wrong + "; refused");
                return null;
            }
            List<String> keep = new ArrayList<>(List.of("manifest.json", "manifest.json.sig"));
            for (PatchChannel.Entry e : PatchChannel.parseManifest(manifest)) {
                Path file = rulesetFile(source, e);
                if (file != null) {
                    keep.add(file.getFileName().toString());
                }
            }
            store(source.dir.resolve("manifest.json"), text);
            store(source.dir.resolve("manifest.json.sig"), signature);
            try (DirectoryStream<Path> files = Files.newDirectoryStream(source.dir, "*.json")) {
                for (Path file : files) {
                    if (!keep.contains(file.getFileName().toString())) {
                        Files.deleteIfExists(file);
                    }
                }
            }
            return manifest;
        } catch (Exception e) {
            System.out.println("updates: could not check " + source.url + " (" + e.getMessage() + ")");
            return null;
        }
    }

    /** @param starts runs when it is not here yet */
    private static boolean download(String url, String sha256, Path file, String what, PatchChannel.Fetcher fetcher,
            Runnable starts) {
        try {
            if (Files.isRegularFile(file) && sha256.equalsIgnoreCase(Bytes.sha256Hex(Files.readAllBytes(file)))) {
                return true;
            }
            starts.run();
            byte[] data = fetcher.fetchBytes(url);
            if (!sha256.equalsIgnoreCase(Bytes.sha256Hex(data))) {
                System.out.println("updates: " + what + " has the wrong checksum; refused");
                return false;
            }
            store(file, data);
            System.out.println("updates: downloaded " + what);
            return true;
        } catch (Exception e) {
            System.out.println("updates: could not download " + what + " (" + e.getMessage() + ")");
            return false;
        }
    }

    /** In one move, so that stopping at any moment leaves the old file or the new one, and never half a file. */
    public static void store(Path file, byte[] data) throws IOException {
        Files.createDirectories(file.getParent());
        Path part = Files.createTempFile(file.getParent(), "part", ".tmp");
        try {
            write(part, data);
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Returns when the data is on the disk. Otherwise Windows can keep a move that comes after it and lose the data. */
    public static void write(Path file, byte[] data) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer rest = ByteBuffer.wrap(data);
            while (rest.hasRemaining()) {
                channel.write(rest);
            }
            channel.force(true);
        }
    }
}
