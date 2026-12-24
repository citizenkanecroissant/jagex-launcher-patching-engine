package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Gets a stock launcher from Jagex's own update server, for our tests and tools. Players' PCs never use this.
 *
 * <p>Each version is downloaded once and kept in {@code .jagex-launcher-tests} in the user's folder, outside every
 * repository: a launcher must not be published. Only {@code JagexLauncher.exe} is downloaded, less than 20 of more than 400 MB.
 * docs/LAUNCHER_ANALYSIS.md describes the server.
 */
public final class LauncherSource {

    /** The channels that can be named instead of a path. The server has more, but those are Jagex's internal tests. */
    public static final List<String> CHANNELS = List.of("production", "production-last", "staging", "pre-release");

    private static final String SERVER = "https://jagex.akamaized.net/direct6/launcher-win-x86_64/";
    private static final String PREFIX = "launcher-win-x86_64.";
    private static final String EXE = "JagexLauncher.exe";
    /** One build asks several times; the server is only asked again after this. */
    private static final long FRESH_MS = 10 * 60_000L;

    /** Downloads one file. */
    interface Fetcher {
        byte[] fetch(String url) throws Exception;
    }

    /** Throws when an exe is not Jagex's. */
    interface SignatureCheck {
        void check(Path exe) throws Exception;
    }

    private final Path dir;
    private final Fetcher fetcher;
    private final SignatureCheck signature;

    LauncherSource(Path dir, Fetcher fetcher, SignatureCheck signature) {
        this.dir = dir;
        this.fetcher = fetcher;
        this.signature = signature;
    }

    public static boolean isChannel(String name) {
        return CHANNELS.contains(name);
    }

    /** The newest stock launcher of {@code channel}, downloaded if it is not on this PC yet. Do not change the file. */
    public static Path get(String channel) throws Exception {
        return new LauncherSource(Paths.get(System.getProperty("user.home"), ".jagex-launcher-tests"), http(),
            LauncherSource::requireJagexSignature).launcher(channel);
    }

    Path launcher(String channel) throws Exception {
        if (!isChannel(channel)) {
            throw new IllegalArgumentException("unknown channel " + channel + "; there are " + CHANNELS);
        }
        Files.createDirectories(dir);
        Path known = dir.resolve(channel + ".txt");
        String before = Files.isRegularFile(known) ? Files.readString(known).trim() : "";
        if (isWhole(before) && System.currentTimeMillis() - Files.getLastModifiedTime(known).toMillis() < FRESH_MS) {
            return exe(before);
        }
        String id;
        try {
            Object value = json("alias.json").get(PREFIX + channel);
            if (!(value instanceof String) || !((String) value).matches("[0-9a-f]{64}")) {
                throw new IllegalStateException("alias.json has no usable id for " + channel);
            }
            id = (String) value;
        } catch (Exception e) {
            if (!isWhole(before)) {
                throw new IOException("could not get a launcher from Jagex's server (" + e + "). This says nothing about our"
                    + " rules. Without internet, use -Dexe=<JagexLauncher.exe>, or skip these tests with"
                    + " -DskipLauncherTests", e);
            }
            System.out.println("launcher: Jagex's server cannot be used (" + e + "); testing on the last known one");
            return exe(before);
        }
        if (!isWhole(id)) {
            try {
                download(channel, id);
            } catch (Exception e) {
                throw new IOException("could not download the launcher of " + channel + " (" + e + "). This says nothing"
                    + " about our rules", e);
            }
        }
        store(known, id.getBytes(StandardCharsets.UTF_8));
        cleanUp();
        return exe(id);
    }

    private Path exe(String id) {
        return dir.resolve(id).resolve(EXE);
    }

    /** Whether the launcher {@code id} is here and as it was downloaded. */
    private boolean isWhole(String id) throws IOException {
        if (!id.matches("[0-9a-f]{64}")) {
            return false;
        }
        Path sum = dir.resolve(id).resolve("sha256.txt");
        return Files.isRegularFile(sum) && Files.isRegularFile(exe(id))
            && Files.readString(sum).trim().equals(Bytes.sha256Hex(Files.readAllBytes(exe(id))));
    }

    // ---------------------------------------------------------------- download

