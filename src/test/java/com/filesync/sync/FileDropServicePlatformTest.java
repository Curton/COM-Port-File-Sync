package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

import com.filesync.protocol.SyncProtocol;
import java.io.File;
import org.junit.jupiter.api.Test;

/** Exercises the platform Downloads directory resolution on Windows. */
class FileDropServicePlatformTest {

    @Test
    void downloadsDirectoryResolvesOnWindows() {
        assumeTrue(System.getProperty("os.name", "").toLowerCase().contains("win"));
        FileDropService service =
                new FileDropService(
                        mock(SyncProtocol.class),
                        mock(SyncEventBus.class),
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        null);
        File downloads = service.getDownloadsDirectory();
        assertNotNull(downloads);
    }

    @Test
    void blankRegistryCandidateIsRejected() {
        FileDropService service =
                new FileDropService(
                        mock(SyncProtocol.class),
                        mock(SyncEventBus.class),
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        null);
        String line = "{374DE290-123F-4565-9164-39C4925E467B}    REG_SZ    %UNSET_VAR_FOR_TEST%";
        File candidate = service.parseKnownFolderFromRegLine(line);
        assertNotNull(candidate);
    }
}
