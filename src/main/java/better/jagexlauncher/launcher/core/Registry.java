package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes and deletes the registry entries of components, the only registry access in the engine. Uses
 * {@code reg.exe}, so that no native library is needed. Failures are reported but never fatal.
 */
public final class Registry {

    private Registry() {}

    /** Writes (or overwrites) the entries: creates the key, then each {@code type:value}. */
    public static void write(RegistryEntry entry) {
        String key = entry.hive + "\\" + entry.subkey;
        try {
            exec("reg", "add", "\"" + key + "\"", "/f");
            for (Map.Entry<String, String> e : entry.values.entrySet()) {
                // value string is "dword:1" or "string:path"; split on the first colon.
                int i = e.getValue().indexOf(':');
                String type = i > 0 ? e.getValue().substring(0, i) : "string";
                String data = i > 0 ? e.getValue().substring(i + 1) : e.getValue();
                exec("reg", "add", "\"" + key + "\"", "/v", e.getKey(), "/t", regType(type), "/d", "\"" + data + "\"", "/f");
            }
            System.out.println("  registry: wrote " + key + " (" + entry.values.size() + " value(s))");
        } catch (Exception ex) {
            System.out.println("  registry: could not write " + key + " (" + ex.getMessage() + "); skipped");
        }
    }

    /** Maps a {@link RegistryEntry} value type to the name reg.exe expects. */
    private static String regType(String type) {
        switch (type) {
            case "dword":
                return "REG_DWORD";
            case "string":
                return "REG_SZ";
            default:
                throw new IllegalArgumentException("unknown registry value type '" + type + "'");
        }
    }

    /** Deletes the key if present (component removal). Absent key is a no-op. */
    public static void delete(RegistryEntry entry) {
        String key = entry.hive + "\\" + entry.subkey;
        try {
            exec("reg", "delete", "\"" + key + "\"", "/f");
            System.out.println("  registry: deleted " + key);
        } catch (Exception ex) {
            System.out.println("  registry: could not delete " + key + " (maybe absent); skipped");
        }
    }

    /** Reads one value (returns null when absent). */
    public static String read(String hive, String subkey, String valueName) {
        try {
            java.io.StringReader sr = new java.io.StringReader("");
            Process p = new ProcessBuilder("reg", "query", "\"" + hive + "\\" + subkey + "\"",
                    "/v", valueName).start();
            String out = readAll(p);
            int code = p.waitFor();
            if (code != 0) {
                return null;
            }
            // reg query prints "    ValueName    REG_SZ    Data"
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.startsWith(valueName)) {
                    String[] parts = t.split("\\s{2,}", 3);
                    return parts.length >= 3 ? parts[2] : "";
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readAll(Process p) throws IOException {
        StringBuilder b = new StringBuilder();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream()))) {
            String l;
            while ((l = r.readLine()) != null) {
                b.append(l).append('\n');
            }
        }
        return b.toString();
    }

    private static void exec(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).start();
        // Drain both streams so the child never blocks on a full pipe.
        try (java.io.InputStream is = p.getInputStream()) {
            is.readAllBytes();
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("exit " + code);
        }
    }
}
