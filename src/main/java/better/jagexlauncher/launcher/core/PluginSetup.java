package better.jagexlauncher.launcher.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.jar.JarFile;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.PluginList;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.Updates;

/**
 * What the installer asks the engine: which plugins there are, and to install or remove one. The installer cannot read JSON,
 * so it gets lines of text in a file. It shows a problem as it is written there.
 */
public final class PluginSetup {

    /** In the installer's list: from the internet, a jar next to the installer, or listed but not reachable now. */
    static final String ONLINE = "online";
    static final String FILE = "file";
    static final String MISSING = "missing";

    // What the jar of a plugin says about itself, in its manifest. There, because the code of a jar that nobody checked must not
    // run before the user chooses it.
    static final String ID = "Plugin-Id";
    static final String NAME = "Plugin-Name";
    static final String DESCRIPTION = "Plugin-Description";
    /** Only for a plugin that can be installed more than once: tells the user what adding it again does. */
    static final String ADD_AGAIN = "Plugin-Add-Again";

    private static final long LIST_MILLIS = 25_000;
    private static final long INSTALL_MILLIS = 180_000;

    private final ComponentManager manager;
    private final Path components;
    private final PatchChannel.Fetcher fetcher;

    /** @param home the folder of the component records */
    public PluginSetup(ComponentManager manager, Path home, PatchChannel.Fetcher fetcher) {
        this.manager = manager;
        this.components = home.resolve("components");
        this.fetcher = fetcher;
    }

    /**
     * Writes the plugins to choose from: {@code kind, installed (0 or 1), id or path, version, name, description, version that is
     * replaced or nothing}, with tabs between them. The first line says what is wrong, or is empty. A plugin that is installed is
     * there once; and once more, not installed, when it can be added again.
     *
     * @param folder a folder with plugin jars, or null. Their code does not run until somebody chooses one.
     */
    public int choices(Path folder, Path result) throws IOException {
        List<String> lines = new ArrayList<>();
        Thread limit = Reapply.limit("choices", LIST_MILLIS, () -> write(result, List.of("Looking for plugins took too long.")));
        String problem = "";
        try {
            problem = addOnline(lines);
        } catch (RuntimeException e) {
            problem = "The list of plugins cannot be read (" + e.getMessage() + ").";
        }
        addInstalled(lines);
        if (folder != null && Files.isDirectory(folder)) {
            try (DirectoryStream<Path> jars = Files.newDirectoryStream(folder, "*.jar")) {
                for (Path jar : jars) {
                    if (isPlugin(jar)) {
                        addFile(lines, jar);
                    }
                }
            }
        }
        limit.interrupt();
        lines.add(0, problem);
        write(result, lines);
        return 0;
    }

    /** Returns what is wrong, or "". */
    private String addOnline(List<String> lines) {
        Updates.Source engine = Updates.engineSource(components);
        if (engine == null) {
            return "This installer has no address to download plugins from.";
        }
        boolean complete = Updates.fetch(List.of(engine), List.of(), fetcher, (id, state) -> { });
        String problem = complete ? "" : "The list of plugins could not be downloaded. Is there an internet connection?";
        List<PluginList.Plugin> plugins = Updates.plugins(engine);
        if (plugins == null) {
            return problem;
        }
        Map<String, Updates.Source> sources = new LinkedHashMap<>();
        plugins.forEach(p -> sources.put(p.id, p.source(components)));
        List<Updates.Source> known = new ArrayList<>(sources.values());
        known.removeIf(s -> s == null);
        Updates.fetch(known, List.of(), fetcher, (id, state) -> { });
        ComponentManager.State state = manager.loadState();
        for (PluginList.Plugin p : plugins) {
            Updates.Jar jar = Updates.jar(sources.get(p.id), p.id);
            String kind = jar == null ? MISSING : ONLINE;
            boolean made = false;
            for (ComponentProvider c : manager.discover()) {
                // Made by this plugin for the user's answers.
                if (!c.id().equals(p.id) && state.pluginOf(c.id()).equals(p.id)) {
                    lines.add(installed(kind, c.id(), jar, c.label(), c.description()));
                    made = true;
                }
            }
            if (state.installed.getOrDefault(p.id, false)) {
                lines.add(installed(kind, p.id, jar, p.name, p.description));
            } else if (!made || !p.addAgain.isEmpty()) {
                lines.add(line(kind, false, p.id, jar == null ? "" : jar.version, p.name, made ? p.addAgain : p.description, ""));
            }
        }
        return problem;
    }

    /** Those that are not in the list any more, or when there is no list. Not a client with an installer of its own. */
    private void addInstalled(List<String> lines) {
        for (ComponentProvider p : manager.discover()) {
            if (manager.isOurs(p.id()) && lines.stream().noneMatch(l -> l.split("\t")[2].equals(p.id()))) {
                lines.add(installed(MISSING, p.id(), null, p.label(), p.description()));
            }
        }
    }

