package better.jagexlauncher.launcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import better.jagexlauncher.launcher.core.Bytes;
import better.jagexlauncher.launcher.core.Datastore;
import better.jagexlauncher.launcher.core.Json;
import better.jagexlauncher.launcher.core.Reapply;

/**
 * A copy of a launcher in a folder of its own, with its own component records, for {@link UpdateMatrix} and
 * {@link DownloadMatrix}. The launcher's update is played by putting a stock launcher in place and then running exactly the
 * commands that the patched launcher has in its own update.
 */
final class LauncherCopy {

    /** What the update screen showed when everything was downloaded, and when the new launcher was made. */
    Map<String, Object> afterFetch = Map.of();
    Map<String, Object> afterPrepare = Map.of();
    /** For the commands: the engine's own address and key. */
    final Map<String, String> environment = new TreeMap<>();
    /** What the launcher fills in in the commands of its update. */
    final Map<String, String> update = new TreeMap<>();
    final Path dir;
    final Path exe;
    final Path components;
    final Path engine;
    final byte[] stock;
    private final String java;

    LauncherCopy(Path dir, byte[] stock, Path engine, String java) throws IOException {
        this.dir = dir;
        this.stock = stock;
        this.engine = engine;
        this.java = java;
        if (Files.exists(dir)) {
            deleteRecursively(dir);
        }
        exe = dir.resolve("Jagex Launcher/JagexLauncher.exe");
        components = dir.resolve("home/components");
        Files.createDirectories(exe.getParent());
        Files.write(exe, stock);
        update.put("SU_RELAUNCH_EXE", exe.toString());
    }

    /** What the launcher's update does to the exe. */
    void update() throws IOException {
        Files.write(exe, stock);
        Files.deleteIfExists(components.resolve("update.log"));
    }

    Path stored(String id) {
        return components.resolve("jars").resolve(id + ".jar");
    }