    private void download(String channel, String id) throws Exception {
        Metafile meta = new Metafile(fetchTwice("metafile/" + id + "/metafile.json"));
        Metafile.Entry file = meta.file(EXE);
        if (file == null || file.size <= 0 || file.size > 100_000_000) {
            throw new IllegalStateException("the metafile has no usable " + EXE);
        }
        System.out.println("launcher: downloading " + meta.version + " (" + channel + ") from Jagex's server");
        byte[] exe = new byte[(int) file.size];
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> parts = new ArrayList<>();
            for (Metafile.Piece piece : meta.pieces) {
                if (piece.overlaps(file)) {
                    parts.add(pool.submit(() -> {
                        byte[] data = piece(piece);
                        long offset = piece.start - file.start;
                        int from = (int) Math.max(0, -offset);
                        int to = (int) Math.min(piece.size, exe.length - offset);
                        System.arraycopy(data, from, exe, (int) (offset + from), to - from);
                        return null;
                    }));
                }
            }
            for (Future<?> part : parts) {
                part.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // Checked under another name, so that nothing can use it before that. Two builds can do this at once.
        Files.createDirectories(dir.resolve(id));
        Path checking = Files.createTempFile(dir.resolve(id), "checking", ".exe");
        try {
            Files.write(checking, exe);
            signature.check(checking);
        } finally {
            Files.deleteIfExists(checking);
        }
        store(exe(id), exe);
        store(dir.resolve(id).resolve("sha256.txt"), Bytes.sha256Hex(exe).getBytes(StandardCharsets.UTF_8));
    }

    private byte[] piece(Metafile.Piece piece) throws Exception {
        byte[] data = piece.unpack(fetchTwice(piece.path()));
        if (data == null) {
            throw new IOException(piece.path() + " is damaged");
        }
        return data;
    }

    private Map<String, Object> json(String path) throws Exception {
        return Json.object(new String(fetchTwice(path), StandardCharsets.UTF_8));
    }

    private byte[] fetchTwice(String path) throws Exception {
        try {
            return fetcher.fetch(SERVER + path);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            Thread.sleep(500);
            return fetcher.fetch(SERVER + path);
        }
    }

    private static Fetcher http() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return url -> {
            HttpResponse<byte[]> response = client.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode() + " for " + url);
            }
            return response.body();
        };
    }

    /** The metafile is not signed, and our tests run code from the launcher's page. So Windows checks the exe. */
    private static void requireJagexSignature(Path exe) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
            "$s = Get-AuthenticodeSignature -LiteralPath $env:LAUNCHER_TO_CHECK;"
                // No double quotes: they do not survive the command line.
                + " '{0}|{1}' -f $s.Status, $s.SignerCertificate.GetNameInfo('SimpleName', $false)").redirectErrorStream(true);
        builder.environment().put("LAUNCHER_TO_CHECK", exe.toString());
        // Windows PowerShell cannot load its own modules with the path of a newer PowerShell that started us.
        builder.environment().keySet().removeIf("PSModulePath"::equalsIgnoreCase);
        Process process = builder.start();
        process.getOutputStream().close();
        String result = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (!process.waitFor(60, TimeUnit.SECONDS) || !result.equals("Valid|Jagex Limited")) {
            process.destroyForcibly();
            throw new IOException("the downloaded launcher has no valid signature of Jagex Limited: " + result);
        }
    }

    // ---------------------------------------------------------------- files

    private static void store(Path file, byte[] data) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "new", ".tmp");
        try {
            Files.write(temporary, data);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Deletes the versions that no channel has any more. */
    private void cleanUp() {
        try (Stream<Path> all = Files.list(dir)) {
            List<Path> files = all.collect(Collectors.toList());
            List<String> wanted = new ArrayList<>();
            for (Path file : files) {
                if (file.toString().endsWith(".txt")) {
                    wanted.add(Files.readString(file).trim());
                }
            }
            for (Path old : files) {
                String id = old.getFileName().toString();
                if (id.matches("[0-9a-f]{64}") && !wanted.contains(id) && isWhole(id)) {
                    Files.deleteIfExists(old.resolve("sha256.txt"));
                    Files.deleteIfExists(old.resolve(EXE));
                    Files.deleteIfExists(old);
                }
            }
        } catch (IOException e) {
            // Another build uses it. The next one tries again.
        }
    }
}
