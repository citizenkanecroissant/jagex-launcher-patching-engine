package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.Updates;

/**
 * The rulesets a component can be added with. Most launcher updates that break a component only need a new ruleset, so
 * those are released on their own, and tried before the one in the component's jar.
 */
final class Rulesets {

    /** One ruleset. */
    static final class Ruleset {
        final String name;
        final String text;
        final int version;
        final boolean downloaded;

        Ruleset(String name, String text, boolean downloaded) {
            this.name = name;
            this.text = text;
            this.version = versionOf(text);
            this.downloaded = downloaded;
        }

        String sha256() {
            return Bytes.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The last downloaded ruleset that worked, for each component. */
    private final Path dir;
    private final Path components;

    Rulesets(Path components) {
        this.components = components;
        this.dir = components.resolve("rules");
    }

    /**
     * The rulesets to try for {@code c}, best first: the released ones, newest first, then the last one that worked,
     * then its own. Of two with the same version, the one for exactly this launcher comes first. Ones for another launcher,
     * and ones that are not newer than its own, are left out. Empty when the component has no rules.
     *
     * @param page the checksum of the stock launcher's page, or null for the rulesets of all launchers
     * @param pluginVersion the version of the component's jar
     */
    List<Ruleset> of(ComponentProvider c, String page, String pluginVersion) {
        List<Ruleset> out = new ArrayList<>();
        String text = c.rulesetJson();
        if (text == null || text.isEmpty()) {
            return out;
        }
        Ruleset own = new Ruleset("its own ruleset", text, false);
        String version = c.engineRules() ? SelfUpdate.currentVersion() : pluginVersion;
        List<Ruleset> any = new ArrayList<>();
        for (Map.Entry<PatchChannel.Entry, String> e : Updates.rulesets(sourceOf(c)).entrySet()) {
            PatchChannel.Entry entry = e.getKey();
            if (entry.minPluginVersion != null && SelfUpdate.compareVersions(version, entry.minPluginVersion) < 0) {
                System.out.println("component: ruleset v" + entry.rulesetVersion + " needs '" + c.id() + "' "
                    + entry.minPluginVersion);
            } else if (entry.any || page == null || page.equalsIgnoreCase(entry.bundleSha256)) {
                add(entry.any ? any : out, "downloaded ruleset v" + entry.rulesetVersion, e.getValue(), own);
            }
        }
        out.addAll(any);
        out.sort((a, b) -> Integer.compare(b.version, a.version));
        Path last = lastGood(c.id());
        if (Files.isRegularFile(last)) {
            try {
                add(out, "the last ruleset that worked", new String(Files.readAllBytes(last), StandardCharsets.UTF_8), own);
            } catch (IOException e) {
                System.out.println("component: could not read " + last + " (" + e + ")");
            }
        }
        out.add(own);
        return out;
    }

    private static void add(List<Ruleset> to, String name, String text, Ruleset own) {
        try {
            Ruleset ruleset = new Ruleset(name, text, true);
            if (ruleset.version > own.version && to.stream().noneMatch(r -> r.text.equals(text))) {
                to.add(ruleset);
            }
        } catch (RuntimeException e) {
            System.out.println("component: " + name + " cannot be read (" + e.getMessage() + ")");
        }
    }

    private Updates.Source sourceOf(ComponentProvider c) {
        return c.engineRules() ? Updates.engineSource(components)
            : Updates.source(components, c.updateUrl(), c.updateKey());
    }

    private Path lastGood(String id) {
        return dir.resolve(id + ".json");
    }

    /** Remembers what {@code id} was added with, when that was downloaded. */
    void worked(String id, Ruleset ruleset) {
        if (ruleset.downloaded) {
            try {
                Updates.store(lastGood(id), ruleset.text.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                System.out.println("component: could not store the ruleset of '" + id + "' (" + e + ")");
            }
        }
    }

    void forget(String id) throws IOException {
        Files.deleteIfExists(lastGood(id));
    }

    private static int versionOf(String text) {
        Object version = Json.object(text).get("rulesetVersion");
        return version instanceof Number ? ((Number) version).intValue() : 0;
    }
}
