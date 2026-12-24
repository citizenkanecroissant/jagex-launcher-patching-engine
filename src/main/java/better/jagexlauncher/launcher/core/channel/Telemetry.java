package better.jagexlauncher.launcher.core.channel;

import java.util.List;
import better.jagexlauncher.launcher.core.Config;

/**
 * Reports to the maintainer that a launcher build needs a new ruleset, if they opted in: when NO
 * ruleset of the {@link PatchChannel} fits the current bundle, a small JSON report (bundle fingerprint, patcher
 * version, per-candidate failure reasons) is POSTed to {@code channel.telemetryUrl} so ruleset
 * fixes can be prioritised against real builds.
 *
 * <p>Hard rules: OFF unless a telemetry URL is configured (the URL is the opt-in), skipped
 * entirely under {@code --offline}, HTTPS-only, and every failure is swallowed — telemetry can
 * never affect patching. No payload is sent on success; nothing identifying beyond the bundle
 * sha256 fingerprint (a hash of the decrypted bundle text) is included.
 */
public final class Telemetry {

    private Telemetry() {}

    /** Telemetry endpoint ({@code channel.telemetryUrl} / sysprop / env); "" = disabled. */
    public static String telemetryUrl() {
        String v = System.getProperty("betterjagexlauncher.telemetryUrl");
        if (v == null || v.isEmpty()) {
            v = System.getenv("BETTERJAGEXLAUNCHER_TELEMETRY_URL");
        }
        if (v == null || v.isEmpty()) {
            v = Config.load().channelTelemetryUrl;
        }
        return v == null ? "" : v.trim();
    }

    /** Enabled = a URL is configured AND the network is not disabled. */
    public static boolean enabled() {
        return !telemetryUrl().isEmpty() && !PatchChannel.offline();
    }

    /**
     * Best-effort failure report over the real HTTPS fetcher. Never throws, never blocks for
     * long; a delivery failure is logged at most.
     *
     * @param bundleSha256 sha256 of the (decrypted) bundle that no ruleset fit
     * @param failures     rows of {candidate source, error message}, in attempt order
     */
    public static void report(String bundleSha256, List<String[]> failures) {
        try {
            if (!enabled()) {
                return;
            }
            report(bundleSha256, failures, PatchChannel.http());
        } catch (Exception e) {
            System.out.println("  telemetry: report skipped (" + e.getMessage() + ")");
        }
    }

    /** Test seam: same report with an injected {@link PatchChannel.Fetcher}. */
    public static void report(String bundleSha256, List<String[]> failures, PatchChannel.Fetcher fetcher) {
        try {
            if (!enabled() || fetcher == null) {
                return;
            }
            fetcher.post(telemetryUrl(), payload(bundleSha256, failures));
        } catch (Exception e) {
            System.out.println("  telemetry: delivery failed (" + e.getMessage() + "); ignored");
        }
    }

    /** The JSON payload; public for tests. */
    public static String payload(String bundleSha256, List<String[]> failures) {
        StringBuilder b = new StringBuilder();
        b.append("{\"ts\":").append(System.currentTimeMillis()).append(',');
        b.append("\"event\":\"ruleset-miss\",");
        b.append("\"patcherVersion\":").append(esc(SelfUpdate.currentVersion())).append(',');
        b.append("\"bundleSha256\":").append(esc(bundleSha256)).append(',');
        b.append("\"failures\":[");
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) {
                b.append(',');
            }
            String[] f = failures.get(i);
            String msg = f.length > 1 && f[1] != null ? f[1] : "";
            if (msg.length() > 300) {
                msg = msg.substring(0, 300) + "…";
            }
            b.append("{\"source\":").append(esc(f[0]))
                .append(",\"error\":").append(esc(msg)).append('}');
        }
        return b.append("]}").toString();
    }

    private static String esc(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }
}
