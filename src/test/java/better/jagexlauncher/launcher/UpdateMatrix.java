package better.jagexlauncher.launcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Updates a COPY of a launcher in target/update-matrix and checks that the plugins come back. It uses the built engine jar
 * and two small plugins that it makes itself. The update is played by putting a stock launcher in place and then running
 * exactly the command that the patched launcher has in its own update.
 *
 * <p>An engine that cannot do this can only be replaced by installing again, so run this for every release. The launcher it
 * copies is only read. New versions are in {@link DownloadMatrix}. Not covered: the launcher's own part of the update, and its
 * screens.
 */
public final class UpdateMatrix {

    private static final List<String> FAILED = new ArrayList<>();
    private static int checks;
    private static LauncherCopy copy;

    private UpdateMatrix() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: UpdateMatrix <stock JagexLauncher.exe> <engine.jar> <java that runs the engine>");
            System.exit(2);
        }
        Path source = ContainerMatrix.stockLauncher(args[0]);
        byte[] stock = Files.readAllBytes(source);
        // A space and an apostrophe, as a user's name can have: the command must survive both.
        copy = new LauncherCopy(Path.of(System.getProperty("user.dir")).resolve("O'Neil's PC"), stock,
            Path.of(args[1]).toAbsolutePath(), args[2]);

        component("add", "one", plugin("one", "v1", true));
        component("add", "two", plugin("two", "v1", true));
        check("added: both are in", copy.has("one-v1") && copy.has("two-v1"));
        check("added: the engine and the plugins are kept", copy.engines().size() == 1
            && Files.isRegularFile(copy.stored("one")) && Files.isRegularFile(copy.stored("two")));

        List<String> step = copy.applyStep();
        check("update: there is a step that downloads", copy.run(copy.fetchStep()) == 0 && copy.log().contains("updates: done"));
        copy.update();
        check("update: finishes without an error", copy.run(step) == 0);
        check("update: both are back", copy.has("one-v1") && copy.has("two-v1"));
        check("update: the next update has the step too", step.equals(copy.applyStep()));

        Files.copy(plugin("two", "v1", false), copy.stored("two"), StandardCopyOption.REPLACE_EXISTING);
        copy.update();
        check("one does not fit: reported", copy.run(step) == 1 && copy.log().contains("reapply: failed: two"));
        check("one does not fit: the other is back", copy.has("one-v1") && !copy.has("two-v1"));
        component("add", "two", plugin("two", "v2", true));
        check("a fix a day later: both are in", copy.has("one-v1") && copy.has("two-v2"));

        Files.copy(plugin("one", "v1", false), copy.stored("one"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(plugin("two", "v2", false), copy.stored("two"), StandardCopyOption.REPLACE_EXISTING);
        copy.update();
        check("none fits: reported", copy.run(step) == 1);
        check("none fits: the step stays", step.equals(copy.applyStep()) && !copy.has("one-v1") && !copy.has("two-v2"));
        Files.copy(plugin("one", "v1", true), copy.stored("one"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(plugin("two", "v2", true), copy.stored("two"), StandardCopyOption.REPLACE_EXISTING);
        copy.update();
        check("the update after that: both are back", copy.run(step) == 0 && copy.has("one-v1") && copy.has("two-v2"));

        Files.delete(copy.stored("two"));
        copy.update();
        check("a plugin's jar is gone: the other is back", copy.run(step) == 1 && copy.has("one-v1") && !copy.has("two-v2"));
        component("add", "two", plugin("two", "v2", true));

        component("add", "one", plugin("one", "v3", true));
        check("another version: replaces the old one", copy.has("one-v3") && !copy.has("one-v1") && copy.has("two-v2"));

        component("remove", "one", plugin("one", "v3", true));
        check("removed: the other stays", !copy.has("one-v3") && copy.has("two-v2"));
        component("remove", "two", plugin("two", "v2", true));
        check("removed: the stock launcher, byte for byte", Arrays.equals(stock, Files.readAllBytes(copy.exe)));
        check("removed: our engine is gone too", copy.engines().isEmpty());
        check("the launcher that was copied is untouched", Arrays.equals(stock, Files.readAllBytes(source)));

        System.out.println("updateMatrix: " + (checks - FAILED.size()) + "/" + checks + " checks passed");
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    private static void component(String action, String id, Path plugin) throws Exception {
        check("component " + action + " " + id, copy.component(action, id, plugin) == 0);
    }

    private static void check(String name, boolean ok) {
        checks++;
        System.out.println((ok ? "  [ ok ] " : "  [FAIL] ") + name);
        if (!ok) {
            FAILED.add(name);
        }
    }

    /** A plugin whose only rule adds {@code id-version} to the page, or one whose rule does not fit. */
    private static Path plugin(String id, String version, boolean fits) throws Exception {
        String marker = id + "-" + version;
        return copy.plugin(marker + (fits ? "" : "-broken"), id, null,
            LauncherCopy.returns("rulesetJson", LauncherCopy.ruleset(1, marker, fits)));
    }
}
