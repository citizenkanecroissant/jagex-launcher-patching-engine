package better.jagexlauncher.launcher.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import better.jagexlauncher.launcher.core.channel.Updates;
import better.jagexlauncher.launcher.core.spa.SpaPatcher;

/**
 * Adds components to the launcher and removes them again. A component is a jar with a
 * {@link ComponentProvider}, found with {@link java.util.ServiceLoader}, that brings its own ruleset,
 * workflow yamls and registry entries. Removal rebuilds the launcher from the
 * stock copy saved before the first patch, with only the remaining components (no reverse-patch).
 *
 * <p>State lives in {@code <installDir>/components/state.json}: which components are installed, and
 * which stock copy ({@code <installDir>/components/backup/<fingerprint>.exe}) the current patch was
 * built from. A launcher that was already patched some other way is never saved as a stock copy.
 *
 * <p>The jar of every added component is kept in {@code <installDir>/components/jars}, so that each
 * client's uninstaller, and the step after a launcher update, can apply the components of the others. The
 * engine keeps a copy of itself there too, {@code <installDir>/components/launcher-patcher-<version>.jar}: the
 * launcher's update runs that one (see {@link UpdateStep}), so it does not depend on any client's folder.
 *
 * <p>Newer versions are downloaded to {@code components/pending} and {@code components/channel} (see {@link Updates}).
 * They are used after a launcher update, and replace the current version only when they fit.
 *
 * <p>Install dir resolution: {@code -Dbetterjagexlauncher.installDir},
 * else {@code %LOCALAPPDATA%/Jagex Launcher}. This is where the state lives, not where a client is
 * installed; that is the separate client dir.
 */
public final class ComponentManager {

    /** Where the component state is. */
    static final String HOME = "betterjagexlauncher.installDir";
    /** Set when that is a copy: where it will be when the launcher uses it. */
    static final String LATER_HOME = "betterjagexlauncher.laterInstallDir";

    static final String STATE_FILE = "state.json";
    private static final String BACKUP_DIR = "backup";
    private static final String JARS_DIR = "jars";
    private static final String PENDING_DIR = "pending";
    /** What {@link #applyInstalled} last had to work with; see {@link #hasSomethingNew}. */
    private static final String TRIED = "tried";
    /** The version is in the name, but a copy without one is found too. */
    private static final String ENGINE_JARS = "launcher-patcher*.jar";

    private final Path installDir;
    private final Path componentsDir;
    private final Path stateFile;
    private final Path backupDir;
    private final Path jarsDir;
    private final Path pendingDir;
    private final Rulesets rulesets;
    private final Path clientDir;
    /** The component being added: {@link #clientDir} is its folder, whatever was recorded before. */
    private String adding;
    /** The component being removed: its folder may be gone soon. */
    private String removing;
    /** A jar that is being added and is not on the classpath; or null. */
    private ComponentProvider given;
    /** Its answers, which are not recorded yet; or null. */
    private Map<String, String> givenAnswers;
    /** The id of the plugin that made it. */
    private String givenPlugin;
    /** Open stored jars; closed before a removal deletes one. */
    private final List<ComponentLoader> loaders = new ArrayList<>();
    /** The ruleset each component was added with since the last {@link #recordPatch}. */
    private final Map<String, Rulesets.Ruleset> used = new HashMap<>();
    /** Plugins with a download that is not what was released. */
    private final Set<String> refused = new HashSet<>();

    /** Clients are expected in {@code %LOCALAPPDATA%/<label>}, the installer's default. */
    public ComponentManager(Path installDir) {
        this(installDir, null);
    }

    /** @param clientDir the folder the client is installed in; null for {@code %LOCALAPPDATA%/<label>} */
    public ComponentManager(Path installDir, Path clientDir) {
        this.clientDir = clientDir;
        this.installDir = installDir;
        this.componentsDir = installDir.resolve("components");
        this.stateFile = componentsDir.resolve(STATE_FILE);
        this.backupDir = componentsDir.resolve(BACKUP_DIR);
        this.jarsDir = componentsDir.resolve(JARS_DIR);
        this.pendingDir = componentsDir.resolve(PENDING_DIR);
        this.rulesets = new Rulesets(componentsDir);
    }

    /** Where the component state lives, for the CLI and the container alike. */
    public static Path defaultHome() {
        String dir = System.getProperty(HOME, "");
        if (!dir.isEmpty()) {
            return Paths.get(dir);
        }
        String base = System.getenv("LOCALAPPDATA");
        return Paths.get(base != null ? base : System.getProperty("user.home"), "Jagex Launcher");
    }

    private String clientDirFor(ComponentProvider c) {
        String recorded = c.id().equals(adding) && clientDir != null ? null : loadState().dirs.get(c.id());
        if (recorded != null) {
            return recorded;
        }
        if (clientDir != null) {
            return clientDir.toAbsolutePath().normalize().toString();
        }
        String base = System.getenv("LOCALAPPDATA");
        return Paths.get(base != null ? base : System.getProperty("user.home"), c.label()).toString();
    }

    /** The launcher to change: {@code -Dbetterjagexlauncher.exe}, else the installed one. */
    public static Path launcherExe() {
        String override = System.getProperty("betterjagexlauncher.exe", "");
        return override.isEmpty() ? PatchOps.defaultLauncher() : Paths.get(override);
    }

    /**
     * The launcher that runs us, which gives its own path. Java loses letters of it that are not in the code page of Windows, for
     * example of a user name. Then it is the one that we find ourselves, but only when that has the same path apart from those letters.
     */
    public static Path launcherAt(String given) {
        Path found = launcherExe();
        return found != null && ShortPath.isGarbled(given, found.toString()) ? found : Paths.get(given);
    }

    /** Discovers all components via ServiceLoader: those on the classpath, then the stored jars of others. */
    public List<ComponentProvider> discover() {
        List<ComponentProvider> out = new ArrayList<>();
        for (ComponentProvider p : ServiceLoader.load(ComponentProvider.class)) {
            out.add(p);
        }
        if (given != null) {
            out.removeIf(p -> p.id().equals(given.id()));
            out.add(given);
        }
        for (String id : loadState().installed.keySet()) {
            Path jar = jarsDir.resolve(id + ".jar");
            ComponentProvider found = out.stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
            if (!Files.isRegularFile(jar) || found != null && !isNewer(jar, found)) {
                continue;
            }
            ComponentProvider stored = load(jar, id);
            if (stored != null) {
                out.remove(found);
                out.add(stored);
            }
        }
        // Sort by order (lower first).
        out.sort((a, b) -> Integer.compare(a.order(), b.order()));
        return out;
    }

