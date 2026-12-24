package better.jagexlauncher.launcher.core.channel;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import better.jagexlauncher.launcher.core.Json;

/**
 * The plugins that the installer offers. The list is {@code plugins.json} in the engine's repository. A release puts it in
 * the engine's signed manifest, so the installer has no names in it and always shows the newest list.
 */
public final class PluginList {

    static final String FILE = "plugins.json";
    private static final String SECTION = "plugins";

    private PluginList() {}

    /** A plugin that can be installed. */
    public static final class Plugin {
        public final String id;
        public final String name;
        public final String description;
        /** What adding it again does. Empty when it can be installed only once. */
        public final String addAgain;
        final String url;
        /** Empty: the engine's own. */
        final String key;

        Plugin(String id, String name, String description, String addAgain, String url, String key) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.addAgain = addAgain;
            this.url = url;
            this.key = key;
        }

        /** Where its releases are. Null when they cannot be checked. */
        public Updates.Source source(Path components) {
            byte[] own = ManifestSigner.publicKey();
            return Updates.source(components, url,
                !key.isEmpty() || own == null ? key : Base64.getEncoder().encodeToString(own));
        }
    }

    /** The plugins in {@code json}, a {@code plugins.json} or a manifest. An entry that is not right is a mistake of ours. */
    static List<Plugin> parse(String json) {
        List<Plugin> out = new ArrayList<>();
        Object section = Json.object(json).get(SECTION);
        if (section == null) {
            return out;
        }
        if (!(section instanceof List)) {
            throw new IllegalStateException("\"" + SECTION + "\" is not a list");
        }
        for (Object o : (List<?>) section) {
            Map<?, ?> e = o instanceof Map ? (Map<?, ?>) o : Map.of();
            Plugin p = new Plugin(text(e, "id"), text(e, "name"), text(e, "description"), text(e, "addAgain"), text(e, "url"),
                text(e, "key"));
            if (!p.id.matches("[A-Za-z0-9_.-]+") || p.name.isEmpty() || p.url.isEmpty()
                    || out.stream().anyMatch(before -> before.id.equals(p.id))) {
                throw new IllegalStateException("not a correct plugin in the list: " + e);
            }
            out.add(p);
        }
        return out;
    }

    private static String text(Map<?, ?> entry, String name) {
        Object value = entry.get(name);
        return value instanceof String ? ((String) value).replaceAll("\\s+", " ").trim() : "";
    }

    /** Puts the list from the engine's jar in {@code manifest}. */
    static void addTo(Map<String, Object> manifest, String json) {
        for (Plugin p : parse(json)) {
            if (!p.url.startsWith("https://")) {
                throw new IllegalStateException("clients only download over https: " + p.url);
            }
            if (!p.key.isEmpty()) {
                Base64.getDecoder().decode(p.key);
            }
        }
        manifest.put(SECTION, new LinkedHashMap<>(Json.object(json)).get(SECTION));
    }
}
