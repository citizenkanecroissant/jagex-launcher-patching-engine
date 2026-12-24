package better.jagexlauncher.launcher;

import java.util.LinkedHashMap;
import java.util.Map;
import better.jagexlauncher.launcher.core.WorkflowProvider;

/**
 * Adds {@code <clientId>.yaml} in the one-shot patches of {@link ContainerMatrix}. The engine has no
 * provider of its own, and without that yaml it cannot tell that a launcher already has the client.
 */
public final class TestWorkflowProvider implements WorkflowProvider {

    @Override
    public Map<String, String> workflowYamls(String clientId, String label, String installDir) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put(clientId + ".yaml",
            "# test-fixture workflow yaml (engine verification runs only)\n"
                + "name: " + label + "\n"
                + "install_dir: " + installDir + "\n");
        return out;
    }
}
