package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tells the player that a plugin waits for a fix. The launcher shows it with its own notifications, at every start until the
 * plugin is back: then this is not in the launcher any more.
 */
final class Notices {

    private static final String RULES = "plugin-notice.json";

    private final List<Object> notices = new ArrayList<>();

    void add(String text) {
        notices.add(text);
    }

    /** {@code data} with these notices, or {@code data} itself when there are none or this launcher cannot show them. */
    byte[] addTo(byte[] data) throws Exception {
        if (notices.isEmpty()) {
            return data;
        }
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        String page = Datastore.findBundle(entries);
        String js = new String(entries.get(page), StandardCharsets.UTF_8);
        String changed = addTo(js);
        if (changed.equals(js)) {
            return data;
        }
        entries.put(page, changed.getBytes(StandardCharsets.UTF_8));
        return Bytes.concat(blob.prefix, Datastore.encryptBlob(blob, Datastore.writeZip(entries)));
    }

    String addTo(String js) {
        // In a rule's template a $ stands for a part of what was found.
        String json = Json.write(notices).replace("$", "\\u0024").replace("{{", "{ {");
        return RuleEngine.apply(js, RulesRepository.parseRules(RulesRepository.loadText(RULES)), Map.of("notices", json),
            new StringBuilder());
    }
}
