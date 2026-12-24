package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import com.sun.nio.file.ExtendedOpenOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Putting the old launcher back while another program holds a new file. {@code DownloadMatrix} tests the rest. */
class SwapUpdateTest {

    @TempDir
    Path dir;
    private Path file;
    private SwapUpdate swap;

    @BeforeEach
    void replaceOneFile() throws Exception {
        Path target = Files.createDirectories(dir.resolve("launcher"));
        file = Files.write(target.resolve("first.dll"), "old".getBytes());
        Path next = Files.createDirectories(target.resolve(PrepareUpdate.FOLDER).resolve("files"));
        Files.write(next.resolve("first.dll"), "new".getBytes());
        swap = new SwapUpdate(dir.resolve("components"), new PrepareUpdate.Update(List.of(target.toString(),
            dir.resolve("download").toString(), "0".repeat(64), dir.resolve("metafile.json").toString(), "start.exe")));
        swap.moveAway(file);
        swap.move(next.resolve("first.dll"), file);
        assertEquals("new", Files.readString(file));
    }

    @AfterEach
    void normalTime() {
        SwapUpdate.backSeconds = 30;
    }

    private FileChannel hold() throws Exception {
        return FileChannel.open(file, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE);
    }

    @Test
    void waitsForAProgramThatHoldsAFile() throws Exception {
        FileChannel held = hold();
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(700);
                held.close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        release.start();
        assertTrue(swap.goBack());
        release.join();
        assertEquals("old", Files.readString(file));
    }

    @Test
    void keepsTheOldFileWhenItCannotBePutBack() throws Exception {
        SwapUpdate.backSeconds = 0;
        try (FileChannel held = hold()) {
            assertFalse(swap.goBack());
        }
        assertEquals("old", Files.readString(file.resolveSibling(PrepareUpdate.FOLDER).resolve("old").resolve("0")));
    }
}
