package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The download of a launcher, from a made-up server in memory. */
class LauncherSourceTest {

    private static final int BLOCK = 4 * 1024 * 1024;
    private static final String SERVER = "https://jagex.akamaized.net/direct6/launcher-win-x86_64/";

    @TempDir Path dir;
    private final Map<String, byte[]> server = new HashMap<>();
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private String signatureError;
    private byte[] exe;

    @BeforeEach
    void publish() throws Exception {
        exe = publish("a", 9_000_000);
    }

    /** Three files; the pieces do not begin or end where the exe does. */
    private byte[] publish(String letter, int size) throws Exception {
        byte[] all = new byte[5_000_000 + size + 3_000_000];
        new Random(letter.hashCode()).nextBytes(all);
        Arrays.fill(all, 6_000_000, 7_000_000, (byte) 0);
        List<String> digests = new ArrayList<>();
        List<String> pads = new ArrayList<>();
        int at = 0;
        for (int block = 0; at < all.length; block++) {
            // Every third block is full.
            int length = Math.min(all.length - at, block % 3 == 2 ? BLOCK : 2_500_000 + block);
            if (length < BLOCK) {
                pads.add("{\"offset\":" + ((long) block * BLOCK + length) + ",\"size\":" + (BLOCK - length) + "}");
            }
            byte[] piece = Arrays.copyOfRange(all, at, at + length);
            String sha = Bytes.sha256Hex(piece);
            digests.add("\"" + Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(piece)) + "\"");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(new byte[] {0x6e, 0x2b, 0x3b, 0x61, 0, (byte) (block % 2 == 0 ? 2 : 0)});
            if (block % 2 == 0) {
                try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                    gzip.write(piece);
                }
            } else {
                out.write(piece);
            }
            server.put(SERVER + "pieces/" + sha.substring(0, 2) + "/" + sha + ".solidpiece", out.toByteArray());
            at += length;
        }
        String id = letter.repeat(64);
        text("alias.json", "{\"launcher-win-x86_64.production\":\"" + id + "\"}");
        text("metafile/" + id + "/metafile.json", "{\"version\":\"1.0\",\"files\":[{\"name\":\"a.pak\",\"size\":5000000},"
            + "{\"name\":\"JagexLauncher.exe\",\"size\":" + size + "},{\"name\":\"b.pak\",\"size\":3000000}],"
            + "\"pad\":[" + String.join(",", pads) + "],\"pieces\":{\"digests\":[" + String.join(",", digests) + "]}}");
        return Arrays.copyOfRange(all, 5_000_000, 5_000_000 + size);
    }

    private void text(String path, String text) {
        server.put(SERVER + path, text.getBytes(StandardCharsets.UTF_8));
    }

    private Path get() throws Exception {
        asked.clear();
        return new LauncherSource(dir, url -> {
            asked.add(url);
            byte[] data = server.get(url);
            if (data == null) {
                throw new IOException("404");
            }
            return data;
        }, file -> {
            if (signatureError != null) {
                throw new IOException(signatureError);
            }
        }).launcher("production");
    }

    /** As if the last question was long ago. */
    private void later() throws IOException {
        Files.setLastModifiedTime(dir.resolve("production.txt"), FileTime.fromMillis(0));
    }

    @Test
    void downloadsOnlyThePiecesOfTheExe() throws Exception {
        assertArrayEquals(exe, Files.readAllBytes(get()));
        long pieces = asked.stream().filter(url -> url.contains("/pieces/")).count();
        long all = server.keySet().stream().filter(url -> url.contains("/pieces/")).count();
        assertTrue(pieces < all, pieces + " of " + all);
    }

    @Test
    void downloadsAVersionOnce() throws Exception {
        Path first = get();
        assertEquals(first, get());
        assertEquals(List.of(), asked);
        later();
        assertEquals(first, get());
        assertEquals(List.of(SERVER + "alias.json"), asked);
    }

    @Test
    void replacesTheOldVersion() throws Exception {
        Path first = get();
        byte[] next = publish("b", 8_000_000);
        later();
        assertArrayEquals(next, Files.readAllBytes(get()));
        assertFalse(Files.exists(first.getParent()));
    }

    @Test
    void repairsAChangedFile() throws Exception {
        Files.write(get(), new byte[3]);
        assertArrayEquals(exe, Files.readAllBytes(get()));
    }

    @Test
    void usesTheLastOneWithoutInternet() throws Exception {
        Path first = get();
        server.clear();
        later();
        assertEquals(first, get());
    }

    @Test
    void saysThatItIsNotOurRules() {
        server.clear();
        assertTrue(assertThrows(IOException.class, this::get).getMessage().contains("nothing about our"));
    }

    @Test
    void refusesADamagedPiece() throws Exception {
        for (Map.Entry<String, byte[]> file : server.entrySet()) {
            if (file.getKey().contains("/pieces/")) {
                file.getValue()[file.getValue().length / 2] ^= 1;
            }
        }
        assertThrows(IOException.class, this::get);
        assertNothingKept();
    }

    @Test
    void refusesAnotherSigner() throws Exception {
        signatureError = "NotSigned";
        assertTrue(assertThrows(IOException.class, this::get).getMessage().contains("NotSigned"));
        assertNothingKept();
    }

    @Test
    void refusesAnotherLayout() throws Exception {
        String path = "metafile/" + "a".repeat(64) + "/metafile.json";
        String meta = new String(server.get(SERVER + path), StandardCharsets.UTF_8);
        text(path, meta.replaceFirst("\"pad\":\\[[^\\]]*\\]", "\"pad\":[]"));
        assertTrue(assertThrows(IOException.class, this::get).getMessage().contains("server has changed"));
        assertNothingKept();
    }

    private void assertNothingKept() throws IOException {
        try (var files = Files.walk(dir)) {
            assertEquals(List.of(), files.filter(Files::isRegularFile).toList());
        }
    }
}
