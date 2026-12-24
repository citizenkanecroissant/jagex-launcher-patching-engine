package better.jagexlauncher.launcher.core.channel;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import better.jagexlauncher.launcher.core.Config;

/**
 * Signs and checks the manifest of the {@link PatchChannel} with {@code SHA256withRSA}, which works on the Java 11
 * that clients bring. HTTPS and the checksums in the manifest are not enough: whoever can change the files at the
 * address could change the checksums too.
 *
 * <p>The signature is a file of its own next to the manifest, {@code manifest.json.sig}, over its exact bytes.
 *
 * <p>The public key is {@code channel.signingKey} in launcher-patcher.properties, or the system property
 * {@code betterjagexlauncher.channelSigningKey} or the environment variable
 * {@code BETTERJAGEXLAUNCHER_CHANNEL_SIGNING_KEY}: one line of base64, made by {@link SigningKey}, or {@code none}.
 * With one, a manifest that cannot be verified is refused. Without one, {@link PatchChannel} accepts unsigned
 * manifests, and {@link Updates} downloads nothing.
 */
public final class ManifestSigner {

    private static final String ALGORITHM = "SHA256withRSA";
    /** A smaller key is a mistake, not a choice. {@link SigningKey} makes 3072. */
    private static final int MIN_BITS = 2048;

    private ManifestSigner() {}

    /**
     * The configured public key, or null when no key is set. A key that is not valid base64 gives an empty
     * array, with which nothing verifies.
     */
    public static byte[] publicKey() {
        String v = System.getProperty("betterjagexlauncher.channelSigningKey");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_CHANNEL_SIGNING_KEY");
        }
        if (v == null || v.isEmpty()) {
            v = Config.load().channelSigningKey;
        }
        if (v == null || v.isEmpty() || v.trim().equals("none")) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(v.trim());
        } catch (RuntimeException e) {
            System.out.println("  channel: channel.signingKey is not valid base64 — refusing every manifest");
            return new byte[0];
        }
    }

    /**
     * Signs {@code data}. The private key is base64, as {@link SigningKey} makes it. It comes from the publisher's
     * environment and is never part of the engine or the repository.
     */
    public static byte[] sign(String privateKeyB64, byte[] data) throws Exception {
        Signature sig = Signature.getInstance(ALGORITHM);
        sig.initSign(privateKey(privateKeyB64));
        sig.update(data);
        return sig.sign();
    }

    /** The public key that belongs to a private one. */
    static byte[] publicKeyOf(String privateKeyB64) throws Exception {
        RSAPrivateCrtKey key = (RSAPrivateCrtKey) privateKey(privateKeyB64);
        return KeyFactory.getInstance("RSA")
            .generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent())).getEncoded();
    }

    private static PrivateKey privateKey(String base64) throws Exception {
        return KeyFactory.getInstance("RSA")
            .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
    }

    /** Whether {@code signature} was made over {@code data} with the private key that belongs to {@code publicKey}. */
    public static boolean verify(byte[] publicKey, byte[] data, byte[] signature) {
        if (publicKey == null || signature == null || signature.length == 0) {
            return false;
        }
        try {
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(publicKey));
            if (((RSAPublicKey) key).getModulus().bitLength() < MIN_BITS) {
                System.out.println("  channel: channel.signingKey has less than " + MIN_BITS + " bits — refusing it");
                return false;
            }
            Signature sig = Signature.getInstance(ALGORITHM);
            sig.initVerify(key);
            sig.update(data);
            return sig.verify(signature);
        } catch (Exception e) {
            System.out.println("  channel: signature verification error (" + e.getMessage() + ")");
            return false;
        }
    }

    /** The detached-signature URL for a manifest URL: {@code x.json} → {@code x.json.sig}. */
    public static String sigUrl(String manifestUrl) {
        return manifestUrl + ".sig";
    }
}