    /** Whether {@code jar} is a newer version than {@code given}: that one can be from an older installer. */
    private static boolean isNewer(Path jar, ComponentProvider given) {
        try {
            Path source = sourceOf(given);
            return Files.isRegularFile(source)
                && SelfUpdate.compareVersions(SelfUpdate.versionOf(jar), SelfUpdate.versionOf(source)) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** The component {@code id} in {@code jar}, or null when it is not in there or cannot be loaded. */
    private ComponentProvider load(Path jar, String id) {
        ComponentProvider plugin = loadPlugin(jar, given != null && givenAnswers != null && given.id().equals(id) ? givenPlugin : loadState().pluginOf(id));
        return plugin == null ? null : configured(plugin, id);
    }

    /** {@code plugin} with the answers for the component {@code id}. */
    private ComponentProvider configured(ComponentProvider plugin, String id) {
        State state = loadState();
        Map<String, String> answers = given != null && given.id().equals(id) ? givenAnswers : state.answers.get(id);
        if (answers == null) {
            return plugin;
        }
        try {
            ComponentProvider c = plugin.configure(answers(id, answers));
            if (c.id().equals(id)) {
                return c;
            }
            System.out.println("component: '" + plugin.id() + "' made '" + c.id() + "' instead of '" + id + "'");
        } catch (RuntimeException | LinkageError e) {
            System.out.println("component: '" + plugin.id() + "' could not make '" + id + "' (" + e + ")");
        }
        return null;
    }

    private Answers answers(String id, Map<String, String> values) {
        State state = loadState();
        String dir = clientDir != null && (adding == null || id.equals(adding)) && !state.dirs.containsKey(id)
            || id.equals(adding) && clientDir != null ? clientDir.toString() : state.dirs.get(id);
        Path java = dir == null ? null : Paths.get(dir, "jre").toAbsolutePath().normalize();
        return new Answers(values, folderOf(id, state),
            java != null && Files.isRegularFile(java.resolve("bin/javaw.exe")) ? java : Paths.get(System.getProperty("java.home")));
    }

    /** The folder for the files of the component {@code id}. Not in ours: that one is copied during an update. */
    private Path folderOf(String id, State state) {
        String recorded = state.folders.get(id);
        return recorded != null ? Paths.get(recorded)
            : (clientDir == null ? installDir : clientDir.toAbsolutePath().normalize().getParent()).resolve("plugins").resolve(id)
                .toAbsolutePath().normalize();
    }

    private ComponentProvider loadPlugin(Path jar, String id) {
        try {
            ComponentLoader loader = new ComponentLoader(jar);
            loaders.add(loader);
            for (ComponentProvider p : ServiceLoader.load(ComponentProvider.class, loader)) {
                if (p.id().equals(id)) {
                    return p;
                }
            }
            System.out.println("component: " + jar + " is not '" + id + "'");
        } catch (java.io.IOException | java.util.ServiceConfigurationError | LinkageError e) {
            System.out.println("component: could not load " + jar + " (" + e + ")");
        }
        return null;
    }

    /** Closes the stored jars, because Windows does not replace or delete an open one. */
    private void closeJars() throws java.io.IOException {
        for (ComponentLoader loader : loaders) {
            loader.close();
        }
        loaders.clear();
    }

    private void closeQuietly() {
        try {
            closeJars();
        } catch (java.io.IOException e) {
            // They stay open until this process stops.
        }
    }

    /** The jar that {@code c} comes from; a folder when it does not run from a jar. */
    private static Path sourceOf(ComponentProvider c) throws java.net.URISyntaxException {
        return Paths.get(c.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** The version of a component's jar; "0.0.0" when it has none. */
    private static String versionOf(ComponentProvider c) {
        try {
            Path source = sourceOf(c);
            return Files.isRegularFile(source) ? SelfUpdate.versionOf(source) : "0.0.0";
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    /** Loads the component state (which are installed + applied). Fails when there is one that cannot be read. */
    public State loadState() {
        if (!Files.exists(stateFile)) {
            return new State();
        }
        return State.load(new String(patiently(() -> Files.readAllBytes(stateFile)), StandardCharsets.UTF_8));
    }

    /** Saves the component state. */
    public void saveState(State state) {
        patiently(() -> {
            Updates.store(stateFile, state.save().getBytes(StandardCharsets.UTF_8));
            return null;
        });
    }

    private interface FileAction<T> {
        T run() throws java.io.IOException;
    }

    /**
     * Another program, such as a virus scanner, can hold the file for a moment. When it stays that way this stops what we are
     * doing: going on without the list would forget which plugins there are.
     */
    private <T> T patiently(FileAction<T> action) {
        for (int i = 0; ; i++) {
            try {
                return action.run();
            } catch (java.io.IOException e) {
                if (i == 40) {
                    throw new IllegalStateException("the list of installed plugins, " + stateFile
                        + ", cannot be used", e);
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(stop);
                }
            }
        }
    }

    /** Adds a component: applies it (ruleset + yaml + registry), records it in state. */
    public void add(String componentId) {
        List<ComponentProvider> all = discover();
        ComponentProvider target = all.stream().filter(c -> c.id().equals(componentId)).findFirst().orElse(null);
        if (target == null) {
            System.err.println("component: '" + componentId + "' not found (no ComponentProvider with that id)");
            System.exit(1);
            return;
        }
        try {
            add(target, all);
        } catch (Exception e) {
            System.err.println("component: could not add '" + componentId + "' (" + e.getMessage() + ")");
            e.printStackTrace();
            System.exit(1);
        }
    }

    /** The questions of the plugin {@code id} in {@code jar}. */
    List<Question> questionsOf(Path jar, String id) {
        try {
            return plugin(jar, id).questions();
        } finally {
            closeQuietly();
        }
    }

    /** What is wrong with the answers for the plugin {@code id} in {@code jar}, or "". */
    String check(Path jar, String id, Map<String, String> values) throws Exception {
        try {
            ComponentProvider plugin = plugin(jar, id);
            return problemWith(plugin, tidy(plugin, values));
        } finally {
            closeQuietly();
        }
    }

    private ComponentProvider plugin(Path jar, String id) {
        ComponentProvider plugin = loadPlugin(jar, id);
        if (plugin == null) {
            throw new IllegalStateException("The file has no plugin '" + id + "'.");
        }
        return plugin;
    }

    private static Map<String, String> tidy(ComponentProvider plugin, Map<String, String> values) {
        Map<String, String> out = new LinkedHashMap<>(values);
        plugin.questions().forEach(q -> out.computeIfPresent(q.key, (key, answer) -> q.tidy(answer)));
        return out;
    }

    private String problemWith(ComponentProvider plugin, Map<String, String> values) throws Exception {
        for (Question q : plugin.questions()) {
            String problem = q.problemWith(values.getOrDefault(q.key, ""));
            if (problem != null) {
                return problem;
            }
        }
        String problem = plugin.check(new Answers(values, null, Paths.get(System.getProperty("java.home"))));
        return problem == null ? "" : problem;
    }

    /**
     * Adds the plugin {@code id} from {@code jar}, or replaces the version that is there.
     *
     * @param typed the answers to its questions; empty when it has none
     * @param component the component to replace, or null for a new one
     */
    void addJar(Path jar, String id, Map<String, String> typed, String component) throws Exception {
        ComponentProvider plugin = plugin(jar, id);
        Map<String, String> values = tidy(plugin, typed);
        Path made = null;
        try {
            given = plugin;
            if (!plugin.questions().isEmpty()) {
                String problem = problemWith(plugin, values);
                if (!problem.isEmpty()) {
                    throw new IllegalStateException(problem);
                }
                made = giveAnswers(plugin, values, component, SelfUpdate.attributeOf(jar, PluginSetup.ADD_AGAIN) != null);
            }
            String added = given.id();
            List<ComponentProvider> all = discover();
            add(all.stream().filter(c -> c.id().equals(added)).findFirst().orElseThrow(IllegalStateException::new), all);
            Path stored = jarsDir.resolve(added + ".jar");
            if (!Files.isRegularFile(stored)
                    || SelfUpdate.compareVersions(SelfUpdate.versionOf(stored), SelfUpdate.versionOf(jar)) < 0) {
                throw new IllegalStateException("The plugin could not be saved, so it is gone after the launcher's next update.");
            }
            made = null;
        } finally {
            given = null;
            givenAnswers = null;
            closeQuietly();
            if (made != null) {
                deleteFolder(made);
            }
        }
    }

    /**
     * Makes {@link #given} the component for these answers, with its files.
     *
     * @param more whether there can be more than one of this plugin
     * @return its folder when that is new
     */
    private Path giveAnswers(ComponentProvider plugin, Map<String, String> values, String component, boolean more)
            throws Exception {
        String id = plugin.configure(answers(plugin.id(), values)).id();
        if (!id.matches("[A-Za-z0-9_.-]+") || id.equals(plugin.id())) {
            throw new IllegalStateException("The plugin does not make a correct component: " + id);
        }
        if (component != null && !component.equals(id)) {
            throw new IllegalStateException("These answers are for another one than the one that is installed.");
        }
        State state = loadState();
        if (state.installed.containsKey(id) && !state.pluginOf(id).equals(plugin.id())) {
            throw new IllegalStateException("There is another plugin with the id " + id + ".");
        }
        if (!more && !state.installed.containsKey(id)
                && state.installed.keySet().stream().anyMatch(c -> state.pluginOf(c).equals(plugin.id()))) {
            throw new IllegalStateException("This plugin can be installed only once. Remove the one that is there first.");
        }
        Path folder = folderOf(id, state);
        boolean isNew = !Files.exists(folder);
        try {
            Files.createDirectories(folder);
            Map<String, String> kept = new LinkedHashMap<>();
            for (Question q : plugin.questions()) {
                String value = values.getOrDefault(q.key, "");
                kept.put(q.key, q.kind == Question.Kind.FILE && !value.isEmpty() ? keep(Paths.get(value), q.key, folder) : value);
            }
            adding = id;
            given = plugin.configure(answers(id, kept));
            givenAnswers = kept;
            givenPlugin = plugin.id();
            given.prepare();
            return isNew ? folder : null;
        } catch (Exception | LinkageError e) {
            if (isNew) {
                deleteFolder(folder);
            }
            throw e;
        } finally {
            adding = null;
        }
    }

    /** Copies a file that the user chose, which may be gone later. */
    private static String keep(Path file, String key, Path folder) throws java.io.IOException {
        Path copy = folder.resolve(key + "." + Question.extensionOf(file.toString()));
        if (!file.toAbsolutePath().normalize().equals(copy)) {
            byte[] content = Files.readAllBytes(file);
            try {
                if (!Files.isRegularFile(copy) || !Arrays.equals(Files.readAllBytes(copy), content)) {
                    Updates.store(copy, content);
                }
            } catch (java.io.IOException e) {
                throw new java.io.IOException("The file that is there is in use. Close the program that uses it, and try again.", e);
            }
        }
        return copy.toString();
    }

    private static void deleteFolder(Path folder) {
        if (Files.isDirectory(folder)) {
            try (java.util.stream.Stream<Path> files = Files.walk(folder)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(ComponentManager::deleteQuietly);
            } catch (java.io.IOException e) {
                System.out.println("component: could not delete " + folder + " (" + e + ")");
            }
        }
    }

    private void add(ComponentProvider target, List<ComponentProvider> all) throws Exception {
        String componentId = target.id();
        try {
            adding = componentId;
            refuseSameClient(target, all);
            storeEngine();
            Path stored = jarsDir.resolve(componentId + ".jar");
            if (Files.isRegularFile(stored) && sourceOf(target).equals(stored.toAbsolutePath().normalize())) {
                System.out.println("component: '" + componentId + "' " + versionOf(target)
                    + " is there already and is newer; keeping it");
            }
            Map<String, String> answers = given == null ? null : givenAnswers;
            boolean otherAnswers = answers != null && !answers.equals(loadState().answers.getOrDefault(componentId, answers));
            if (otherAnswers) {
                deleteOldRegistry(target);
            }
            if (otherAnswers || isOtherVersion(target) || hasOtherRules(target)) {
                replaceVersion(target, all);
            }
            applyComponent(target);
            State state = loadState();
            state.dirs.put(componentId, clientDirFor(target));
            if (answers != null) {
                state.plugins.put(componentId, givenPlugin);
                state.answers.put(componentId, answers);
                state.folders.put(componentId, folderOf(componentId, state).toString());
            }
            storeJar(target);
            state.installed.put(componentId, true);
            state.applied.put(componentId, true);
            saveState(state);
            deleteOldEngines();
            System.out.println("component: '" + componentId + "' added and applied");
        } finally {
            adding = null;
        }
    }

    /** Two clients with one id would be one client in the launcher, with the steps of the last one. */
    private void refuseSameClient(ComponentProvider target, List<ComponentProvider> all) {
        State state = loadState();
        for (ComponentProvider c : all) {
            if (!c.id().equals(target.id()) && state.installed.getOrDefault(c.id(), false)
                    && c.clientId().equals(target.clientId())) {
                throw new IllegalStateException("There is already a client named " + c.label()
                    + ". Remove that one first, or choose another name.");
            }
        }
    }

    /** With other answers, the registry entries can have another name. */
    private void deleteOldRegistry(ComponentProvider target) {
        Map<String, String> now = givenAnswers;
        int open = loaders.size();
        try {
            givenAnswers = loadState().answers.get(target.id());
            ComponentProvider old = load(jarsDir.resolve(target.id() + ".jar"), target.id());
            if (old != null) {
                old.registryEntries().forEach(Registry::delete);
            }
        } finally {
            givenAnswers = now;
            // Otherwise the jar cannot be replaced.
            while (loaders.size() > open) {
                try {
                    loaders.remove(open).close();
                } catch (java.io.IOException e) {
                    System.out.println("component: could not close a jar (" + e + ")");
                }
            }
        }
    }

    /** Whether the launcher was given another build of this component than the one that is being added. */
    private boolean isOtherVersion(ComponentProvider c) throws Exception {
        Path stored = jarsDir.resolve(c.id() + ".jar");
        Path source = sourceOf(c);
        return loadState().installed.getOrDefault(c.id(), false) && Files.isRegularFile(stored)
            && Files.isRegularFile(source) && !Arrays.equals(Files.readAllBytes(stored), Files.readAllBytes(source));
    }

    /** Whether there is a better ruleset now than the one the launcher was given. */
    private boolean hasOtherRules(ComponentProvider c) {
        State state = loadState();
        if (!state.installed.getOrDefault(c.id(), false) || state.stock == null) {
            return false;
        }
        List<Rulesets.Ruleset> best = rulesets.of(c, state.stock, versionOf(c));
        return !best.isEmpty() && !best.get(0).sha256().equals(
            state.rules.getOrDefault(c.id(), best.get(best.size() - 1).sha256()));
    }

    /**
     * Rebuilds the launcher from its stock copy with this version of {@code c}. Only applying it would keep the
     * old version's code: its rules skip what is already there.
     */
    private void replaceVersion(ComponentProvider c, List<ComponentProvider> all) throws Exception {
        Path exe = launcherExe();
        if (exe == null || !Files.exists(exe)) {
            return; // applyComponent reports it
        }
        State state = loadState();
        byte[] data = Files.readAllBytes(exe);
        byte[] stock = stockCopyOf(data, state, all);
        byte[] rebuilt = rebuild(stock, state, all, null);
        if (!Arrays.equals(rebuilt, data)) {
            write(exe, state, stock, rebuilt);
            System.out.println("component: replaced the other version of '" + c.id() + "'");
        }
    }

    /** {@code stock} with every installed component, except {@code without}. */
    private byte[] rebuild(byte[] stock, State state, List<ComponentProvider> all, String without) throws Exception {
        for (Map.Entry<String, Boolean> e : state.installed.entrySet()) {
            if (e.getValue() && !e.getKey().equals(without) && all.stream().noneMatch(p -> p.id().equals(e.getKey()))) {
                if (without == null) {
                    throw new IllegalStateException("the jar of installed component '" + e.getKey() + "' is missing");
                }
                // It must be possible to remove the others all the same, and this one after them.
                System.out.println("component: the jar of '" + e.getKey() + "' is missing, so the launcher no longer has it");
            }
        }
        byte[] rebuilt = stock;
        String page = fingerprintOf(stock);
        for (ComponentProvider p : all) {
            if (!p.id().equals(without) && state.installed.getOrDefault(p.id(), false)) {
                try {
                    rebuilt = patch(p, rebuilt, page, null);
                } catch (Exception e) {
                    if (p.id().equals(adding) || state.applied.getOrDefault(p.id(), true)) {
                        throw e;
                    }
                    // It was not in the launcher before either: it waits for a fix, which comes through our steps.
                    rebuilt = withUpdateStep(rebuilt);
                    System.out.println("component: '" + p.id() + "' still does not fit this launcher");
                }
            }
        }
        return rebuilt;
    }

    /** The newest engine in our folder, which the launcher's update runs; or null. */
    private Path engineJar() {
        Path newest = null;
        for (Path jar : engineJars(componentsDir)) {
            // The one without a version in its name comes last, and only wins when it is newer.
            if (newest == null || SelfUpdate.compareVersions(engineVersion(jar), engineVersion(newest)) > 0) {
                newest = jar;
            }
        }
        return newest;
    }

    private static List<Path> engineJars(Path dir) {
        List<Path> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> jars = Files.newDirectoryStream(dir, ENGINE_JARS)) {
                jars.forEach(j -> out.add(j.toAbsolutePath().normalize()));
            } catch (java.io.IOException e) {
                System.out.println("component: could not look for the engine (" + e + ")");
            }
        }
        out.sort(java.util.Comparator.comparing(j -> j.getFileName().toString().equals("launcher-patcher.jar")));
        return out;
    }

    private static String engineVersion(Path jar) {
        try {
            return SelfUpdate.versionOf(jar);
        } catch (java.io.IOException e) {
            return "0.0.0"; // damaged
        }
    }

    /** The engine in our folder when that is newer than this one, else null. It should then do the work. */
    public Path newerEngine() {
        Path stored = engineJar();
        return stored != null && SelfUpdate.runningJar() != null
            && SelfUpdate.compareVersions(engineVersion(stored), SelfUpdate.currentVersion()) > 0 ? stored : null;
    }

    /** Copies the running engine to our folder, unless a newer one is there. */
    private void storeEngine() {
        Path running = SelfUpdate.runningJar();
        if (running == null) {
            System.out.println("component: WARNING -- the engine does not run from a jar, so it keeps no copy of itself");
            return;
        }
        Path own = componentsDir.resolve(Updates.fileName(null, SelfUpdate.currentVersion())).toAbsolutePath().normalize();
        try {
            if (newerEngine() == null && !engineJars(componentsDir).contains(running.toAbsolutePath().normalize())
                    && !(Files.isRegularFile(own) && Arrays.equals(Files.readAllBytes(own), Files.readAllBytes(running)))) {
                Updates.store(own, Files.readAllBytes(running));
            }
        } catch (java.io.IOException e) {
            System.out.println("component: WARNING -- could not store the engine (" + e + ")");
        }
    }

    /** Only after the launcher was changed: until then its update step names the old one. */
    private void deleteOldEngines() {
        Path current = engineJar();
        List<Path> jars = engineJars(componentsDir);
        jars.addAll(engineJars(pendingDir));
        for (Path jar : jars) {
            if (!jar.equals(current) && current != null
                    && SelfUpdate.compareVersions(engineVersion(jar), engineVersion(current)) <= 0) {
                deleteQuietly(jar);
            }
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (java.io.IOException e) {
            // In use, for example by an engine that a newer one is replacing. The next update deletes it.
        }
    }

    /** Deletes what is only there for components, when there are none left. */
    public void cleanUp() {
        if (!loadState().installed.isEmpty()) {
            return;
        }
        engineJars(componentsDir).forEach(ComponentManager::deleteQuietly);
        for (String file : List.of(TRIED, CheckUpdates.LAST, CheckUpdates.LOG, CheckUpdates.LOCK,
                SwapUpdate.TRIED, UpdateScreen.FILE, UpdateScreen.PART, UpdateNotice.FILE, UpdateNotice.PART)) {
            deleteQuietly(componentsDir.resolve(file));
        }
        for (String folder : List.of(PENDING_DIR, "channel", "rules")) {
            Path dir = componentsDir.resolve(folder);
            if (Files.isDirectory(dir)) {
                try (java.util.stream.Stream<Path> files = Files.walk(dir)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(ComponentManager::deleteQuietly);
                } catch (java.io.IOException e) {
                    System.out.println("component: could not delete " + dir + " (" + e + ")");
                }
            }
        }
    }

    /** Adds the step to the launcher's update that applies the components again; see {@link UpdateStep}. */
    private void addUpdateStep(Map<String, byte[]> entries) {
        Path engineJar = engineJar();
        if (engineJar == null) {
            return;
        }
        State state = loadState();
        List<Path> dirs = new ArrayList<>();
        if (adding != null && clientDir != null) {
            dirs.add(clientDir.toAbsolutePath().normalize());
        }
        state.dirs.forEach((id, dir) -> {
            if (!id.equals(removing)) {
                dirs.add(Paths.get(dir));
            }
        });
        String leaving = removing == null ? null : state.dirs.get(removing);
        Path javaw = UpdateStep.findJavaw(dirs, leaving == null ? null : Paths.get(leaving));
        if (javaw == null) {
            System.out.println("component: WARNING -- found no Java for after a launcher update; that update will"
                + " remove the components");
            return;
        }
        Path home = installDir.toAbsolutePath().normalize();
        String later = System.getProperty(LATER_HOME, "");
        if (!later.isEmpty()) {
            engineJar = Paths.get(later).resolve(home.relativize(engineJar));
            home = Paths.get(later);
        }
        if (UpdateStep.edit(entries, javaw, engineJar, home)) {
            UpdateStep.addMessage(entries, home);
        }
    }

    private void storeJar(ComponentProvider c) {
        try {
            Path source = sourceOf(c);
            Path target = jarsDir.resolve(c.id() + ".jar");
            if (!Files.isRegularFile(source)) {
                System.out.println("component: WARNING -- '" + c.id() + "' does not run from a jar, so other"
                    + " clients cannot re-apply it");
            } else if (!source.equals(target.toAbsolutePath().normalize())) {
                Files.createDirectories(jarsDir);
                Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.out.println("component: WARNING -- could not store the jar of '" + c.id() + "' (" + e + ")");
        }
    }

    /** Whether {@code id} was added with this {@link #clientDir}. */
    boolean isOurs(String id) {
        String dir = loadState().dirs.get(id);
        return dir != null && clientDir != null && Paths.get(dir).equals(clientDir.toAbsolutePath().normalize());
    }

    String versionOfStored(String id) {
        try {
            return SelfUpdate.versionOf(jarsDir.resolve(id + ".jar"));
        } catch (java.io.IOException e) {
            return "";
        }
    }

    /** Whether {@code jar} is the file that {@code id} was installed with. */
    boolean isStored(String id, Path jar) throws java.io.IOException {
        Path stored = jarsDir.resolve(id + ".jar");
        return Files.isRegularFile(stored) && Arrays.equals(Files.readAllBytes(stored), Files.readAllBytes(jar));
    }

    void removeInstalled(String componentId) throws Exception {
        remove(componentId, launcherExe());
        cleanUp();
    }

    /** Removes a component from the installed launcher; see {@link #remove(String, Path)}. */
    public void remove(String componentId) {
        try {
            remove(componentId, launcherExe());
            System.out.println("component: '" + componentId + "' removed");
        } catch (Exception e) {
            System.err.println("component: could not remove '" + componentId + "' (" + e.getMessage() + ")");
            System.exit(1);
        }
    }

    /**
     * Removes a component from {@code exe}: rebuilds the launcher from its stock copy with only the
     * remaining components, then deletes the component's registry entries. The result is prepared in
     * memory, so a failure leaves the launcher and the state as they were.
     *
     * <p>Without a launcher only our own records are cleared, so that the component does not come back
     * once a launcher is installed again. A component that was never added counts as removed, unless
     * the launcher carries it all the same.
     */
    public void remove(String componentId, Path exe) throws Exception {
        removing = componentId;
        try {
            removeFrom(componentId, exe);
        } finally {
            removing = null;
        }
    }

    private void removeFrom(String componentId, Path exe) throws Exception {
        State state = loadState();
        boolean installed = state.installed.getOrDefault(componentId, false);
        List<ComponentProvider> all = discover();
        ComponentProvider target = all.stream().filter(p -> p.id().equals(componentId)).findFirst().orElse(null);
        if (!installed && target == null) {
            throw new IllegalStateException("there is no component with that id");
        }
        if (exe == null || !Files.exists(exe)) {
            System.out.println("component: Jagex Launcher not found; clearing the records of '" + componentId + "'");
            forget(componentId, state, target);
            return;
        }
        if (!installed) {
            if (carries(Files.readAllBytes(exe), target)) {
                throw new IllegalStateException("the launcher carries it, but there is no record of adding it");
            }
            System.out.println("component: '" + componentId + "' was not in the launcher");
            forget(componentId, state, target);
            return;
        }
        byte[] data = Files.readAllBytes(exe);
        byte[] stock = stockCopyOf(data, state, all);
        byte[] rebuilt = rebuild(stock, state, all, componentId);
        if (!Arrays.equals(rebuilt, data)) {
            write(exe, state, stock, rebuilt);
        }
        forget(componentId, state, target);
    }

    /** Clears everything recorded about a component: its state, registry entries and stored jar. */
    private void forget(String componentId, State state, ComponentProvider target) {
        state.installed.remove(componentId);
        state.applied.remove(componentId);
        state.dirs.remove(componentId);
        state.rules.remove(componentId);
        String plugin = state.pluginOf(componentId);
        String folder = state.folders.remove(componentId);
        state.plugins.remove(componentId);
        state.answers.remove(componentId);
        saveState(state);
        if (target != null) {
            for (RegistryEntry reg : target.registryEntries()) {
                Registry.delete(reg);
            }
        }
        try {
            closeJars();
            Files.deleteIfExists(jarsDir.resolve(componentId + ".jar"));
            if (state.installed.keySet().stream().noneMatch(id -> state.pluginOf(id).equals(plugin))) {
                Files.deleteIfExists(pendingDir.resolve(Updates.fileName(plugin, null)));
            }
            rulesets.forget(componentId);
        } catch (java.io.IOException e) {
            // Still open in another process; without a state entry it is never loaded again.
        }
        if (folder != null) {
            deleteFolder(Paths.get(folder));
        }
        cleanUp();
    }

    /** The stock launcher {@code data} was patched from, or {@code data} itself when it is stock. */
    private byte[] stockCopyOf(byte[] data, State state, List<ComponentProvider> all) throws Exception {
        // After everything was removed both are the stock page. Then the launcher itself is the one to use: an
        // update can change the program without changing the page.
        if (state.stock != null && !state.stock.equals(state.patched) && fingerprintOf(data).equals(state.patched)) {
            return backupOf(state.stock);
        }
        if (state.nextStock != null && !state.nextStock.equals(state.nextPatched)
                && fingerprintOf(data).equals(state.nextPatched)) {
            return backupOf(state.nextStock);
        }
        if (isStock(data, all)) {
            // The clients are stock, but the launcher can still have our step; see keepUpdateStep.
            return UpdateStep.isIn(Datastore.readZip(Datastore.decryptZip(Datastore.splitBlob(data))))
                ? backupOf(fingerprintOf(data)) : data;
        }
        throw new IllegalStateException("the launcher was patched by an older version or another tool, so there is"
            + " no known stock copy; reinstall or restore the stock Jagex Launcher first");
    }

    private byte[] backupOf(String fingerprint) throws Exception {
        Path backup = backupDir.resolve(fingerprint + ".exe");
        if (Files.isRegularFile(backup)) {
            byte[] copy = Files.readAllBytes(backup);
            if (fingerprintOf(copy).equals(fingerprint)) {
                return copy;
            }
        }
        throw new IllegalStateException("the stock launcher copy " + backup + " is missing or damaged");
    }

    /** Whether the launcher has only its built-in clients and no trace of any known component. */
    private boolean isStock(byte[] data, List<ComponentProvider> all) throws Exception {
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(Datastore.splitBlob(data)));
        String jsName = Datastore.findBundle(entries);
        if (jsName == null) {
            return false;
        }
        String js = new String(entries.get(jsName), StandardCharsets.UTF_8);
        Matcher clients = SpaPatcher.clientsArrayPattern(Config.load()).matcher(js);
        if (!clients.find() || !clients.group().matches("\\[\"osrs_[a-z]+\"(,\"osrs_[a-z]+\")*\\]")) {
            return false;
        }
        return all.stream().noneMatch(p -> hasTraceOf(p, entries, js));
    }

    /** Whether the launcher carries {@code c}. One that cannot be read was not patched by us. */
    private boolean carries(byte[] data, ComponentProvider c) {
        try {
            Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(Datastore.splitBlob(data)));
            String jsName = Datastore.findBundle(entries);
            return jsName != null && hasTraceOf(c, entries, new String(entries.get(jsName), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether the launcher files hold a workflow or a rule marker of {@code p}. */
    private boolean hasTraceOf(ComponentProvider p, Map<String, byte[]> entries, String js) {
        for (String yaml : p.workflowYamls(p.clientId(), p.label(), clientDirFor(p)).keySet()) {
            if (entries.containsKey(yaml)) {
                return true;
            }
        }
        for (Rulesets.Ruleset ruleset : rulesets.of(p, null, versionOf(p))) {
            for (Rule rule : RulesRepository.parseRules(ruleset.text)) {
                if (rule.marker != null && js.contains(rule.marker)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Backs up {@code stock} (null when unknown) and notes in {@code state} what {@code patched} came from. */
    private void recordPatch(State state, byte[] stock, byte[] patched) throws Exception {
        used.forEach((id, ruleset) -> {
            state.rules.put(id, ruleset.sha256());
            rulesets.worked(id, ruleset);
        });
        used.clear();
        if (stock == null) {
            state.stock = null;
            state.patched = null;
            return;
        }
        state.stock = fingerprintOf(stock);
        state.patched = fingerprintOf(patched);
        state.nextStock = null;
        state.nextPatched = null;
        Path backup = backupDir.resolve(state.stock + ".exe");
        if (!Files.isRegularFile(backup) || !Arrays.equals(Files.readAllBytes(backup), stock)) {
            Updates.store(backup, stock);
            System.out.println("component: saved stock launcher copy " + backup.getFileName());
        }
    }

    /**
     * Applies every installed component to {@code exe}, after an update replaced it. One that fails does not
     * keep the others out. Of each component the downloaded newer version is tried first, then the current one.
     *
     * @return the ids of the components that failed
     */
    public List<String> applyInstalled(Path exe) throws Exception {
        State state = loadState();
        List<String> failed = new ArrayList<>();
        if (!state.installed.containsValue(true)) {
            return failed;
        }
        if (SelfUpdate.runningJar() != null) {
            storeEngine();
        }
        List<ComponentProvider> all = discover();
        byte[] data = Files.readAllBytes(exe);
        byte[] stock = null;
        try {
            stock = stockCopyOf(data, state, all);
        } catch (IllegalStateException e) {
            System.out.println("component: WARNING -- removal will not be possible: " + e.getMessage());
        }
        // From the stock copy, because the code of an older version cannot be taken out of the launcher.
        byte[] result = stock == null ? data : stock;
        String page = stock == null ? null : fingerprintOf(stock);
        used.clear();
        try {
            result = withUpdateStep(result);
            if (Arrays.equals(data, stock) && result != stock) {
                // First only our step. It then stays when we are stopped, and the next update tries again.
                write(exe, state, stock, result);
                data = result;
            }
        } catch (Exception e) {
            System.out.println("component: could not add the step to the launcher's update (" + e.getMessage() + ")");
        }
        List<ComponentProvider> applied = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        for (Map.Entry<String, Boolean> e : state.installed.entrySet()) {
            if (e.getValue() && all.stream().noneMatch(c -> c.id().equals(e.getKey()))) {
                System.out.println("component: the jar of '" + e.getKey() + "' is missing");
                failed.add(e.getKey());
            }
        }
        for (ComponentProvider c : all) {
            if (!state.installed.getOrDefault(c.id(), false)) {
                continue;
            }
            ComponentProvider newer = pending(c);
            for (ComponentProvider version : newer == null ? List.of(c) : List.of(newer, c)) {
                String name = "'" + c.id() + "' " + versionOf(version);
                try {
                    if (version == newer) {
                        version.prepare();
                    }
                    result = patch(version, result, page, null);
                    applied.add(version);
                    System.out.println("component: applied " + name + (version == newer ? ", which is new" : ""));
                    if (version == newer) {
                        updated.add(c.id());
                    }
                    break;
                } catch (Exception | LinkageError e) {
                    System.out.println("component: " + name + " failed to apply (" + e.getMessage() + ")");
                    if (version == c) {
                        failed.add(c.id());
                    }
                }
            }
        }
        Notices notices = new Notices();
        for (ComponentProvider c : applied) {
            state.applied.put(c.id(), true);
        }
        for (ComponentProvider c : all) {
            if (failed.contains(c.id())) {
                System.out.println("component: '" + c.id() + "' waits for a fix");
                notices.add(c.label() + " does not work with this version of the Jagex Launcher yet. "
                    + (updatesOf(c) == null ? "Look for a new version of it."
                        : "It comes back by itself when there is a fix."));
                state.applied.put(c.id(), false);
            }
        }
        try {
            // A launcher that has nothing else of ours stays as it is.
            result = Arrays.equals(result, stock) ? result : notices.addTo(result);
        } catch (Exception e) {
            System.out.println("component: could not add a notification (" + e.getMessage() + ")");
        }
        if (!Arrays.equals(data, result)) {
            write(exe, state, stock, result);
        } else {
            saveState(state);
        }
        for (ComponentProvider c : applied) {
            try {
                writeRegistry(c);
            } catch (Exception e) {
                System.out.println("component: could not write the registry entries of '" + c.id() + "' (" + e + ")");
                failed.add(c.id());
            }
        }
        closeJars();
        for (String id : List.copyOf(updated)) {
            try {
                Updates.store(jarsDir.resolve(id + ".jar"),
                    Files.readAllBytes(pendingDir.resolve(Updates.fileName(state.pluginOf(id), null))));
            } catch (java.io.IOException e) {
                System.out.println("component: could not store the new version of '" + id + "' (" + e + ")");
                updated.remove(id); // keeps the download, for the next time
            }
        }
        for (String id : updated) {
            // A component of the same plugin that could not use it, tries again later.
            if (state.installed.keySet().stream().allMatch(o -> updated.contains(o) || !state.pluginOf(o).equals(state.pluginOf(id)))) {
                deleteQuietly(pendingDir.resolve(Updates.fileName(state.pluginOf(id), null)));
            }
        }
        deleteOldEngines();
        try {
            Files.write(componentsDir.resolve(TRIED), whatThereIs(state).getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            System.out.println("component: could not store what was tried (" + e + ")");
        }
        return failed;
    }

    /**
     * Whether {@link #applyInstalled} could now do more for the running launcher {@code exe} than it did before: something
     * newer was downloaded, and that exact combination was not tried yet. Changes nothing.
     */
    boolean hasSomethingNew(Path exe) throws Exception {
        State state = loadState();
        Path tried = componentsDir.resolve(TRIED);
        if (!state.installed.containsValue(true) || state.patched == null
                || Files.isRegularFile(tried) && Files.readString(tried).equals(whatThereIs(state))) {
            return false;
        }
        boolean something = pendingEngine() != null;
        try {
            for (ComponentProvider c : discover()) {
                something |= state.installed.getOrDefault(c.id(), false)
                    && (!state.applied.getOrDefault(c.id(), true) || pending(c) != null || hasOtherRules(c));
            }
        } finally {
            closeJars();
        }
        // Another launcher than the one we changed is not ours to touch here.
        return something && fingerprintOf(Files.readAllBytes(exe)).equals(state.patched);
    }

    /** The engine, the launcher, and every plugin and download, with their checksums. */
    private String whatThereIs(State state) throws java.io.IOException {
        List<String> out = new ArrayList<>(List.of("engine " + SelfUpdate.currentVersion(), "launcher " + state.stock));
        for (Path folder : List.of(jarsDir, pendingDir, componentsDir.resolve("channel"))) {
            if (Files.isDirectory(folder)) {
                try (java.util.stream.Stream<Path> files = Files.walk(folder)) {
                    for (Path file : (Iterable<Path>) files.sorted()::iterator) {
                        String name = file.getFileName().toString();
                        if (Files.isRegularFile(file) && (name.endsWith(".jar") || name.endsWith(".json"))) {
                            out.add(componentsDir.relativize(file) + " " + Bytes.sha256Hex(Files.readAllBytes(file)));
                        }
                    }
                }
            }
        }
        return String.join("\n", out);
    }

    /** Where fixes for {@code c} come from, or null. */
    private Updates.Source updatesOf(ComponentProvider c) {
        Updates.Source own = Updates.source(componentsDir, c.updateUrl(), c.updateKey());
        return own == null && c.engineRules() ? Updates.engineSource(componentsDir) : own;
    }

    private void write(Path exe, State state, byte[] stock, byte[] patched) throws Exception {
        recordPatch(state, stock, patched);
        if (stock != null) {
            // Known before the launcher changes: stopping between that and saving the state would make removal impossible.
            State before = loadState();
            before.nextStock = state.stock;
            before.nextPatched = state.patched;
            saveState(before);
        }
        PatchOps.replace(exe, patched);
        saveState(state);
    }

    /** {@code data} with only our step in the launcher's update, or {@code data} itself when that cannot be added. */
    private byte[] withUpdateStep(byte[] data) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        byte[] before = entries.get(UpdateStep.YAML);
        addUpdateStep(entries);
        return Arrays.equals(before, entries.get(UpdateStep.YAML)) ? data
            : Bytes.concat(blob.prefix, Datastore.encryptBlob(blob, Datastore.writeZip(entries)));
    }

    // ---------------------------------------------------------------- newer versions

    /**
     * Downloads newer versions of the engine, the installed components and their rulesets, to use after an update.
     *
     * @return whether everything that is released is here now
     */
    public boolean fetchUpdates(PatchChannel.Fetcher fetcher) {
        return fetchUpdates(fetcher, (id, state) -> { });
    }

    /** @param progress see {@link Updates#fetch} */
    boolean fetchUpdates(PatchChannel.Fetcher fetcher, BiConsumer<String, String> progress) {
        State state = loadState();
        List<Updates.Source> sources = new ArrayList<>();
        List<Updates.Wanted> wanted = new ArrayList<>();
        Map<String, List<String>> components = new LinkedHashMap<>();
        Updates.Source engine = Updates.engineSource(componentsDir);
        if (engine != null && state.installed.containsValue(true)) {
            sources.add(engine);
            if (SelfUpdate.runningJar() != null) {
                wanted.add(new Updates.Wanted(engine, null, SelfUpdate.currentVersion(), pendingDir));
            }
        }
        for (ComponentProvider c : discover()) {
            Updates.Source source = Updates.source(componentsDir, c.updateUrl(), c.updateKey());
            if (source != null && state.installed.getOrDefault(c.id(), false)) {
                String plugin = state.pluginOf(c.id());
                if (!components.containsKey(plugin)) {
                    sources.add(source);
                    wanted.add(new Updates.Wanted(source, plugin, versionOf(c), pendingDir));
                }
                components.computeIfAbsent(plugin, p -> new ArrayList<>()).add(c.id());
            }
        }
        closeQuietly();
        return Updates.fetch(sources, wanted, fetcher, (plugin, what) -> {
            if (plugin == null || !components.containsKey(plugin)) {
                progress.accept(plugin, what);
            } else {
                components.get(plugin).forEach(id -> progress.accept(id, what));
            }
        });
    }

    /** What {@link UpdateScreen} shows: the installed components and the engine, with the newer versions that were downloaded. */
    Map<String, Object> versions() throws Exception {
        State state = loadState();
        refused.clear();
        List<Object> plugins = new ArrayList<>();
        for (ComponentProvider c : discover()) {
            if (state.installed.getOrDefault(c.id(), false)) {
                ComponentProvider newer = pending(c);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", c.id());
                row.put("name", c.label());
                row.put("version", versionOf(c));
                row.put("next", newer == null ? "" : versionOf(newer));
                row.put("note", testedWith(sourceOf(newer == null ? c : newer)));
                row.put("state", refused.contains(c.id()) ? UpdateScreen.FAILED : "");
                plugins.add(row);
            }
        }
        closeQuietly();
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("version", SelfUpdate.currentVersion());
        Path newerEngine = pendingEngine();
        engine.put("next", newerEngine == null ? "" : SelfUpdate.versionOf(newerEngine));
        engine.put("note", testedWith(newerEngine == null ? SelfUpdate.runningJar() : newerEngine));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plugins", plugins);
        out.put("engine", engine);
        return out;
    }

    /** The installed components for which a better ruleset is here than the one that they use. */
    Set<String> withOtherRules() {
        Set<String> out = new HashSet<>();
        for (ComponentProvider c : discover()) {
            if (hasOtherRules(c)) {
                out.add(c.id());
            }
        }
        closeQuietly();
        return out;
    }

    /** The version of component {@code id} that is installed now, or of the engine when that is null. */
    String installedVersion(String id) {
        Path jar = id == null ? engineJar() : jarsDir.resolve(id + ".jar");
        return jar == null ? "" : engineVersion(jar);
    }

    /** The newest launcher that {@code jar} was tested with, or nothing when it does not say. */
    private static String testedWith(Path jar) throws java.io.IOException {
        String tested = jar != null && Files.isRegularFile(jar) ? SelfUpdate.attributeOf(jar, "Tested-Launcher") : null;
        return tested == null || tested.isEmpty() ? "" : "tested with launcher " + tested;
    }

    /** The downloaded newer version of {@code c}, or null. */
    private ComponentProvider pending(ComponentProvider c) {
        String id = loadState().pluginOf(c.id());
        Path file = pendingDir.resolve(Updates.fileName(id, null));
        Updates.Jar jar = Updates.jar(Updates.source(componentsDir, c.updateUrl(), c.updateKey()), id);
        try {
            if (!Files.isRegularFile(file) || jar == null
                    || SelfUpdate.compareVersions(jar.version, versionOf(c)) <= 0) {
                return null;
            }
            if (!jar.is(file)) {
                refused.add(c.id());
                System.out.println("component: the download of '" + c.id() + "' is not the released " + jar.version
                    + "; not used");
                return null;
            }
        } catch (java.io.IOException e) {
            System.out.println("component: could not read " + file + " (" + e + ")");
            return null;
        }
        if (jar.minEngineVersion > SelfUpdate.ENGINE_VERSION) {
            System.out.println("component: '" + c.id() + "' " + jar.version + " needs a newer engine");
            return null;
        }
        ComponentProvider plugin = loadPlugin(file, id);
        Map<String, String> answers = loadState().answers.getOrDefault(c.id(), Map.of());
        if (plugin != null && plugin.questions().stream()
                .anyMatch(q -> q.required && answers.getOrDefault(q.key, "").isEmpty())) {
            System.out.println("component: '" + c.id() + "' " + jar.version + " has a new question; run the installer to answer it");
            return null;
        }
        ComponentProvider newer = plugin == null ? null : configured(plugin, c.id());
        if (newer == null) {
            refused.add(c.id());
        }
        return newer;
    }

    /** The downloaded newer version of the engine, or null. */
    Path pendingEngine() throws java.io.IOException {
        Updates.Jar jar = Updates.jar(Updates.engineSource(componentsDir), null);
        if (jar == null || SelfUpdate.runningJar() == null
                || SelfUpdate.compareVersions(jar.version, SelfUpdate.currentVersion()) <= 0) {
            return null;
        }
        Path file = pendingDir.resolve(Updates.fileName(null, jar.version)).toAbsolutePath().normalize();
        return jar.is(file) ? file : null;
    }

    // ---------------------------------------------------------------- applying

    /** Applies a component to the installed launcher; see {@link #applyComponent(ComponentProvider, Path)}. */
    public void applyComponent(ComponentProvider c) throws Exception {
        applyComponent(c, launcherExe());
    }

    /** Applies a component to {@code exe}: patches it with the ruleset + yaml, then writes the registry. */
    public void applyComponent(ComponentProvider c, Path exe) throws Exception {
        if (exe == null || !Files.exists(exe)) {
            throw new IllegalStateException("Jagex Launcher not found");
        }
        byte[] data = Files.readAllBytes(exe);
        State state = loadState();
        byte[] stock = null;
        IllegalStateException unknown = null;
        try {
            stock = stockCopyOf(data, state, discover());
        } catch (IllegalStateException e) {
            unknown = e;
        }
        used.clear();
        // When the launcher has it already, another ruleset could add its code a second time.
        String only = fingerprintOf(data).equals(state.patched) ? state.rules.get(c.id()) : null;
        byte[] patched = patch(c, data, stock == null ? null : fingerprintOf(stock), only);
        if (patched != data) {
            if (unknown != null) {
                System.out.println("component: WARNING -- removal will not be possible: " + unknown.getMessage());
            }
            write(exe, state, stock, patched);
        }
        writeRegistry(c);
    }

    private void writeRegistry(ComponentProvider c) throws Exception {
        for (RegistryEntry reg : c.registryEntries()) {
            Map<String, String> values = new LinkedHashMap<>(reg.values);
            values.replaceAll((name, value) -> value.replace("{installDir}", clientDirFor(c)));
            Registry.write(new RegistryEntry(reg.hive, reg.subkey, values));
        }
    }

    /**
     * Returns {@code data} with the component's ruleset, workflow yamls and post-apply hook applied, or
     * {@code data} itself when nothing changes. Writes nothing. The client rules are not repeatable, so a
     * launcher that already lists the component's client only has its yamls refreshed.
     */
    byte[] patch(ComponentProvider c, byte[] data) throws Exception {
        return patch(c, data, null, null);
    }

    /**
     * As above. Tries the rulesets of {@link Rulesets#of} until one fits. One that leaves a feature out is only used when
     * none fits completely.
     *
     * @param page the checksum of the stock launcher's page, or null to take it from {@code data}
     * @param only the checksum of the only ruleset to use, or null
     */
    private byte[] patch(ComponentProvider c, byte[] data, String page, String only) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(c.getClass().getClassLoader()); // for Snippets
        try {
            List<Rulesets.Ruleset> candidates = rulesets.of(c, page == null ? fingerprintOf(data) : page, versionOf(c));
            if (candidates.isEmpty()) {
                return data;
            }
            if (only != null && candidates.stream().anyMatch(r -> r.sha256().equals(only))) {
                candidates.removeIf(r -> !r.sha256().equals(only));
            }
            byte[] partly = null;
            Rulesets.Ruleset partlyWith = null;
            Exception last = null;
            for (Rulesets.Ruleset ruleset : candidates) {
                try {
                    List<String> status = new ArrayList<>();
                    byte[] patched = patchWith(c, data, ruleset, status);
                    if (status.stream().noneMatch(line -> line.contains(": left out with "))) {
                        return use(c, ruleset, patched);
                    }
                    if (partly == null) {
                        partly = patched;
                        partlyWith = ruleset;
                    }
                } catch (Exception e) {
                    last = e;
                    if (candidates.size() > 1) {
                        System.out.println("component: '" + c.id() + "': " + ruleset.name + " does not fit ("
                            + e.getMessage() + ")");
                    }
                }
            }
            if (partly != null) {
                return use(c, partlyWith, partly);
            }
            throw last;
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    private byte[] use(ComponentProvider c, Rulesets.Ruleset ruleset, byte[] patched) {
        used.put(c.id(), ruleset);
        if (ruleset.downloaded) {
            System.out.println("component: '" + c.id() + "' uses " + ruleset.name);
        }
        return patched;
    }

    private byte[] patchWith(ComponentProvider c, byte[] data, Rulesets.Ruleset ruleset, List<String> status)
            throws Exception {
        String rulesetJson = ruleset.text;
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        String clientId = c.clientId();
        if (rulesetJson.contains("{{clientId}}") || rulesetJson.contains("{{member}}")) {
            RulesRepository.requireValidClientId(clientId);
        }
        Map<String, String> yamls = c.workflowYamls(clientId, c.label(), clientDirFor(c));
        String jsName = Datastore.findBundle(entries);
        if (jsName == null) {
            throw new IllegalStateException("SPA bundle assets/index-*.js not found");
        }
        String js = new String(entries.get(jsName), StandardCharsets.UTF_8);
        Matcher clients = SpaPatcher.clientsArrayPattern(Config.load()).matcher(js);
        boolean present = !yamls.isEmpty() && clients.find() && clients.group().contains("\"" + clientId + "\"");
        for (String name : yamls.keySet()) {
            if (!present && entries.containsKey(name)) {
                throw new IllegalStateException("the launcher has its own workflow " + name
                    + "; choose another client id than '" + clientId + "'");
            }
        }
        Map<String, byte[]> before = new LinkedHashMap<>(entries);
        for (Map.Entry<String, String> wf : yamls.entrySet()) {
            entries.put(wf.getKey(), wf.getValue().getBytes(StandardCharsets.UTF_8));
        }
        if (!present) {
            List<Rule> rules = RulesRepository.parseRules(rulesetJson);
            Map<String, String> vars = new HashMap<>(RulesRepository.vars(clientId, c.label(), Config.load()));
            vars.putAll(c.vars());
            String patched = RuleEngine.apply(js, rules, vars, new StringBuilder(), status);
            entries.put(jsName, patched.getBytes(StandardCharsets.UTF_8));
            c.postApply(entries);
            System.out.println("component: ruleset '" + c.id() + "' fits (" + rules.size() + " rules)");
        }
        addUpdateStep(entries);
        boolean same = entries.keySet().equals(before.keySet())
            && entries.entrySet().stream().allMatch(e -> Arrays.equals(e.getValue(), before.get(e.getKey())));
        if (present || same) {
            System.out.println("component: '" + c.id() + "' is already in the launcher"
                + (same ? "; left unchanged" : "; updated its workflows"));
        }
        if (same) {
            return data;
        }
        return Bytes.concat(blob.prefix, Datastore.encryptBlob(blob, Datastore.writeZip(entries)));
    }

    /**
     * Tries every plugin on the classpath on {@code data}, a stock launcher, one after the other. Writes nothing.
     *
     * @return what does not fit, or only partly; empty when all is well
     */
    public static List<String> check(byte[] data) throws Exception {
        // A folder that does not exist: what is installed on this PC does not matter here.
        ComponentManager manager = new ComponentManager(Paths.get(System.getProperty("java.io.tmpdir"),
            "no-components-" + java.util.UUID.randomUUID()));
        List<String> problems = new ArrayList<>();
        List<ComponentProvider> all = manager.discover();
        if (all.isEmpty()) {
            problems.add("there is no plugin on the classpath");
        }
        for (ComponentProvider c : all) {
            for (Rulesets.Ruleset ruleset : manager.rulesets.of(c, fingerprintOf(data), versionOf(c))) {
                List<String> status = new ArrayList<>();
                try {
                    data = manager.patchWith(c, data, ruleset, status);
                    status.stream().filter(line -> line.contains(": left out with "))
                        .forEach(line -> problems.add(c.id() + ": " + line.trim()));
                } catch (Exception e) {
                    problems.add(c.id() + ": " + e.getMessage());
                }
            }
        }
        return problems;
    }

    /** The bundle fingerprint of a launcher (sha256 of its decrypted SPA bundle). */
    public static String fingerprintOf(byte[] data) throws Exception {
        Datastore.Blob blob = Datastore.splitBlob(data);
        Map<String, byte[]> entries = Datastore.readZip(Datastore.decryptZip(blob));
        String jsName = Datastore.findBundle(entries);
        if (jsName == null) {
            throw new IllegalStateException("SPA bundle not found");
        }
        return Bytes.sha256Hex(entries.get(jsName));
    }

    /** The component state: which are installed + applied. */
    public static final class State {
        public final Map<String, Boolean> installed = new LinkedHashMap<>();
        public final Map<String, Boolean> applied = new LinkedHashMap<>();
        /** Fingerprint of the stock launcher the current patch was built from (its backup's name), or null. */
        String stock;
        /** Fingerprint of the launcher after our last patch, or null. */
        String patched;
        /** The same for a change that was started. They only stay when we were stopped before it was recorded. */
        String nextStock;
        String nextPatched;
        /** The folder each component's client was installed in when it was added. */
        final Map<String, String> dirs = new LinkedHashMap<>();
        /** The checksum of the ruleset each component was added with. */
        final Map<String, String> rules = new LinkedHashMap<>();
        /** Of components that a plugin made for the user's answers: the plugin, the answers and the folder with its files. */
        final Map<String, String> plugins = new LinkedHashMap<>();
        final Map<String, Map<String, String>> answers = new LinkedHashMap<>();
        final Map<String, String> folders = new LinkedHashMap<>();

        /** The id in the releases of the component {@code id}. */
        String pluginOf(String id) {
            return plugins.getOrDefault(id, id);
        }

        @SuppressWarnings("unchecked")
        public static State load(String json) {
            State s = new State();
            try {
                Map<String, Object> doc = (Map<String, Object>) Json.parse(json);
                Map<String, Object> inst = (Map<String, Object>) doc.get("installed");
                if (inst != null) {
                    for (Map.Entry<String, Object> e : inst.entrySet()) {
                        s.installed.put(e.getKey(), Boolean.TRUE.equals(e.getValue()));
                    }
                }
                Map<String, Object> app = (Map<String, Object>) doc.get("applied");
                if (app != null) {
                    for (Map.Entry<String, Object> e : app.entrySet()) {
                        s.applied.put(e.getKey(), Boolean.TRUE.equals(e.getValue()));
                    }
                }
                Map<String, Object> dirs = (Map<String, Object>) doc.get("dirs");
                if (dirs != null) {
                    for (Map.Entry<String, Object> e : dirs.entrySet()) {
                        s.dirs.put(e.getKey(), (String) e.getValue());
                    }
                }
                Map<String, Object> rules = (Map<String, Object>) doc.get("rules");
                if (rules != null) {
                    rules.forEach((id, sha256) -> s.rules.put(id, (String) sha256));
                }
                texts(doc.get("plugins"), s.plugins);
                texts(doc.get("folders"), s.folders);
                Map<String, Object> answers = (Map<String, Object>) doc.get("answers");
                if (answers != null) {
                    answers.forEach((id, given) -> texts(given, s.answers.computeIfAbsent(id, i -> new LinkedHashMap<>())));
                }
                s.stock = (String) doc.get("stock");
                s.patched = (String) doc.get("patched");
                s.nextStock = (String) doc.get("nextStock");
                s.nextPatched = (String) doc.get("nextPatched");
            } catch (Exception e) {
                throw new IllegalStateException("the list of installed plugins, components\\" + STATE_FILE
                    + ", is damaged. Delete that file and add your plugins again", e);
            }
            return s;
        }

        private static void texts(Object section, Map<String, String> out) {
            if (section != null) {
                ((Map<?, ?>) section).forEach((key, value) -> out.put((String) key, (String) value));
            }
        }

        public String save() {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("installed", installed);
            doc.put("applied", applied);
            doc.put("dirs", dirs);
            doc.put("rules", rules);
            if (!plugins.isEmpty()) {
                doc.put("plugins", plugins);
                doc.put("answers", answers);
                doc.put("folders", folders);
            }
            if (stock != null) {
                doc.put("stock", stock);
                doc.put("patched", patched);
            }
            if (nextStock != null) {
                doc.put("nextStock", nextStock);
                doc.put("nextPatched", nextPatched);
            }
            return Json.write(doc);
        }
    }
}
