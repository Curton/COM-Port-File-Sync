package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.protocol.SyncProtocol;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Additional coverage for the manifest overloads, helpers and value types. */
class FileChangeDetectorExtraTest {

    @TempDir Path tempDir;

    @Test
    void twoArgGenerateManifestOverloadWorks() throws IOException {
        Files.writeString(tempDir.resolve("a.txt"), "hello");

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(tempDir.toFile(), false);

        assertTrue(manifest.getFiles().containsKey("a.txt"));
    }

    @Test
    void optionsOverloadValidatesDirectoryAndAcceptsNullOptions(@TempDir Path emptyDir)
            throws IOException {
        File missing = tempDir.resolve("missing").toFile();
        IOException missingError =
                assertThrows(
                        IOException.class,
                        () ->
                                FileChangeDetector.generateManifest(
                                        missing,
                                        (FileChangeDetector.ManifestGenerationOptions) null));
        assertTrue(missingError.getMessage().contains("Invalid directory"));
        File plain = Files.createFile(tempDir.resolve("plain.txt")).toFile();
        assertThrows(
                IOException.class,
                () ->
                        FileChangeDetector.generateManifest(
                                plain, (FileChangeDetector.ManifestGenerationOptions) null));

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(
                        emptyDir.toFile(), (FileChangeDetector.ManifestGenerationOptions) null);
        assertNotNull(manifest);
        assertTrue(manifest.getFiles().isEmpty());
    }

    @Test
    void threeArgGenerateManifestWithCacheOverloadUsesPersistedManifestFile() throws IOException {
        Files.writeString(tempDir.resolve("b.txt"), "content");
        File cacheDir = tempDir.resolve("cache-override").toFile();
        CacheLocations.setOverrideForTest(cacheDir);
        try {
            FileChangeDetector.FileManifest manifest =
                    FileChangeDetector.generateManifestWithCache(tempDir.toFile(), false, false);

            assertTrue(manifest.getFiles().containsKey("b.txt"));
            assertEquals(1, cacheDir.listFiles().length, "the persisted manifest is written");
        } finally {
            CacheLocations.clearOverrideForTest();
        }
    }

    @Test
    void findRenamesHandlesNullManifests() {
        FileChangeDetector.FileManifest empty = new FileChangeDetector.FileManifest();

        assertTrue(FileChangeDetector.findRenames(null, null).isEmpty());
        assertTrue(FileChangeDetector.findRenames(null, empty).isEmpty());
        assertTrue(FileChangeDetector.findRenames(empty, null).isEmpty());
        assertTrue(FileChangeDetector.findRenames(empty, empty).isEmpty());
    }

