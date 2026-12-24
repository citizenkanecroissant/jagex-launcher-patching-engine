package better.jagexlauncher.launcher.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * Jagex's list of the files of one launcher version. All files behind each other are cut into pieces, and the list has the
 * checksum of every piece, not of every file.
 */
final class Metafile {

    private static final int BLOCK = 4 * 1024 * 1024;
    private static final int PIECE_HEADER = 6;

    /** One file, and where it begins when all files are behind each other. */
    static final class Entry {
        final String name;
        final long start;
        final long size;

        Entry(String name, long start, long size) {
            this.name = name;
            this.start = start;
            this.size = size;
        }
    }

    static final class Piece {
        final byte[] digest;
        final long start;
        final int size;

        Piece(byte[] digest, long start, int size) {
            this.digest = digest;
            this.start = start;
            this.size = size;
        }

        boolean overlaps(Entry file) {
            return start < file.start + file.size && start + size > file.start;
        }

        /** The path of this piece, on the server and in the folder where the launcher downloads it. */
        String path() {
            String hex = Bytes.hex(digest);
            return "pieces/" + hex.substring(0, 2) + "/" + hex + ".solidpiece";
        }

        /** {@code raw} without the server's header and compression, or null when it is not this piece. */
        byte[] unpack(byte[] raw) throws IOException {
            if (isRight(raw)) {
                return raw; // The launcher unpacks what it downloads.
            }
            if (raw.length < PIECE_HEADER) {
                return null;
            }
            byte[] data = Arrays.copyOfRange(raw, PIECE_HEADER, raw.length);
            if (raw[4] == 0 && raw[5] == 2) {
                try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
                    data = in.readNBytes(size + 1);
                }
            }
            return isRight(data) ? data : null;
        }

        boolean isRight(byte[] data) {
            try {
                return data.length == size && Arrays.equals(digest, MessageDigest.getInstance("SHA-256").digest(data));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    final String version;
    final List<Entry> files = new ArrayList<>();
    final List<Piece> pieces = new ArrayList<>();

    Metafile(byte[] json) {
        Map<String, Object> meta = Json.object(new String(json, StandardCharsets.UTF_8));
        version = String.valueOf(meta.get("version"));
        long total = 0;
        for (Object o : list(meta.get("files"))) {
            Map<?, ?> file = (Map<?, ?>) o;
            Entry entry = new Entry((String) file.get("name"), total, number(file.get("size")));
            files.add(entry);
            total += entry.size;
        }
        Object digests = meta.get("pieces") instanceof Map ? ((Map<?, ?>) meta.get("pieces")).get("digests") : null;
        List<Integer> sizes = pieceSizes(list(meta.get("pad")), total);
        if (sizes.size() != list(digests).size()) {
            throw new IllegalStateException("the metafile has " + list(digests).size() + " pieces, but its layout gives "
                + sizes.size() + "; the server has changed");
        }
        long at = 0;
        for (int i = 0; i < sizes.size(); i++) {
            pieces.add(new Piece(Base64.getDecoder().decode((String) list(digests).get(i)), at, sizes.get(i)));
            at += sizes.get(i);
        }
    }

    /** The file {@code name}, or null. */
    Entry file(String name) {
        return files.stream().filter(f -> f.name.equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    /**
     * The sizes of the pieces, which the metafile does not have. All files behind each other are laid out in blocks of
     * 4 MB, and each {@code pad} is a gap at the end of a block. So a piece ends at a gap or at the end of its block.
     */
    private static List<Integer> pieceSizes(List<?> pads, long total) {
        TreeMap<Long, Long> gaps = new TreeMap<>();
        for (Object o : pads) {
            Map<?, ?> pad = (Map<?, ?>) o;
            gaps.put(number(pad.get("offset")), number(pad.get("size")));
        }
        List<Integer> sizes = new ArrayList<>();
        long at = 0;
        for (long left = total; left > 0;) {
            long blockEnd = (at / BLOCK + 1) * BLOCK;
            Long gap = gaps.ceilingKey(at);
            long end = blockEnd;
            if (gap != null && gap < blockEnd) {
                if (gap + gaps.get(gap) != blockEnd) {
                    throw new IllegalStateException("a gap does not end with its block; the server has changed");
                }
                end = gap;
            }
            int size = (int) Math.min(end - at, left);
            if (size > 0) {
                sizes.add(size);
            }
            left -= size;
            at = blockEnd;
        }
        return sizes;
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List)) {
            throw new IllegalStateException("the metafile has another layout; the server has changed");
        }
        return (List<?>) value;
    }

    private static long number(Object value) {
        if (!(value instanceof Number) || ((Number) value).longValue() < 0) {
            throw new IllegalStateException("the metafile has another layout; the server has changed");
        }
        return ((Number) value).longValue();
    }
}
