package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.filesync.protocol.SyncProtocol;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for strict-mode empty directory deletion when a directory holds only hidden,
 * ignored, or staging entries.
 */
class StrictModeNonEmptyDirRmdirTest {

    @TempDir Path tempDir;

    @Test
    void manifestDoesNotTreatDirWithOnlyFilesyncIgnoredEntriesAsEmpty() throws IOException {
        Path root = tempDir.resolve("receiver");
        Files.createDirectories(root);
        writeFile(
                root.resolve(".filesyncignore"),
                "only-ignored-file/local.db",
                "only-ignored-dir/cache/");
        writeFile(root.resolve("only-ignored-file/local.db"), "secret-db");
        writeFile(root.resolve("only-ignored-dir/cache/item.bin"), "cached");
        Files.createDirectories(root.resolve("truly-empty"));

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(root.toFile(), false, false);

        assertTrue(
                manifest.getEmptyDirectories().contains("truly-empty"),
                "A genuinely empty directory must still be reported as empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-ignored-file"),
                "A directory containing a .filesyncignore-ignored file is not empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-ignored-dir"),
                "A directory containing a .filesyncignore-ignored subdirectory is not empty");
    }

    @Test
    void manifestDoesNotTreatDirWithOnlyGitignoreOrStagingEntriesAsEmpty() throws IOException {
        Path root = tempDir.resolve("receiver-git");
        Files.createDirectories(root);
        writeFile(root.resolve(".gitignore"), "*.log\nignored-sub/\n");
        writeFile(root.resolve("only-gitignored-file/app.log"), "log");
        writeFile(root.resolve("only-gitignored-dir/ignored-sub/x.txt"), "x");
        writeFile(root.resolve("only-gitignore-itself/.gitignore"), "*.tmp\n");
        writeFile(root.resolve("only-staging/big.bin.filesync-part"), "partial");

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(root.toFile(), true, false);

        assertFalse(
                manifest.getEmptyDirectories().contains("only-gitignored-file"),
                "A directory containing a .gitignore-ignored file is not empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-gitignored-dir"),
                "A directory containing a .gitignore-ignored subdirectory is not empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-gitignore-itself"),
                "A directory containing a .gitignore file is not empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-staging"),
                "A directory containing a staging file is not empty");
    }

    @Test
    void manifestDoesNotTreatDirWithOnlyHiddenEntriesAsEmpty() throws IOException {
        Path root = tempDir.resolve("receiver-hidden");
        Files.createDirectories(root);

        Path hiddenFile = root.resolve("only-hidden-file/secret.txt");
        writeFile(hiddenFile, "hidden-content");
        Path hiddenSubDir = root.resolve("only-hidden-dir/sub");
        Files.createDirectories(hiddenSubDir);
        writeFile(hiddenSubDir.resolve("inside.txt"), "inside");

        try {
            Files.setAttribute(hiddenFile, "dos:hidden", true);
            Files.setAttribute(hiddenSubDir, "dos:hidden", true);
        } catch (UnsupportedOperationException e) {
            // Non-DOS filesystem: skip DOS hidden attribute check
            return;
        }

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(root.toFile(), false, false);

        assertFalse(
                manifest.getEmptyDirectories().contains("only-hidden-file"),
                "A directory containing a hidden file is not empty");
        assertFalse(
                manifest.getEmptyDirectories().contains("only-hidden-dir"),
                "A directory containing a hidden subdirectory is not empty");
    }

    @Test
    void strictModeDoesNotDeleteReceiverIgnoredOrHiddenFilesViaRmdir() throws IOException {
        Path senderRoot = tempDir.resolve("sender");
        Path receiverRoot = tempDir.resolve("receiver-e2e");
        Files.createDirectories(senderRoot);
        Files.createDirectories(receiverRoot);

        // Receiver has local .filesyncignore protecting work/local.db and tree/cache/,
        // plus a hidden file in secret/note.txt, and one genuinely empty dir stale-empty/.
        writeFile(receiverRoot.resolve(".filesyncignore"), "work/local.db", "tree/cache/");
        Path ignoredFile = receiverRoot.resolve("work/local.db");
        writeFile(ignoredFile, "receiver-only-db");
        Path ignoredSubFile = receiverRoot.resolve("tree/cache/data.bin");
        writeFile(ignoredSubFile, "receiver-only-cache");
        Path hiddenFile = receiverRoot.resolve("secret/note.txt");
        writeFile(hiddenFile, "receiver-only-hidden");
        boolean dosHiddenSupported = true;
        try {
            Files.setAttribute(hiddenFile, "dos:hidden", true);
        } catch (UnsupportedOperationException e) {
            dosHiddenSupported = false;
        }
        Path staleEmpty = receiverRoot.resolve("stale-empty");
        Files.createDirectories(staleEmpty);

        FileChangeDetector.FileManifest senderManifest =
                FileChangeDetector.generateManifest(senderRoot.toFile(), false, false);
        FileChangeDetector.FileManifest receiverManifest =
                FileChangeDetector.generateManifest(receiverRoot.toFile(), false, false);

        List<String> dirsToDelete =
                FileChangeDetector.getEmptyDirectoriesToDelete(
                        senderManifest, receiverManifest, dir -> false);

        SyncCoordinator receiverCoordinator =
                new SyncCoordinator(
                        mock(SyncProtocol.class),
                        mock(SyncEventBus.class),
                        receiverRoot::toFile,
                        () -> false,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        () -> true,
                        mock(PendingFileWriteService.class),
                        new AtomicBoolean(false),
                        () -> {},
                        () -> {},
                        () -> {});

        for (String dir : dirsToDelete) {
            receiverCoordinator.handleRmdir(dir);
        }

        assertFalse(Files.exists(staleEmpty), "Genuinely empty directory should be deleted");
        assertTrue(
                Files.exists(ignoredFile),
                "Receiver .filesyncignore-protected file must survive strict-mode RMDIR");
        assertTrue(
                Files.exists(ignoredSubFile),
                "Receiver .filesyncignore-protected subdirectory must survive strict-mode RMDIR");
        if (dosHiddenSupported) {
            assertTrue(
                    Files.exists(hiddenFile),
                    "Receiver hidden file must survive strict-mode RMDIR");
        }
    }

    @Test
    void getEmptyDirectoriesToDeleteProtectsReceiverIgnoredChildrenEvenIfDirListedEmpty() {
        FileChangeDetector.FileManifest sender =
                new FileChangeDetector.FileManifest(
                        new java.util.HashMap<>(), new java.util.HashSet<>(), true);
        FileChangeDetector.FileManifest receiver =
                new FileChangeDetector.FileManifest(
                        new java.util.HashMap<>(),
                        new java.util.HashSet<>(List.of("work", "tree", "stale")),
                        true,
                        new java.util.HashSet<>(List.of("work/local.db")),
                        new java.util.HashSet<>(List.of("tree/cache")));

        List<String> dirsToDelete =
                FileChangeDetector.getEmptyDirectoriesToDelete(sender, receiver, dir -> false);

        assertTrue(dirsToDelete.contains("stale"), "Genuinely empty dir should still be deleted");
        assertFalse(
                dirsToDelete.contains("work"),
                "Dir containing a receiver-ignored file must not be scheduled for RMDIR");
        assertFalse(
                dirsToDelete.contains("tree"),
                "Dir containing a receiver-ignored subdirectory must not be scheduled for RMDIR");
    }

    @Test
    void handleRmdirRefusesToDeleteNonEmptyDirectory() throws IOException {
        Path receiverRoot = tempDir.resolve("receiver-rmdir");
        Path dir = receiverRoot.resolve("nonempty");
        Path file = dir.resolve("keep.txt");
        writeFile(file, "important");

        SyncCoordinator coordinator =
                new SyncCoordinator(
                        mock(SyncProtocol.class),
                        mock(SyncEventBus.class),
                        receiverRoot::toFile,
                        () -> false,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        () -> true,
                        mock(PendingFileWriteService.class),
                        new AtomicBoolean(false),
                        () -> {},
                        () -> {},
                        () -> {});

        coordinator.handleRmdir("nonempty");

        assertTrue(Files.exists(dir), "Non-empty directory must not be deleted by RMDIR");
        assertTrue(Files.exists(file), "Files inside non-empty directory must be preserved");
    }

    private static void writeFile(Path path, String... lines) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }
}
