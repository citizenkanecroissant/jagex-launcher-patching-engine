package better.jagexlauncher.launcher;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import better.jagexlauncher.launcher.core.ComponentManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Removal without a Jagex Launcher; {@link ContainerMatrix} covers it on a real one. */
class ComponentRemovalTest {

    @TempDir
    Path home;

    @Test
    void clearsTheRecordsWhenTheLauncherIsMissing() throws Exception {
        ComponentManager manager = new ComponentManager(home);
        ComponentManager.State state = new ComponentManager.State();
        state.installed.put(TestComponentProvider.ID, true);
        state.installed.put("other", true);
        manager.saveState(state);
        Path jar = home.resolve("components/jars/" + TestComponentProvider.ID + ".jar");
        Files.createDirectories(jar.getParent());
        Files.createFile(jar);

        manager.remove(TestComponentProvider.ID, home.resolve("missing.exe"));

        assertFalse(manager.loadState().installed.containsKey(TestComponentProvider.ID));
        assertTrue(manager.loadState().installed.get("other"));
        assertFalse(Files.exists(jar));
    }

    @Test
    void aDamagedListDoesNotCountAsAnEmptyOne() throws Exception {
        Path list = Files.createDirectories(home.resolve("components")).resolve("state.json");
        Files.writeString(list, "{\"installed\": {\"mca\": tr");
        ComponentManager manager = new ComponentManager(home);
        String message = assertThrows(IllegalStateException.class, manager::loadState).getMessage();
        assertTrue(message.contains("damaged"), message);
        assertThrows(IllegalStateException.class, () -> manager.applyInstalled(home.resolve("missing.exe")));
        assertTrue(Files.readString(list).endsWith("tr"));
    }

    @Test
    void waitsForAProgramThatHoldsTheList() throws Exception {
        ComponentManager manager = new ComponentManager(home);
        ComponentManager.State state = new ComponentManager.State();
        state.installed.put("one", true);
        manager.saveState(state);
        java.nio.channels.FileChannel held = java.nio.channels.FileChannel.open(home.resolve("components/state.json"),
            java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(400);
                held.close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        release.start();
        assertTrue(manager.loadState().installed.get("one"));
        release.join();
    }

    @Test
    void refusesAnUnknownComponent() {
        assertThrows(IllegalStateException.class,
            () -> new ComponentManager(home).remove("unknown", home.resolve("missing.exe")));
    }
}
