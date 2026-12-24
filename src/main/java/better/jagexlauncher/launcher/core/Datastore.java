package better.jagexlauncher.launcher.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Reads and writes the launcher's datastore: the encrypted ZIP with its user interface, stored after the
 * {@code SSNSS1} marker behind the last section of the exe. The key comes from the blob itself (see
 * {@link #deriveKey}), and the launcher checks only the AES-GCM tag, so it accepts a ZIP that is encrypted
 * again with the same key and IV. docs/LAUNCHER_ANALYSIS.md has the details.
 */
public final class Datastore {

    private Datastore() {}
    // ---------------------------------------------------------------- PE layout (little-endian)

    /** Offset of the 4-byte pointer to the PE header (IMAGE_DOS_HEADER.e_lfanew). */
    private static final int DOS_PE_POINTER_OFFSET = 0x3c;
    /** Offsets within the COFF header, relative to the "PE\0\0" signature. */
    private static final int COFF_SECTION_COUNT_OFFSET = 6;
    private static final int COFF_OPTIONAL_HEADER_SIZE_OFFSET = 20;
    private static final int COFF_HEADER_SIZE = 24;            // signature + COFF header, before the optional header
    /** Section table entry layout (IMAGE_SECTION_HEADER is 40 bytes). */
    private static final int SECTION_ENTRY_SIZE = 40;
    private static final int SECTION_RAW_SIZE_OFFSET = 16;     // SizeOfRawData
    private static final int SECTION_RAW_PTR_OFFSET = 20;      // PointerToRawData

    // ---------------------------------------------------------------- SSNSS1 datastore framing

    private static final byte[] DATASTORE_MAGIC = "SSNSS1".getBytes(StandardCharsets.US_ASCII);
    /** Stored-password length in bytes is {@code iterations >> 5}. */
    private static final int PASSWORD_LEN_SHIFT = 5;

    // ---------------------------------------------------------------- crypto parameters

    private static final String AES_GCM = "AES/GCM/NoPadding";
    private static final int AES_KEY_BYTES = 32;               // AES-256
    private static final int GCM_TAG_BITS = 128;
    public static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    private static final String KDF_HMAC = "HmacSHA1";         // PBKDF2 PRF

    /** Overlay offset = end of the last section's raw data (derived from the PE header). */
    public static int overlayStart(byte[] d) {
        int pe = Bytes.u32le(d, DOS_PE_POINTER_OFFSET);
        if (!(d[pe] == 'P' && d[pe + 1] == 'E')) {
            throw new IllegalStateException("not a PE file");
        }
        int sectionCount = Bytes.u16le(d, pe + COFF_SECTION_COUNT_OFFSET);
        int optionalHeaderSize = Bytes.u16le(d, pe + COFF_OPTIONAL_HEADER_SIZE_OFFSET);
        int sectionTable = pe + COFF_HEADER_SIZE + optionalHeaderSize;
        int end = 0;
        for (int i = 0; i < sectionCount; i++) {
            int entry = sectionTable + i * SECTION_ENTRY_SIZE;
            int rawSize = Bytes.u32le(d, entry + SECTION_RAW_SIZE_OFFSET);
            int rawPtr = Bytes.u32le(d, entry + SECTION_RAW_PTR_OFFSET);
            end = Math.max(end, rawPtr + rawSize);
        }
        return end;
    }
    public static final class Blob {
        public byte[] prefix;      // launcher bytes before the SSNSS1 magic
        public int count;          // PBKDF2 iterations (also drives password length = count >> 5)
        public byte[] salt;
        public byte[] iv;
        public int ctLen;
        public byte[] password;    // stored (pre-swap) password bytes
        public byte[] body;        // ciphertext || tag || trailing
    }
    /** Finds {@code SSNSS1} in the overlay and parses the length-prefixed header. */
    public static Blob splitBlob(byte[] data) {
        int overlay = overlayStart(data);
        int magic = Bytes.indexOf(data, DATASTORE_MAGIC, overlay);
        if (magic < 0) {
            throw new IllegalStateException("SSNSS1 marker not found in overlay");
        }
        int p = magic + DATASTORE_MAGIC.length;
        Blob b = new Blob();
        b.prefix = Arrays.copyOfRange(data, 0, magic);
        b.count = Bytes.u32be(data, p); p += 4;
        int saltLen = Bytes.u32be(data, p); p += 4;
        b.salt = Arrays.copyOfRange(data, p, p + saltLen); p += saltLen;
        int ivLen = Bytes.u32be(data, p); p += 4;
        b.iv = Arrays.copyOfRange(data, p, p + ivLen); p += ivLen;
        b.ctLen = Bytes.u32be(data, p); p += 4;
        int pwLen = b.count >> PASSWORD_LEN_SHIFT;
        b.password = Arrays.copyOfRange(data, p, p + pwLen); p += pwLen;
        b.body = Arrays.copyOfRange(data, p, data.length);
        return b;
    }
    /**
     * Derives the AES-256 key: swap adjacent password byte pairs EXCEPT the final pair, then
     * PBKDF2-HMAC-SHA1.
     *
     * <p>Do NOT "fix" the loop to {@code i + 1 < len}: the launcher itself leaves the last two bytes alone.
     * It makes no difference for a password of odd length, but with an even length swapping the final pair gives a
     * wrong key and a GCM tag failure.
     */
    public static byte[] deriveKey(Blob b) throws Exception {
        byte[] pw = b.password.clone();
        for (int i = 0; i + 2 < pw.length; i += 2) {
            byte t = pw[i]; pw[i] = pw[i + 1]; pw[i + 1] = t;
        }
        // Slow on purpose, and we need the same key for each time we read or write a launcher.
        DerivedKey last = lastKey;
        if (last == null || last.count != b.count || !Arrays.equals(last.password, pw) || !Arrays.equals(last.salt, b.salt)) {
            last = new DerivedKey(pw, b.salt.clone(), b.count, pbkdf2HmacSha1(pw, b.salt, b.count, AES_KEY_BYTES));
            lastKey = last;
        }
        return last.key.clone();
    }

    private static volatile DerivedKey lastKey;

    private static final class DerivedKey {
        final byte[] password;
        final byte[] salt;
        final int count;
        final byte[] key;

        DerivedKey(byte[] password, byte[] salt, int count, byte[] key) {
            this.password = password;
            this.salt = salt;
            this.count = count;
            this.key = key;
        }
    }
    public static byte[] decryptZip(Blob b) throws Exception {
        byte[] key = deriveKey(b);
        byte[] ctTag = Arrays.copyOfRange(b.body, 0, b.ctLen + GCM_TAG_BYTES);
        synchronized (RECENT) {
            for (byte[][] known : RECENT) {
                if (Arrays.equals(known[0], ctTag) && Arrays.equals(known[1], key)) {
                    return known[2].clone();
                }
            }
        }
        Cipher c = Cipher.getInstance(AES_GCM);
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, b.iv));
        byte[] zip = c.doFinal(ctTag);
        remember(ctTag, key, zip);
        return zip;
    }
    /**
     * The launchers read or written last: encrypted, key and decrypted. Adding a component reads the same
     * launcher several times, and nobody sees a window while the launcher's update waits for that.
     */
    private static final java.util.ArrayDeque<byte[][]> RECENT = new java.util.ArrayDeque<>();

    private static void remember(byte[] encrypted, byte[] key, byte[] zip) {
        synchronized (RECENT) {
            RECENT.addFirst(new byte[][] {encrypted, key, zip.clone()});
            if (RECENT.size() > 3) {
                RECENT.removeLast();
            }
        }
    }

    /** Re-encrypts under the ORIGINAL key and IV so the launcher derives the identical key. */
    public static byte[] encryptBlob(Blob b, byte[] plaintext) throws Exception {
        byte[] key = deriveKey(b);
        Cipher c = Cipher.getInstance(AES_GCM);
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, b.iv));
        byte[] ctTag = c.doFinal(plaintext);                 // ciphertext || tag
        remember(ctTag, key, plaintext);
        int ctLen = ctTag.length - GCM_TAG_BYTES;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(DATASTORE_MAGIC);
        out.writeBytes(Bytes.u32be(b.count));
        out.writeBytes(Bytes.u32be(b.salt.length)); out.writeBytes(b.salt);
        out.writeBytes(Bytes.u32be(b.iv.length)); out.writeBytes(b.iv);
        out.writeBytes(Bytes.u32be(ctLen));
        out.writeBytes(b.password);
        out.writeBytes(ctTag);
        return out.toByteArray();
    }
    /** PBKDF2-HMAC-SHA1 with a raw byte password (JDK's PBEKeySpec only takes char[], hence manual). */
    public static byte[] pbkdf2HmacSha1(byte[] pw, byte[] salt, int iters, int dkLen) throws Exception {
        Mac mac = Mac.getInstance(KDF_HMAC);
        mac.init(new SecretKeySpec(pw, KDF_HMAC));
        int hLen = mac.getMacLength();
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] dk = new byte[blocks * hLen];
        for (int i = 1; i <= blocks; i++) {
            mac.reset();
            mac.update(salt);
            byte[] u = mac.doFinal(new byte[] {
                (byte) (i >>> 24), (byte) (i >>> 16), (byte) (i >>> 8), (byte) i });
            byte[] t = u.clone();
            for (int j = 1; j < iters; j++) {
                u = mac.doFinal(u);
                for (int k = 0; k < hLen; k++) {
                    t[k] ^= u[k];
                }
            }
            System.arraycopy(t, 0, dk, (i - 1) * hLen, hLen);
        }
        return Arrays.copyOf(dk, dkLen);
    }
    public static Map<String, byte[]> readZip(byte[] zip) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                out.put(e.getName(), bos.toByteArray());
            }
        }
        return out;
    }
    public static byte[] writeZip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.setLevel(Deflater.DEFAULT_COMPRESSION);
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }
    public static String findBundle(Map<String, byte[]> entries) {
        return entries.keySet().stream()
            .filter(n -> n.matches("assets/index-[^/]+\\.js"))
            .findFirst()
            .orElse(null);
    }
}
