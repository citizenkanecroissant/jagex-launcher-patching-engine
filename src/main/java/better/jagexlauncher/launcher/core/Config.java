package better.jagexlauncher.launcher.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The engine's settings and the client's identity. Later sources win: the bundled
 * launcher-patcher.properties, a file of the same name beside the engine jar, and for the identity
 * {@code -Dbetterjagexlauncher.client.id} and {@code .label}.
 */
public final class Config {

    public final String clientId;
    public final String label;
    public final String anchorMember;
    public final String anchorId;
    public final List<String> siblingClients;
    public final int shortCodeMaxLen;
    /** Manifest URL of the ruleset channel; "" = no channel. */
    public final String channelUrl;
    /** Manifest cache TTL in hours (default 6). */
    public final String channelTtlHours;
    /** Channel cache dir override; "" = ~/.betterjagexlauncher/patch-channel. */
    public final String channelCacheDir;
    /** Public key that manifests must be signed for; "" = see {@link better.jagexlauncher.launcher.core.channel.ManifestSigner}. */
    public final String channelSigningKey;
    /** Where to report that no ruleset fits; "" = disabled. */
    public final String channelTelemetryUrl;

    private Config(Properties p) {
        // No default identity: the engine belongs to no client.
        this.clientId = p.getProperty("client.id", "");
        this.label = p.getProperty("client.label", "");
        this.anchorMember = p.getProperty("spa.anchor.member", "OSRS_EHC");
        this.anchorId = p.getProperty("spa.anchor.id", "osrs_ehc");
        this.siblingClients = splitCsv(
            p.getProperty("spa.siblingClients", "osrs_runelite,osrs_ehc,osrs_hdos,rs_nxt"));
        this.shortCodeMaxLen = Integer.parseInt(p.getProperty("spa.shortCodeMaxLen", "4").trim());
        this.channelUrl = p.getProperty("channel.url", "").trim();
        this.channelTtlHours = p.getProperty("channel.ttlHours", "6").trim();
        this.channelCacheDir = p.getProperty("channel.cacheDir", "").trim();
        this.channelSigningKey = p.getProperty("channel.signingKey", "").trim();
        this.channelTelemetryUrl = p.getProperty("channel.telemetryUrl", "").trim();
    }

    public static Config load() {
        Properties p = new Properties();
        try (InputStream in = Config.class.getResourceAsStream("/launcher-patcher.properties")) {
            if (in != null) {
                p.load(in);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read launcher-patcher.properties", e);
        }
        // A client's folder has this file beside the engine jar, with client.id and client.label.
        File jarDir = jarDirectory();
        if (jarDir != null) {
            File overlay = new File(jarDir, "launcher-patcher.properties");
            if (overlay.isFile()) {
                try (InputStream in = new FileInputStream(overlay)) {
                    p.load(in);
                } catch (IOException e) {
                    throw new UncheckedIOException("failed to read " + overlay, e);
                }
            }
        }
        for (String key : new String[] {"client.id", "client.label"}) {
            String v = System.getProperty("betterjagexlauncher." + key);
            if (v != null && !v.trim().isEmpty()) {
                p.setProperty(key, v.trim());
            }
        }
        return new Config(p);
    }

    /** Directory of the jar/classes this Config came from, or null when not resolvable. */
    private static File jarDirectory() {
        try {
            String path = Config.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
            File f = new File(path);
            return f.isDirectory() ? f : f.getParentFile();
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> splitCsv(String csv) {
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }
}
