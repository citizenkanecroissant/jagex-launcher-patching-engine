package better.jagexlauncher.launcher;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Reports every check of {@link ChannelChecks} as a test of its own. */
class PatchChannelTest {

    @TestFactory
    Stream<DynamicTest> channel() throws Exception {
        return ChannelChecks.run().stream()
            .map(c -> DynamicTest.dynamicTest(c.name, () -> assertTrue(c.ok, c.detail)));
    }
}
