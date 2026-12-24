package better.jagexlauncher.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;
import better.jagexlauncher.launcher.core.channel.SigningKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Makes releases with release.sh. The file {@code release/gh} stands in for GitHub. */
class ReleaseScriptTest {

    private static final Path BASH = Path.of(String.valueOf(System.getenv("ProgramFiles")), "Git", "bin", "bash.exe");
    private static final String REPO = "owner/engine";

    @TempDir
    Path dir;
    private Path releases;
    private Path engine;
    private Path classes;
    private String privateKey;
    private String installer = "";
    private String branch = "refs/heads/main";
    private String output;

    @BeforeEach
    void anEngineWithItsAddressAndKey() throws Exception {
        assumeTrue(Files.isRegularFile(BASH), "needs Git for Windows");
        SigningKey.create(dir.resolve("key"));
        privateKey = Files.readString(dir.resolve("key/signing-key.private"));
        releases = Files.createDirectories(dir.resolve("releases"));
        engine = dir.resolve("engine");
        copy(Path.of("src/main/scripts/release.sh"), engine.resolve("src/main/scripts/release.sh"));
        copy(Path.of("src/test/resources/release/gh"), dir.resolve("bin/gh"));
        classes = dir.resolve("classes");
        Path built = Path.of("target/classes");
        try (var walk = Files.walk(built)) {
            for (Path file : walk.filter(Files::isRegularFile).collect(Collectors.toList())) {
                copy(file, classes.resolve(built.relativize(file).toString()));
            }
        }
        Files.writeString(classes.resolve("launcher-patcher.properties"),
            "channel.url=https://github.com/" + REPO + "/releases/latest/download/manifest.json\nchannel.signingKey="
                + Files.readString(dir.resolve("key/signing-key.public")) + "\n");
    }

    @Test
    void releasesOneAfterTheOther() throws Exception {
        Path first = build("0.0.1");
        assertEquals(0, release("check"), output);
        assertEquals(0, release("publishComponent", first.toString()), output);
        assertEquals(List.of("launcher-patcher-0.0.1.jar", "manifest.json", "manifest.json.sig"), files("v0.0.1"));
        assertEquals(1, release("check"), output);
        assertTrue(output.contains("there is a draft release already, v0.0.1"), output);
        publish("v0.0.1");

        Path rules = Files.writeString(engine.resolve("rules.json"), "{\"schemaVersion\":1,\"rulesetVersion\":4,\"rules\":[]}");
        assertEquals(0, release("publishRule", rules.toString(), "--fingerprint=", "--jar=" + first), output);
        assertEquals(List.of("manifest.json", "manifest.json.sig", "rules-v4.json"), files("rules-v4"));
        publish("rules-v4");
        String manifest = Files.readString(releases.resolve("rules-v4/manifest.json"));
        assertTrue(manifest.contains("https://github.com/" + REPO + "/releases/download/v0.0.1/launcher-patcher-0.0.1.jar")
            && manifest.contains("https://github.com/" + REPO + "/releases/download/rules-v4/rules-v4.json"), manifest);

        assertEquals(1, release("publishComponent", first.toString()), output);
        assertTrue(output.contains("not higher"), output);
        // As when the tag exists, but the manifest does not have the version.
        Files.writeString(releases.resolve("order"), "v0.0.2\nv0.0.1\nrules-v4\n");
        Files.createDirectories(releases.resolve("v0.0.2"));
        assertEquals(1, release("publishComponent", build("0.0.2").toString()), output);
        assertTrue(output.contains("v0.0.2 exists already"), output);
    }

