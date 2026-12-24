package better.jagexlauncher.launcher.core;

import java.nio.file.Path;
import java.util.Map;

/** What a plugin gets back for its {@link Question}s, and where it can put its files. */
public final class Answers {

    private final Map<String, String> values;
    private final Path folder;
    private final Path java;

    public Answers(Map<String, String> values, Path folder, Path java) {
        this.values = Map.copyOf(values);
        this.folder = folder;
        this.java = java;
    }

    /** The answer to the question {@code key}, or "" when there is none. */
    public String get(String key) {
        return values.getOrDefault(key, "");
    }

    /** A folder for this component only. The engine deletes it when the component is removed. Null while checking. */
    public Path folder() {
        return folder;
    }

    /** The folder of the Java that the installer brought, with {@code bin\javaw.exe} in it. It stays there after updates. */
    public Path java() {
        return java;
    }
}
