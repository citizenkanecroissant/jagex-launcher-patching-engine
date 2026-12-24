package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import better.jagexlauncher.launcher.core.channel.PatchChannel;
import better.jagexlauncher.launcher.core.channel.SelfUpdate;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Downloads that cannot be checked are refused. */
class ChannelRefusalTest {

    private static final String URL = "https://x/manifest.json";
    private static final String MANIFEST = "{\"schemaVersion\":1,\"rulesets\":[],\"patcher\":{\"latest\":"
        + "{\"version\":\"99.0.0\",\"url\":\"https://x/engine.jar\"}}}";

    @TempDir
    Path dir;

    @BeforeEach
    void useAChannel() {
        System.setProperty("betterjagexlauncher.channelDir", dir.toString());
        System.setProperty("betterjagexlauncher.channelUrl", URL);
        System.setProperty("betterjagexlauncher.channelSigningKey", "none");
    }

    @AfterEach
    void stopUsingIt() {
        System.clearProperty("betterjagexlauncher.channelDir");
        System.clearProperty("betterjagexlauncher.channelUrl");
        System.clearProperty("betterjagexlauncher.channelSigningKey");
    }

    private static final PatchChannel.Fetcher FETCHER = url -> url.equals(URL) ? MANIFEST : "a jar";

    @Test
    void anEngineWithoutChecksum() throws Exception {
        Path jar = Files.write(dir.resolve("engine.jar"), new byte[] {1});
        assertFalse(SelfUpdate.tryUpdate(jar, FETCHER));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(jar));
        assertFalse(Files.exists(dir.resolve("engine.jar.new")));
    }

    @Test
    void aManifestWhenTheKeyIsNotValid() {
        System.setProperty("betterjagexlauncher.channelSigningKey", "not base64!");
        assertNull(PatchChannel.manifestText(URL, FETCHER));
    }
}
