package better.jagexlauncher.launcher.core;

import java.util.Map;

/**
 * One registry key with its values: written when a component is added, deleted when it is removed. See
 * {@link ComponentProvider#registryEntries()}.
 */
public final class RegistryEntry {
    public final String hive;     // HKCU | HKLM
    public final String subkey;   // e.g. SOFTWARE\Jagex\JagexLauncher\ExampleClient
    public final Map<String, String> values; // name -> "dword:1" / "string:path"

    public RegistryEntry(String hive, String subkey, Map<String, String> values) {
        this.hive = hive;
        this.subkey = subkey;
        this.values = values;
    }
}
