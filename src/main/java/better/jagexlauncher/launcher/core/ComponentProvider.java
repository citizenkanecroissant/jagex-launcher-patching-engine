package better.jagexlauncher.launcher.core;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * One feature that can be added to the launcher, such as a client or multi-account support. A plugin is a
 * jar that implements this interface and names the class in {@code META-INF/services}, where
 * {@link ComponentManager} finds it with {@link java.util.ServiceLoader}. The engine has no components of
 * its own. "Writing a plugin" in README.md has an example.
 */
public interface ComponentProvider {

    /** Id under which the component is added, recorded and removed, e.g. {@code "exampleclient"}. Must never change. */
    String id();

    /**
     * The game client id this component registers: {@code {{clientId}}} / {@code {{member}}} in the
     * ruleset and the name of its workflow yaml. The ruleset injects it as a bare JavaScript name, so
     * it must be a valid identifier. Override it when {@link #id()} is not the client's own id.
     */
    default String clientId() {
        return id();
    }

    /** The name users see; for a client, in the launcher's client list. */
    String label();

    /** Short description shown in {@code component list}. */
    default String description() {
        return "";
    }

    /** Components are applied in this order, lowest first. */
    default int order() {
        return 100;
    }

    /**
     * The ruleset JSON text. With null, nothing in the launcher changes, also not by {@link #workflowYamls}
     * and {@link #postApply}. The engine parses it via
     * {@link RulesRepository#parseRules} and applies it with {@link RuleEngine}. Placeholders
     * {@code {{clientId}}}, {@code {{label}}}, etc. are filled in.
     */
    default String rulesetJson() {
        return null;
    }

    /**
     * Workflow yaml entries contributed to the datastore ZIP (e.g. {@code <clientId>.yaml}).
     * @param clientId   the client id being registered
     * @param label      the dropdown/display label
     * @param installDir the directory the client launches from
     * @return zip entry name -> yaml content; empty map if no yaml needed
     */
    default Map<String, String> workflowYamls(String clientId, String label, String installDir) {
        return Collections.emptyMap();
    }

    /**
     * Registry entries this component writes on apply / deletes on remove. Each entry is
     * {@code {hive, subkey, values}} where values is {@code name -> "dword:1"} or {@code "string:path"}.
     * {@code {installDir}} in a value is replaced with the directory the client is installed in.
     * The engine uses {@link Registry} to write/delete them. Empty list if no registry needed.
     */
    default List<RegistryEntry> registryEntries() {
        return Collections.emptyList();
    }

    /**
     * More placeholders for the ruleset, besides the standard ones such as {@code {{clientId}}} and
     * {@code {{label}}}.
     */
    default Map<String, String> vars() {
        return Collections.emptyMap();
    }

    /**
     * Whether {@link #rulesetJson()} is the engine's own ruleset for clients. The component then also gets the newer
     * versions of that ruleset that are released with the engine.
     */
    default boolean engineRules() {
        return false;
    }

    /**
     * The address of the manifest with new versions of this plugin and its rulesets, or null when it does not update
     * itself. Usually {@code https://github.com/<owner>/<repository>/releases/latest/download/manifest.json}.
     */
    default String updateUrl() {
        return null;
    }

    /** The public key, in base64, that the manifest must be signed with. Without one there are no updates. */
    default String updateKey() {
        return null;
    }

    /**
     * What the installer must ask the user first. With other answers {@link #configure} gives another component, so such a plugin
     * can be installed more than once. Only when its jar says so, with {@code Plugin-Add-Again} in its manifest.
     *
     * <p>The answers are used again for new versions of the plugin. A new version with a required question that has no answer yet
     * waits until the user runs the installer.
     */
    default List<Question> questions() {
        return Collections.emptyList();
    }

    /**
     * What is wrong with the answers, in words for the user, or null. The engine has checked by then that nothing required is
     * missing, that files exist, and that a choice is one of the choices.
     */
    default String check(Answers answers) throws Exception {
        return null;
    }

    /**
     * The component for these answers. Its {@link #id()} must be another one than the plugin's, and always the same for the same
     * answers. Only for a plugin with {@link #questions()}. Must not fail: the component could not even be removed then.
     */
    default ComponentProvider configure(Answers answers) {
        return this;
    }

    /**
     * Makes the files that this component needs in {@link Answers#folder()}. Called before it is added, and again for a new
     * version. The launcher may go back to the version before, so do not break the files for that one.
     */
    default void prepare() throws Exception {
    }

    /**
     * Changes other files of the launcher than the page the ruleset is for. Called after the ruleset is
     * applied and before the files are encrypted again.
     *
     * @param entries the launcher's files by name; change them in place
     * @throws Exception to stop: the launcher is then left as it was
     */
    default void postApply(Map<String, byte[]> entries) throws Exception {
    }
}