    @Test
    void theLatestReleaseAlwaysHasTheInstaller() throws Exception {
        Path setup = dir.resolve("a folder/BetterJagexLauncherSetup.exe");
        installer = setup.toString().replace('\\', '/');
        Path first = build("0.0.1");
        assertEquals(1, release("publishComponent", first.toString()), output);
        assertTrue(output.contains("there is no installer at"), output);
        Files.createDirectories(setup.getParent());
        Files.writeString(setup, "the installer");
        assertEquals(0, release("publishComponent", first.toString()), output);
        assertEquals(List.of("BetterJagexLauncherSetup.exe", "launcher-patcher-0.0.1.jar", "manifest.json", "manifest.json.sig"),
            files("v0.0.1"));
        publish("v0.0.1");

        installer = "";
        for (int version = 4; version <= 5; version++) {
            Path rules = Files.writeString(engine.resolve("rules.json"),
                "{\"schemaVersion\":1,\"rulesetVersion\":" + version + ",\"rules\":[]}");
            assertEquals(0, release("publishRule", rules.toString(), "--jar=" + first), output);
            assertEquals("the installer", Files.readString(releases.resolve("rules-v" + version + "/BetterJagexLauncherSetup.exe")));
            publish("rules-v" + version);
        }
    }

    @Test
    void whatIsNotRightStopsIt() throws Exception {
        branch = "refs/heads/other";
        assertEquals(1, release("check"), output);
        branch = "refs/heads/main";
        SigningKey.create(dir.resolve("other"));
        String right = privateKey;
        privateKey = Files.readString(dir.resolve("other/signing-key.private"));
        assertEquals(1, release("publishComponent", build("0.0.1").toString()), output);
        assertTrue(output.contains("does not belong"), output);
        assertFalse(output.contains(privateKey.substring(100, 140)) || output.contains(right.substring(100, 140)));
        privateKey = "";
        assertEquals(1, release("check"), output);
        assertTrue(output.contains("is not set"), output);
        try (var made = Files.list(releases)) {
            assertEquals(List.of("order"), made.map(f -> f.getFileName().toString()).collect(Collectors.toList()));
        }
    }

    // ----------------------------------------------------------------

    /** The engine as version {@code version}, where release.sh looks for it. */
    private Path build(String version) throws Exception {
        Path target = Files.createDirectories(engine.resolve("target"));
        try (var old = Files.newDirectoryStream(target, "*.jar")) {
            for (Path jar : old) {
                Files.delete(jar);
            }
        }
        Path jar = target.resolve("launcher-patcher-" + version + ".jar");
        Path manifest = Files.writeString(dir.resolve("manifest.txt"), "Main-Class: " + LauncherPatcher.class.getName()
            + "\nImplementation-Version: " + version + "\n");
        assertEquals(0, ToolProvider.findFirst("jar").orElseThrow().run(System.out, System.err, "cfm", jar.toString(),
            manifest.toString(), "-C", classes.toString(), "."));
        return jar;
    }

    private int release(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(BASH.toString(), "src/main/scripts/release.sh"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(engine.toFile()).redirectErrorStream(true)
            .redirectOutput(dir.resolve("output.txt").toFile());
        Map<String, String> environment = builder.environment();
        String path = environment.keySet().stream().filter("PATH"::equalsIgnoreCase).findFirst().orElse("PATH");
        environment.put(path, dir.resolve("bin") + ";" + Path.of(System.getProperty("java.home"), "bin") + ";"
            + environment.get(path));
        environment.putAll(Map.of("GH_TOKEN", "none", "GH_REPO", REPO, "GITHUB_REF", branch, "GITHUB_SHA", "0".repeat(40),
            "RELEASES", releases.toString().replace('\\', '/'), "BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY", privateKey));
        environment.put("INSTALLER", installer);
        environment.remove("GITHUB_STEP_SUMMARY");
        Process process = builder.start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "release.sh takes too long");
        output = Files.readString(dir.resolve("output.txt"));
        return process.exitValue();
    }

    private void publish(String tag) throws Exception {
        Files.delete(releases.resolve(tag).resolve(".draft"));
    }

    private List<String> files(String tag) throws Exception {
        try (var files = Files.list(releases.resolve(tag))) {
            return files.map(f -> f.getFileName().toString()).filter(f -> !f.equals(".draft")).sorted()
                .collect(Collectors.toList());
        }
    }

    private static void copy(Path from, Path to) throws Exception {
        Files.createDirectories(to.getParent());
        Files.copy(from, to);
    }
}