    @Test
    void hashFilePrefixRejectsNegativeLength() throws IOException {
        File file = Files.writeString(tempDir.resolve("small.txt"), "data").toFile();

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> FileChangeDetector.hashFilePrefix(file, -1));
        assertTrue(error.getMessage().contains("must not be negative"));
    }

    @Test
    void caseSensitivityHelpersFallBackToOsDefaultOnUnprobeableFolders() {
        String osName = System.getProperty("os.name", "").toLowerCase();
        boolean expected = !(osName.contains("win") || osName.contains("mac"));

        assertEquals(expected, FileChangeDetector.isCaseSensitiveFileSystem(null));
        assertEquals(
                expected,
                FileChangeDetector.isCaseSensitiveFileSystem(
                        new File(tempDir.toFile(), "does-not-exist/nested")));
    }

    @Test
    void manifestMd5NormalizesRepeatedCarriageReturnsToNewlines() throws IOException {
        byte[] lf = "line1\nline2".getBytes(StandardCharsets.UTF_8);
        byte[] crlf = "line1\r\nline2".getBytes(StandardCharsets.UTF_8);
        assertEquals(
                FileChangeDetector.manifestMd5(lf),
                FileChangeDetector.manifestMd5(crlf),
                "CRLF collapses to LF");

        byte[] loneCrRun = "line1\r\rline2".getBytes(StandardCharsets.UTF_8);
        byte[] normalized = "line1\n\nline2".getBytes(StandardCharsets.UTF_8);
        assertEquals(
                FileChangeDetector.manifestMd5(normalized),
                FileChangeDetector.manifestMd5(loneCrRun),
                "a consecutive CR flushes the pending CR before starting a new pending one");
    }

    @Test
    void progressCountingWalkSkipsStagedProbeHiddenAndIgnoredFiles() throws IOException {
        Path dir = tempDir.resolve("counted");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("keep.txt"), "keep");
        Files.writeString(dir.resolve("ignored.log"), "ignored");
        Files.writeString(dir.resolve(".gitignore"), "*.log\n");
        Files.writeString(dir.resolve(".filesyncignore"), "secret.txt\n");
        Files.writeString(dir.resolve("secret.txt"), "local ignore");
        Files.writeString(dir.resolve(".part" + SyncProtocol.PARTIAL_SUFFIX), "stage");
        Files.writeString(dir.resolve(".delta" + SyncProtocol.DELTA_STAGE_SUFFIX), "stage");
        Files.writeString(dir.resolve(FileChangeDetector.CASE_PROBE_PREFIX + "abcAb"), "probe");
        Path hidden = dir.resolve("hidden.txt");
        Files.writeString(hidden, "hidden");
        // Setting the DOS attribute can succeed on Linux too (the dos view is backed by a user
        // xattr there), but the manifest walk reads BasicFileAttributes, which on Unix is
        // UnixFileAttributes and never exposes DOS hidden state. Only treat the attribute as
        // applied when the walk's own attribute type sees it (Windows).
        boolean hiddenApplied = false;
        try {
            Files.setAttribute(hidden, "dos:hidden", true);
            BasicFileAttributes attrs = Files.readAttributes(hidden, BasicFileAttributes.class);
            hiddenApplied = attrs instanceof DosFileAttributes dos && dos.isHidden();
        } catch (UnsupportedOperationException | IOException e) {
            hiddenApplied = false;
        }

        List<Integer> totals = new ArrayList<>();
        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(
                        dir.toFile(),
                        FileChangeDetector.ManifestGenerationOptions.builder()
                                .withRespectGitignore(true)
                                .withProgressCallback(
                                        new FileChangeDetector.ManifestProgressCallback() {
                                            @Override
                                            public void onProgress(int processed, int total) {
                                                totals.add(total);
                                            }
                                        })
                                .build());

        assertTrue(manifest.getFiles().containsKey("keep.txt"));
        assertFalse(manifest.getFiles().containsKey("ignored.log"));
        assertFalse(manifest.getFiles().containsKey("secret.txt"));
        assertFalse(manifest.getFiles().containsKey(".part" + SyncProtocol.PARTIAL_SUFFIX));
        assertFalse(manifest.getFiles().containsKey(".delta" + SyncProtocol.DELTA_STAGE_SUFFIX));
        assertFalse(
                manifest.getFiles().containsKey(FileChangeDetector.CASE_PROBE_PREFIX + "abcAb"));
        if (hiddenApplied) {
            assertFalse(manifest.getFiles().containsKey("hidden.txt"));
        }
        int expectedCounted =
                hiddenApplied ? 1 : 2; // keep.txt (+ hidden.txt where DOS attributes are missing)
        assertTrue(
                totals.stream().anyMatch(t -> t == expectedCounted),
                "pre-count walk should count only the kept files, got: " + totals);
    }

    @Test
    void corruptPersistedManifestFallsBackToFullScan() throws IOException {
        Path dir = tempDir.resolve("cached");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("a.txt"), "hello");
        File corrupt = tempDir.resolve("manifest-corrupt.json").toFile();
        Files.writeString(corrupt.toPath(), "not json {{{");

        FileChangeDetector.FileManifest manifest =
                FileChangeDetector.generateManifest(
                        dir.toFile(),
                        FileChangeDetector.ManifestGenerationOptions.builder()
                                .withPersistedManifestFile(corrupt)
                                .withPersistResult(false)
                                .build());

        assertTrue(manifest.getFiles().containsKey("a.txt"));
    }

    @Test
    void emptyDirectoryAlreadyPresentInTargetIsNotRecreated() {
        FileChangeDetector.FileManifest source =
                new FileChangeDetector.FileManifest(
                        new HashMap<>(), new HashSet<>(Set.of("emptydir")), true);
        FileChangeDetector.FileManifest target =
                new FileChangeDetector.FileManifest(
                        new HashMap<>(), new HashSet<>(Set.of("emptydir")), true);

        assertTrue(FileChangeDetector.getEmptyDirectoriesToCreate(source, target).isEmpty());
        assertTrue(FileChangeDetector.getEmptyDirectoriesToDelete(source, target).isEmpty());
    }

    @Test
    void manifestIgnoredCollectionsAreNullSafe() {
        FileChangeDetector.FileManifest manifest =
                new FileChangeDetector.FileManifest(new HashMap<>(), new HashSet<>(), true);

        assertTrue(manifest.getIgnoredFiles().isEmpty());
        assertTrue(manifest.getIgnoredDirectories().isEmpty());
    }

    @Test
    void fileRenameEqualityHashCodeAndToString() {
        FileChangeDetector.FileRename rename =
                new FileChangeDetector.FileRename("from.txt", "to.txt", 12L, 99L, "md5");
        FileChangeDetector.FileRename same =
                new FileChangeDetector.FileRename("from.txt", "to.txt", 12L, 99L, "md5");
        FileChangeDetector.FileRename otherTo =
                new FileChangeDetector.FileRename("from.txt", "other.txt", 12L, 99L, "md5");
        FileChangeDetector.FileRename otherMd5 =
                new FileChangeDetector.FileRename("from.txt", "to.txt", 12L, 99L, "other");

        assertEquals(rename, rename);
        assertEquals(rename, same);
        assertEquals(rename.hashCode(), same.hashCode());
        assertNotEquals(rename, otherTo);
        assertNotEquals(rename, otherMd5);
        assertNotEquals(rename, null);
        assertNotEquals(rename, "not a rename");
        String text = rename.toString();
        assertTrue(text.contains("from.txt"), text);
        assertTrue(text.contains("to.txt"), text);
        assertTrue(text.contains("size=12"), text);
        assertTrue(text.contains("md5='md5'"), text);
    }
}
