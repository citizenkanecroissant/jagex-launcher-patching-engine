package better.jagexlauncher.launcher.core.spa;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.Config;
import better.jagexlauncher.launcher.core.Rule;
import better.jagexlauncher.launcher.core.RuleEngine;
import better.jagexlauncher.launcher.core.RulesRepository;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.Telemetry;

/**
 * Applies the best fitting ruleset to the launcher's page in a one-shot {@code patch} or {@code install}:
 * from the {@link PatchChannel} when one is configured, else the bundled one. Components do not come
 * through here; they bring their own ruleset.
 */
public final class SpaPatcher {

    public final String clientId;
    public final String label;
    public final String member;
    public final String installDir;
    public final Config config;

    public SpaPatcher(String clientId, String label, String member, String installDir, Config config) {
        this.clientId = clientId;
        this.label = label;
        this.member = member;
        this.installDir = installDir;
        this.config = config;
    }

    /**
     * Returns {@code js} with the first ruleset applied that fits, in the order of
     * {@link PatchChannel#candidates}. Throws when none fits.
     */
    public String inject(String js) {
        RulesRepository.requireValidClientId(clientId);
        String fingerprint = Bytes.sha256Hex(js.getBytes(StandardCharsets.UTF_8));
        List<PatchChannel.Candidate> candidates = PatchChannel.candidates(fingerprint);
        var vars = RulesRepository.vars(clientId, label, config);
        Exception last = null;
        List<String[]> failures = new ArrayList<>();
        for (PatchChannel.Candidate c : candidates) {
            StringBuilder log = new StringBuilder();
            try {
                String patched = RuleEngine.apply(js, c.rules, vars, log);
                System.out.println("  ruleset: " + c.source + (candidates.size() > 1
                        ? " (" + (candidates.indexOf(c) + 1) + " of " + candidates.size() + ")" : ""));
                System.out.println("  derived edits: " + log);
                // Kept as a fallback for when a later ruleset from the channel does not fit.
                if ("remote".equals(c.source) && c.text != null) {
                    PatchChannel.recordLastGood(c.text);
                }
                return patched;
            } catch (Exception e) {
                System.out.println("  ruleset " + c.source + " does not fit: " + e.getMessage());
                failures.add(new String[]{c.source, String.valueOf(e.getMessage())});
                last = e;
            }
        }
        Telemetry.report(fingerprint, failures);
        throw new IllegalStateException("no ruleset fits this launcher build (tried "
            + candidates.size() + "); leaving the launcher pristine", last);
    }

    /**
     * Array literal of the OSRS client ids, anchored on the configured id. The trailing entries use a
     * looser id pattern so the array is still recognised when a plugin has added a non-osrs id
     * (e.g. {@code "exampleclient"}); on a fresh launcher every entry is an {@code osrs_*} id, so it matches
     * the same text. Only for reading (the clients-array RULE does the edit).
     */
    public static Pattern clientsArrayPattern(Config cfg) {
        String id = cfg.anchorId;
        return Pattern.compile("\\[(?:\"osrs_[a-z]+\",)*\"" + id + "\"(?:,\"[A-Za-z0-9_$]+\")*\\]");
    }
}