    /** @param newest what it becomes when it stays ticked, or null */
    private String installed(String kind, String id, Updates.Jar newest, String name, String description) {
        String now = manager.versionOfStored(id);
        String version = newest == null ? now : newest.version;
        return line(kind, true, id, version, name, description, version.equals(now) ? "" : now);
    }

    /** A jar next to the installer. Not when it is the one that is installed, unless it can be added again. */
    private void addFile(List<String> lines, Path jar) throws IOException {
        String id = SelfUpdate.attributeOf(jar, ID);
        String name = SelfUpdate.attributeOf(jar, NAME);
        String description = SelfUpdate.attributeOf(jar, DESCRIPTION);
        String again = SelfUpdate.attributeOf(jar, ADD_AGAIN);
        ComponentManager.State state = manager.loadState();
        String there = id == null ? null
            : state.installed.keySet().stream().filter(c -> state.pluginOf(c).equals(id)).findFirst().orElse(null);
        if (there != null) {
            if (again == null && manager.isStored(there, jar)) {
                return;
            }
            description = again != null ? again : "Replaces version " + manager.versionOfStored(there) + ", which is installed.";
        }
        lines.add(line(FILE, false, jar.toString(), SelfUpdate.versionOf(jar), name == null ? jar.getFileName().toString() : name,
            description == null ? "" : description, ""));
    }

    private static String line(String kind, boolean installed, String id, String version, String name, String description,
            String now) {
        return String.join("\t", kind, installed ? "1" : "0", id, version, name.replaceAll("\\s+", " "),
            description.replaceAll("\\s+", " "), now);
    }

    private static boolean isPlugin(Path jar) {
        try (JarFile f = new JarFile(jar.toFile())) {
            return f.getEntry("META-INF/services/" + ComponentProvider.class.getName()) != null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Installs a plugin, or its newest version when it is there already.
     *
     * @param what the id of a plugin in the list or of an installed component, or the path of a jar
     * @param answers a file with the answers to its questions, or null to use those it was installed with
     */
    public int install(String what, Path answers, Path result) {
        return withJar(what, result, (jar, id) -> {
            Map<String, String> given = answers == null ? stored(what) : read(answers);
            manager.addJar(jar, id, given, stored(what).isEmpty() ? null : what);
            return List.of("");
        });
    }

    /**
     * Writes what the plugin wants to know: {@code key, kind, required (0 or 1), answer, options with | between them, text}, with
     * tabs between them, after a first line as in {@link #choices}. The answer is the one from before, or what to fill in at first.
     */
    public int questions(String what, Path result) {
        return withJar(what, result, (jar, id) -> {
            Map<String, String> before = stored(what);
            List<String> lines = new ArrayList<>(List.of(""));
            for (Question q : manager.questionsOf(jar, id)) {
                lines.add(String.join("\t", q.key, q.kind.name(), q.required ? "1" : "0",
                    before.isEmpty() ? q.initial : before.getOrDefault(q.key, ""), String.join("|", q.options),
                    q.text.replaceAll("\\s+", " ")));
            }
            return lines;
        });
    }

    /** Writes what is wrong with the answers, or nothing. Changes nothing. */
    public int check(String what, Path answers, Path result) {
        return withJar(what, result, (jar, id) -> List.of(manager.check(jar, id, read(answers))));
    }

    private Map<String, String> stored(String component) {
        return manager.loadState().answers.getOrDefault(component, Map.of());
    }

    /** Lines with a key, a tab and the answer. */
    private static Map<String, String> read(Path answers) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readString(answers).replace("\uFEFF", "").split("\\R")) {
            int tab = line.indexOf('\t');
            if (tab > 0) {
                out.put(line.substring(0, tab), line.substring(tab + 1).trim());
            }
        }
        return out;
    }

    private interface JarAction {
        /** @return what to write: the first line is what is wrong */
        List<String> run(Path jar, String id) throws Exception;
    }

    private int withJar(String what, Path result, JarAction action) {
        Thread limit = Reapply.limit("install", INSTALL_MILLIS, () -> write(result, List.of("It took too long.")));
        Path incoming = components.resolve("incoming");
        String plugin = manager.loadState().pluginOf(what);
        try {
            List<String> lines;
            if (isJar(what)) {
                Path jar = Path.of(what).toAbsolutePath().normalize();
                lines = action.run(jar, idOf(jar));
            } else {
                lines = action.run(download(plugin, incoming), plugin);
            }
            write(result, lines);
            return lines.get(0).isEmpty() ? 0 : 1;
        } catch (Exception | LinkageError e) {
            return failed(e, result);
        } finally {
            limit.interrupt();
            try {
                if (!isJar(what)) {
                    Files.deleteIfExists(incoming.resolve(Updates.fileName(plugin, "")));
                }
                Files.deleteIfExists(incoming);
            } catch (IOException | RuntimeException e) {
                System.out.println("install: could not delete " + incoming + " (" + e + ")");
            }
        }
    }