    /** The names of the engines in our folder. */
    List<String> engines() throws IOException {
        try (var files = Files.list(components)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.startsWith("launcher-patcher")).sorted()
                .collect(Collectors.toList());
        }
    }

    String log() throws IOException {
        Path log = components.resolve("update.log");
        return Files.exists(log) ? Files.readString(log) : "";
    }

    Map<String, byte[]> launcherFiles() throws Exception {
        return Datastore.readZip(Datastore.decryptZip(Datastore.splitBlob(Files.readAllBytes(exe))));
    }

    String page() throws Exception {
        Map<String, byte[]> files = launcherFiles();
        return new String(files.get(Datastore.findBundle(files)), StandardCharsets.UTF_8);
    }

    /** Whether the page has the marker that a rule adds, exactly once. */
    boolean has(String marker) throws Exception {
        String page = page();
        String comment = "/*" + marker + "*/";
        return page.contains(comment) && page.indexOf(comment) == page.lastIndexOf(comment);
    }

    /** The command of our step that adds the components; empty without one. */
    List<String> applyStep() throws Exception {
        return step("applyComponents", "applyRelaunch");
    }

    /** The command of our step that downloads new versions; empty without one. */
    List<String> fetchStep() throws Exception {
        return step("fetchComponents", "updateDownload");
    }

    /** The command that the launcher runs when it starts; empty without one. */
    List<String> checkStep() throws Exception {
        return step("checkComponents", "skipSelfUpdateCheck");
    }

    /** The command of our step that makes the new launcher; empty without one. */
    List<String> prepareStep() throws Exception {
        return step("prepareComponents", "closeForComponents");
    }

    // ---------------------------------------------------------------- the launcher's own download

    /** The other files of the launcher, as they are after the update. */
    static final Map<String, byte[]> NEW_FILES = Map.of("same.pak", bytes(1, 5_000_000), "changed.dll", bytes(2, 3_000_000),
        "locales/new.pak", bytes(3, 100_000));

    private static byte[] bytes(int seed, int size) {
        byte[] out = new byte[size];
        new Random(seed).nextBytes(out);
        return out;
    }

    Path download() {
        return dir.resolve("download");
    }

    Path metafile() {
        return dir.resolve("metafile/launcher-win.json");
    }

    boolean isReady() {
        return Files.exists(download().resolve("components-ready"));
    }

    /** What the launcher has done when our step runs: the pieces of the new version are there, but nothing is replaced. */
    void downloadLauncher() throws Exception {
        if (Files.exists(download())) {
            deleteRecursively(download());
        }
        Path folder = exe.getParent();
        Files.write(folder.resolve("same.pak"), NEW_FILES.get("same.pak"));
        Files.write(folder.resolve("changed.dll"), bytes(9, 3_000_000));
        Files.write(folder.resolve("obsolete.dll"), bytes(8, 1000));
        Files.deleteIfExists(folder.resolve("locales/new.pak"));
        Files.deleteIfExists(folder.resolve("started.txt"));
        Files.createDirectories(metafile().getParent());
        Files.writeString(metafile(), "{\"files\":[{\"name\":\"changed.dll\",\"size\":0},{\"name\":\"obsolete.dll\",\"size\":0}],"
            + "\"pad\":[],\"pieces\":{\"digests\":[]}}");
        Map<String, byte[]> files = new LinkedHashMap<>(new TreeMap<>(NEW_FILES));
        files.put("JagexLauncher.exe", stock);
        writePieces(files);
        update.put("SU_TARGET_DIR", folder + "\\");
        update.put("SU_UPDATE_DIR", download().toString());
        update.put("SU_METAFILE_PATH", metafile().toString());
        // Not the launcher itself: that would open on this PC.
        update.put("SU_RELAUNCH_EXE", System.getenv("SystemRoot") + "\\System32\\cmd.exe");
        update.put("SU_RELAUNCH_ARG", "/c \"echo started>> started.txt\"");
    }

    /** Pieces of at most 2.5 MB, in blocks of 4 MB. One piece of a file that does not change is not downloaded. */
    void writePieces(Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        List<String> names = new ArrayList<>();
        int same = 0;
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            if (file.getKey().equals("same.pak")) {
                same = all.size();
            }
            names.add("{\"name\":\"" + file.getKey() + "\",\"size\":" + file.getValue().length + "}");
            all.write(file.getValue());
        }
        byte[] data = all.toByteArray();
        List<String> pads = new ArrayList<>();
        List<String> digests = new ArrayList<>();
        int block = 4 * 1024 * 1024;
        int size = 2_500_000;
        for (int at = 0, i = 0; at < data.length; at += size, i++) {
            byte[] piece = Arrays.copyOfRange(data, at, Math.min(data.length, at + size));
            pads.add("{\"offset\":" + ((long) i * block + piece.length) + ",\"size\":" + (block - piece.length) + "}");
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(piece);
            digests.add("\"" + Base64.getEncoder().encodeToString(digest) + "\"");
            boolean onlySame = at >= same && at + size <= same + NEW_FILES.get("same.pak").length;
            if (!onlySame) {
                String hex = Bytes.hex(digest);
                Path file = download().resolve("pieces").resolve(hex.substring(0, 2)).resolve(hex + ".solidpiece");
                Files.createDirectories(file.getParent());
                Files.write(file, piece);
            }
        }
        byte[] list = ("{\"version\":\"test\",\"files\":[" + String.join(",", names) + "],\"pad\":[" + String.join(",", pads)
            + "],\"pieces\":{\"digests\":[" + String.join(",", digests) + "]}}").getBytes(StandardCharsets.UTF_8);
        Files.write(download().resolve("self-update.json"), list);
        update.put("SU_REMOTE_DIGEST", Bytes.sha256Hex(list));
    }

    /** Waits until the launcher was started and our folder is gone. */
    boolean waitForStart() throws Exception {
        for (int i = 0; i < 900 * Reapply.TIME_FACTOR; i++) {
            if (Files.exists(exe.resolveSibling("started.txt")) && !Files.exists(exe.resolveSibling("components-next"))) {
                Thread.sleep(300); // The program that did it stops now.
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /** Whether all files of the launcher, except the exe, are those of the new version, or all are the old ones. */
    boolean hasFiles(boolean updated) throws IOException {
        Path folder = exe.getParent();
        return Arrays.equals(NEW_FILES.get("same.pak"), Files.readAllBytes(folder.resolve("same.pak")))
            && Arrays.equals(updated ? NEW_FILES.get("changed.dll") : bytes(9, 3_000_000),
                Files.readAllBytes(folder.resolve("changed.dll")))
            && Files.exists(folder.resolve("obsolete.dll")) == !updated
            && Files.exists(folder.resolve("locales/new.pak")) == updated;
    }

    private List<String> step(String name, String next) throws Exception {
        String yaml = new String(launcherFiles().get("selfupdate.yaml"), StandardCharsets.UTF_8);
        Matcher step = Pattern.compile("(?m)^\\." + name + ":\\R  type: launch\\R  path: '(.*)'\\R  arguments: '(.*)'\\R")
            .matcher(yaml);
        List<String> command = new ArrayList<>();
        if (step.find() && Pattern.compile("- " + name + "\\R *- " + next).matcher(yaml).find()) {
            command.add(step.group(1).replace("''", "'"));
            String arguments = step.group(2).replace("''", "'").replace("{modulePath}", exe.toString())
                .replace("{updateDirectory}", download().toString());
            boolean ofApply = name.equals("applyComponents");
            for (Map.Entry<String, String> variable : update.entrySet()) {
                arguments = arguments.replace("{env:" + variable.getKey() + "}",
                    ofApply && variable.getKey().equals("SU_RELAUNCH_EXE") ? exe.toString() : variable.getValue());
            }
            Matcher argument = Pattern.compile("\"([^\"]*)\"|(\\S+)").matcher(arguments);
            while (argument.find()) {
                command.add(argument.group(1) != null ? argument.group(1) : argument.group(2));
            }
        }
        return command;
    }

    /** The update screen as it is now. */
    Map<String, Object> screen() throws IOException {
        return Json.object(Files.readString(components.resolve("update-screen.json")));
    }

    /** The states in {@code screen}, as {@code launcher=ok one=failed engine=}. */
    static String states(Map<String, Object> screen) {
        List<String> out = new ArrayList<>(List.of("launcher=" + screen.getOrDefault("launcherState", "")));
        for (Object plugin : (List<?>) screen.getOrDefault("plugins", List.of())) {
            out.add(((Map<?, ?>) plugin).get("id") + "=" + ((Map<?, ?>) plugin).get("state"));
        }
        out.add("engine=" + ((Map<?, ?>) screen.getOrDefault("engine", Map.of())).get("state"));
        return String.join(" ", out);
    }

    /** {@code component add} or {@code remove}, as an installer does it with its own engine and plugin. */
    int component(String action, String id, Path plugin) throws Exception {
        return run(List.of(java, "-Dbetterjagexlauncher.installDir=" + components.getParent(),
            "-Dbetterjagexlauncher.exe=" + exe, "-cp", plugin + ";" + engine,
            "better.jagexlauncher.launcher.LauncherPatcher", "component", action, id));
    }

    int run(List<String> command) throws Exception {
        if (command.isEmpty()) {
            return -1;
        }
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("output.txt").toFile()));
        // Here the engine looks for the installed launcher. A test must never find the real one, so this copy is that.
        builder.environment().put("ProgramFiles(x86)", dir.resolve("nothing").toString());
        builder.environment().put("ProgramFiles", dir.resolve("nothing").toString());
        builder.environment().put("LOCALAPPDATA", dir.toString());
        builder.environment().putAll(environment);
        Process process = builder.start();
        if (!process.waitFor(90L * Reapply.TIME_FACTOR, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return -1;
        }
        return process.exitValue();
    }

    // ---------------------------------------------------------------- plugins

    /** A rule that adds {@code marker} to the page, or one that does not fit. */
    static String rule(String marker, boolean fits) {
        String text = "/*" + marker + "*/";
        String where = fits ? "\"atEnd\":true,\"op\":\"insert-after\""
            : "\"pattern\":\"no-such-text\",\"op\":\"insert-after\"";
        return "{\"id\":\"" + marker + "\",\"marker\":\"" + text + "\"," + where + ",\"template\":\"\\n" + text + "\"}";
    }

    /** A ruleset with one such rule. */
    static String ruleset(int version, String marker, boolean fits) {
        return "{\"schemaVersion\":1,\"rulesetVersion\":" + version + ",\"rules\":[" + rule(marker, fits) + "]}";
    }

    /**
     * Makes a plugin. It is compiled for Java 11, like the real ones.
     *
     * @param file the name of the jar
     * @param version the version of the jar, or null
     * @param methods the methods of its {@code ComponentProvider}, besides {@code id()} and {@code label()}
     */
    Path plugin(String file, String id, String version, String methods) throws Exception {
        Path jar = dir.resolve("plugins").resolve(file + ".jar");
        if (Files.exists(jar)) {
            return jar;
        }
        String name = "TestPlugin_" + id;
        String code = "public class " + name + " implements better.jagexlauncher.launcher.core.ComponentProvider {\n"
            + "  public String id() { return \"" + id + "\"; }\n"
            + "  public String label() { return \"" + id + "\"; }\n" + methods + "}\n";
        Path classes = Files.createDirectories(dir.resolve("classes").resolve(file));
        compile(Map.of(name, code), engine.toString(), classes);
        Files.createDirectories(jar.getParent());
        jar(jar, version, classes, Map.of("META-INF/services/better.jagexlauncher.launcher.core.ComponentProvider",
            name.getBytes(StandardCharsets.UTF_8)));
        return jar;
    }

    /** The method {@code name} that returns {@code value}. */
    static String returns(String name, String value) {
        return "  public String " + name + "() { return \"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"; }\n";
    }

    static void compile(Map<String, String> sources, String classpath, Path to) {
        List<SimpleJavaFileObject> files = new ArrayList<>();
        sources.forEach((name, code) -> files.add(new SimpleJavaFileObject(
                URI.create("string:///" + name.replace('.', '/') + ".java"), SimpleJavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        }));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (!compiler.getTask(null, null, null, List.of("--release", "11", "-nowarn", "-cp", classpath, "-d", to.toString()),
                null, files).call()) {
            throw new IllegalStateException("could not compile " + sources.keySet());
        }
    }

    static void jar(Path jar, String version, Path classes, Map<String, byte[]> resources) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (version != null) {
            manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        }
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest); var walk = Files.walk(classes)) {
            for (Map.Entry<String, byte[]> resource : resources.entrySet()) {
                out.putNextEntry(new JarEntry(resource.getKey()));
                out.write(resource.getValue());
            }
            for (Path file : walk.filter(Files::isRegularFile).collect(Collectors.toList())) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
            }
        }
    }

    static void deleteRecursively(Path folder) throws IOException {
        List<Path> all;
        try (var walk = Files.walk(folder)) {
            all = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path p : all) {
            Files.delete(p);
        }
    }
}
