package better.jagexlauncher.launcher;

import java.util.Map;
import better.jagexlauncher.launcher.core.ComponentProvider;
import better.jagexlauncher.launcher.core.RulesRepository;

/** A client component for {@link ContainerMatrix}: the bundled ruleset, one yaml and no registry entries. */
public final class TestComponentProvider implements ComponentProvider {

    static final String ID = "test-client";
    /** System property that makes the ruleset miss, as after a launcher update that moved an anchor. */
    static final String BROKEN = "betterjagexlauncher.test.brokenRuleset";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String clientId() {
        return "exampleclient";
    }

    @Override
    public String label() {
        return "ExampleClient";
    }

    @Override
    public String rulesetJson() {
        if (Boolean.getBoolean(BROKEN)) {
            return "{\"schemaVersion\":1,\"rulesetVersion\":1,\"rules\":[{\"id\":\"missing\","
                + "\"pattern\":\"no-such-anchor\",\"op\":\"insert-after\",\"template\":\"x\"}]}";
        }
        return RulesRepository.loadText(RulesRepository.DEFAULT_RESOURCE);
    }

    @Override
    public Map<String, String> workflowYamls(String clientId, String label, String installDir) {
        return Map.of(clientId + ".yaml", "install_dir: " + installDir + "\n");
    }
}
