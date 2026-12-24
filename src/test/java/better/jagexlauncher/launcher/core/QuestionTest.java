package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QuestionTest {

    @TempDir
    Path dir;

    @Test
    void aPathCanHaveTheQuotesOfWindows() throws Exception {
        Question q = Question.file("jar", "The jar", "jar");
        String path = Files.createFile(dir.resolve("a client.jar")).toString();
        assertEquals(path, q.tidy("\"" + path + "\""));
        assertEquals(path, q.tidy(path));
        assertNull(q.problemWith(path));
        assertTrue(q.problemWith("a\"b.jar").contains("not a path"));
        assertEquals("\"x\"", Question.text("name", "The name", "").tidy("\"x\""));
    }

    @Test
    void neverTakesAnotherLauncher() {
        String path = "C:\\Users\\\u0436ukasz\\Jagex Launcher\\JagexLauncher.exe";
        assertTrue(ShortPath.isGarbled(path.replace('\u0436', '?'), path));
        assertFalse(ShortPath.isGarbled("C:\\Temp\\?ukasz\\launcher\\JagexLauncher.exe", path));
        assertFalse(ShortPath.isGarbled("C:\\Temp\\?ukasz\\JagexLauncher.exe", "C:\\Program Files\\JagexLauncher.exe"));
        assertFalse(ShortPath.isGarbled(path.replace('\u0436', '?').replace("ukasz", "other"), path));
        assertFalse(ShortPath.isGarbled(path, path.replace('\u0436', 'x')));
    }

    @Test
    void javaGetsAPathThatItCanRead() throws Exception {
        assertEquals(dir, ShortPath.of(dir));
        Path hard = Files.createDirectories(dir.resolve("\u0141ukasz \u0436/a b"));
        Path readable = ShortPath.of(hard.resolve("not there.txt"));
        assertTrue(readable.toString().chars().allMatch(c -> c < 128), readable.toString());
        assertEquals("not there.txt", readable.getFileName().toString());
        assertTrue(Files.isSameFile(hard, readable.getParent()));
        Path file = Files.createFile(hard.resolve("A long name.exe"));
        assertEquals("A long name.exe", ShortPath.of(file).getFileName().toString());
    }
}
