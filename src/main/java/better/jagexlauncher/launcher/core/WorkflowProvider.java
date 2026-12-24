package better.jagexlauncher.launcher.core;

import java.util.Map;

/**
 * Adds workflow yamls to a one-shot {@code patch} or {@code install}, found with
 * {@link java.util.ServiceLoader}. A plugin that is added with {@code component add} implements
 * {@link ComponentProvider} instead, which has its own {@code workflowYamls}.
 */
public interface WorkflowProvider {

    /**
     * @param clientId   the client id being registered (datastore key + enum member source)
     * @param label      the dropdown/display label
     * @param installDir the directory the client launches from
     * @return zip entry name -&gt; yaml content to add to the datastore (e.g. {@code <clientId>.yaml})
     */
    Map<String, String> workflowYamls(String clientId, String label, String installDir);
}
