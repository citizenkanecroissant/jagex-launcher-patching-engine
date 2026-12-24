package better.jagexlauncher.launcher.core.channel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/**
 * Makes the key pair for {@link ManifestSigner}: {@code LauncherPatcher newSigningKey <folder>}. Every client that has the
 * public key only accepts what is signed with this private key, so it must not be lost or replaced, nor get into Git.
 */
public final class SigningKey {

    public static final String PRIVATE = "signing-key.private";
    public static final String PUBLIC = "signing-key.public";

    private SigningKey() {}

    /** @throws IllegalStateException when the folder is in a Git repository or already has a key */
    public static void create(Path folder) throws Exception {
        Path dir = folder.toAbsolutePath().normalize();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(".git"))) {
                throw new IllegalStateException(dir + " is in the Git repository " + p + "; choose a folder outside it");
            }
        }
        Path privateFile = dir.resolve(PRIVATE);
        Path publicFile = dir.resolve(PUBLIC);
        if (Files.exists(privateFile) || Files.exists(publicFile)) {
            throw new IllegalStateException(dir + " already has a signing key; it is left as it was");
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        KeyPair pair = generator.generateKeyPair();
        Files.createDirectories(dir);
        write(privateFile, pair.getPrivate().getEncoded());
        write(publicFile, pair.getPublic().getEncoded());
        System.out.println("newSigningKey: made " + privateFile);
        System.out.println("  Keep a copy in a safe place and give it to nobody. It goes into the GitHub environment secret"
            + " BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY.");
        System.out.println("newSigningKey: made " + publicFile);
        System.out.println("  Its content is the value of channel.signingKey; for a plugin, of its own setting for the key.");
    }

    private static void write(Path file, byte[] key) throws IOException {
        byte[] text = Base64.getEncoder().encodeToString(key).getBytes(StandardCharsets.US_ASCII);
        try {
            Files.write(file, text, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            throw new IllegalStateException(file + " already exists; it is left as it was", e);
        }
    }
}
