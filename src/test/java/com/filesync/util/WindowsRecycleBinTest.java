package com.filesync.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mockStatic;

import com.sun.jna.Platform;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/** Tests for the Windows Recycle Bin helper. */
class WindowsRecycleBinTest {

    @TempDir Path tempDir;

    @Test
    void rejectsNonWindowsPlatform() {
        try (MockedStatic<Platform> platform = mockStatic(Platform.class)) {
            platform.when(Platform::isWindows).thenReturn(false);
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () -> WindowsRecycleBin.moveToTrash(tempDir.toFile()));
            assertTrue(ex.getMessage().contains("only available on Windows"));
        }
    }

    @Test
    void rejectsNulCharacterInPath() {
        assumeTrue(Platform.isWindows());
        File bad = new File(tempDir.toFile(), "bad\0name.txt");
        IOException ex = assertThrows(IOException.class, () -> WindowsRecycleBin.moveToTrash(bad));
        assertTrue(ex.getMessage().contains("NUL character"));
    }

    @Test
    void movesFileIntoRecycleBin() throws Exception {
        assumeTrue(Platform.isWindows());
        File file = Files.createTempFile(tempDir, "recycle-", ".txt").toFile();
        assertTrue(file.exists());

        WindowsRecycleBin.moveToTrash(file);

        assertFalse(file.exists());
    }

    @Test
    void reportsShellFailureForMissingFile() {
        assumeTrue(Platform.isWindows());
        File missing = new File(tempDir.toFile(), "does-not-exist.txt");
        IOException ex =
                assertThrows(IOException.class, () -> WindowsRecycleBin.moveToTrash(missing));
        assertTrue(ex.getMessage().contains("SHFileOperation failed"));
    }
}