    /** Whether {@code what} is a file, and not the id of a plugin. */
    private static boolean isJar(String what) {
        return what.toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    private Path download(String id, Path folder) throws IOException {
        Updates.Source engine = Updates.engineSource(components);
        List<PluginList.Plugin> plugins = engine == null ? null : Updates.plugins(engine);
        if (engine != null && plugins == null) {
            // Removing the last plugin also deletes the list; see ComponentManager.cleanUp.
            Updates.fetch(List.of(engine), List.of(), fetcher, (i, state) -> { });
            plugins = Updates.plugins(engine);
            if (plugins == null) {
                throw new IllegalStateException("The list of plugins could not be downloaded.");
            }
        }
        PluginList.Plugin plugin = plugins == null ? null
            : plugins.stream().filter(p -> p.id.equals(id)).findFirst().orElse(null);
        Updates.Source source = plugin == null ? null : plugin.source(components);
        if (source == null) {
            throw new IllegalStateException("It is not in the list of plugins.");
        }
        Updates.fetch(List.of(source), List.of(new Updates.Wanted(source, id, "", folder)), fetcher, (i, state) -> { });
        Updates.Jar jar = Updates.jar(source, id);
        Path file = folder.resolve(Updates.fileName(id, ""));
        if (jar == null || !jar.is(file)) {
            throw new IllegalStateException("It could not be downloaded.");
        }
        if (jar.minEngineVersion > SelfUpdate.ENGINE_VERSION) {
            throw new IllegalStateException("It needs a newer version of this installer.");
        }
        return file;
    }

    private static String idOf(Path jar) throws IOException {
        List<String> ids = new ArrayList<>();
        try (ComponentLoader loader = new ComponentLoader(jar)) {
            ServiceLoader.load(ComponentProvider.class, loader).forEach(p -> ids.add(p.id()));
        }
        if (ids.size() != 1 || !ids.get(0).matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalStateException("This is not a file with one plugin.");
        }
        String said = SelfUpdate.attributeOf(jar, ID);
        if (said != null && !said.equals(ids.get(0))) {
            throw new IllegalStateException("This file says that it is " + said + ", but it is " + ids.get(0) + ".");
        }
        return ids.get(0);
    }

    public int uninstall(String id, Path result) {
        try {
            manager.removeInstalled(id);
            write(result, List.of(""));
            return 0;
        } catch (Exception | LinkageError e) {
            return failed(e, result);
        }
    }

    /** Makes the launcher again with everything that is installed and with this engine, also when no plugin has changed. */
    public int refresh(Path launcher, Path result) {
        Thread limit = Reapply.limit("refresh", INSTALL_MILLIS, () -> write(result, List.of("It took too long.")));
        try {
            Map<String, String> names = new LinkedHashMap<>();
            manager.discover().forEach(c -> names.put(c.id(), c.label()));
            List<String> failed = new ArrayList<>();
            for (String id : manager.applyInstalled(launcher)) {
                failed.add(names.getOrDefault(id, id));
            }
            write(result, List.of(failed.isEmpty() ? "" : "Not in the launcher now: " + String.join(", ", failed)
                + ". It may not fit this version of the Jagex Launcher yet."));
            return failed.isEmpty() ? 0 : 1;
        } catch (Exception | LinkageError e) {
            return failed(e, result);
        } finally {
            limit.interrupt();
        }
    }

    /** For the uninstaller: everything that this installer added. The rest has an installer of its own. */
    public int uninstallAll(Path result) {
        List<String> problems = new ArrayList<>();
        for (String id : new ArrayList<>(manager.loadState().installed.keySet())) {
            if (manager.isOurs(id)) {
                try {
                    manager.removeInstalled(id);
                } catch (Exception | LinkageError e) {
                    e.printStackTrace();
                    problems.add(id + ": " + message(e));
                }
            }
        }
        write(result, List.of(String.join(" ", problems)));
        return problems.isEmpty() ? 0 : 1;
    }

    private static int failed(Throwable e, Path result) {
        e.printStackTrace();
        write(result, List.of(message(e)));
        return 1;
    }

    private static String message(Throwable e) {
        if (String.valueOf(e.getMessage()).contains("rules do not fit")) {
            return "It does not fit this version of the Jagex Launcher yet.";
        }
        return String.valueOf(e.getMessage() == null ? e : e.getMessage()).replaceAll("\\s+", " ");
    }

    /** With a byte order mark: without it, the installer does not read it as UTF-8. */
    private static void write(Path file, List<String> lines) {
        try {
            Updates.store(file.toAbsolutePath(), ("\uFEFF" + String.join("\r\n", lines) + "\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.out.println("setup: could not write " + file + " (" + e + ")");
        }
    }
}
