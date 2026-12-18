package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests for {@link ConflictAnalyzer}: the base-state arbitration matrix (R == B is the only
 * non-conflict divergence), the delivered-state fallback that keeps a receiver holding this side's
 * last push out of the conflict path, the conservative first-sync default without a base, the
 * fast-mode timestamp fallback, and the prefix-shape exemptions.
 */
class ConflictAnalyzerTest {

    @TempDir Path tempDir;

    // ========== arbitration matrix (base + content hashes) ==========

    /**
     * Write {@code localContent} and {@code remoteContent} for the same path and generate both
     * manifests. Timestamps are irrelevant to the outcome — the arbitration is hash-based unless
     * fast mode is on.
     */
    private ConflictSetup setup(String localContent, String remoteContent) throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.writeString(localDir.resolve("file.txt"), localContent);
        Files.writeString(remoteDir.resolve("file.txt"), remoteContent);
        ConflictSetup setup = new ConflictSetup();
        setup.localManifest = FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        setup.remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);
        setup.localDir = localDir;
        return setup;
    }

    /** Fluent helper: find conflicts with a store pre-seeded with the given base md5. */
    private List<ConflictInfo> findConflicts(ConflictSetup setup, String baseMd5)
            throws IOException {
        return findConflicts(setup, baseMd5, null);
    }

    /**
     * Same, with an optional <em>delivered</em> md5: the content this side last pushed to the peer,
     * as recorded when that transfer reported success.
     */
    private List<ConflictInfo> findConflicts(
            ConflictSetup setup, String baseMd5, String deliveredMd5) throws IOException {
        SyncStateStore store = new SyncStateStore(setup.localDir.resolve("state.json").toFile());
        if (baseMd5 != null) {
            store.confirm(
                    "file.txt", baseMd5, setup.remoteManifest.getFiles().get("file.txt").getSize());
        }
        if (deliveredMd5 != null) {
            store.recordDelivered(
                    "file.txt",
                    deliveredMd5,
                    setup.remoteManifest.getFiles().get("file.txt").getSize());
        }
        return ConflictAnalyzer.findConflicts(
                setup.localManifest, setup.remoteManifest, setup.localDir.toFile(), store);
    }

    private static final class ConflictSetup {
        FileChangeDetector.FileManifest localManifest;
        FileChangeDetector.FileManifest remoteManifest;
        Path localDir;

        String localMd5() {
            return localManifest.getFiles().get("file.txt").getMd5();
        }

        String remoteMd5() {
            return remoteManifest.getFiles().get("file.txt").getMd5();
        }
    }

    /**
     * The base-state arbitration matrix: R == B is the only non-conflict divergence, a receiver
     * that moved away from the base conflicts, an unknown base (first sync) is conservatively a
     * conflict, and identical content never conflicts even without a base.
     */
    @ParameterizedTest
    @MethodSource("baseArbitrationMatrix")
    void findConflicts_baseArbitrationMatrix(
            String localContent, String remoteContent, BaseMode baseMode, int expectedCount)
            throws IOException {
        ConflictSetup setup = setup(localContent, remoteContent);
        String baseMd5 =
                switch (baseMode) {
                    case OTHER ->
                            FileChangeDetector.manifestMd5(
                                    "agreed version".getBytes(StandardCharsets.UTF_8));
                    case REMOTE -> setup.remoteMd5();
                    case LOCAL -> setup.localMd5();
                    case NONE -> null;
                };

        List<ConflictInfo> conflicts = findConflicts(setup, baseMd5);

        assertEquals(
                expectedCount,
                conflicts.size(),
                "arbitration verdict for base mode "
                        + baseMode
                        + ": "
                        + localContent
                        + " vs "
                        + remoteContent);
        if (expectedCount == 1) {
            ConflictInfo conflict = conflicts.get(0);
            assertEquals("file.txt", conflict.getPath());
            assertFalse(conflict.isBinary(), "Text file should not be marked as binary");
            assertNotNull(conflict.getLocalContent());
        }
    }

    private enum BaseMode {
        /** A third version neither side holds. */
        OTHER,
        /** The manifest base is the remote (receiver) content. */
        REMOTE,
        /** The manifest base is the local (sender) content. */
        LOCAL,
        /** No base recorded yet (first sync). */
        NONE
    }

    private static Stream<Arguments> baseArbitrationMatrix() {
        return Stream.of(
                // L != B, R != B, L != R: both sides moved away from the agreement.
                arguments("local version", "remote version", BaseMode.OTHER, 1),
                // The receiver still holds the agreed-on version: only the sender modified the
                // file (R == B), so a normal transfer must not raise a conflict.
                arguments("sender modified content", "old content", BaseMode.REMOTE, 0),
                // The sender still holds the agreed-on version; pushing it would lose receiver
                // changes (R != B).
                arguments("old content", "receiver modified content", BaseMode.LOCAL, 1),
                // Without a recorded base the history is unknown: conservatively a conflict.
                arguments("local version", "remote version", BaseMode.NONE, 1),
                // Even a missing base cannot manufacture a conflict: content must differ first.
                arguments("same content", "same content", BaseMode.NONE, 0));
    }

    /**
     * The delivered-state fallback for a stale base: the base is behind what this side pushed (a
     * session that died before its end-of-session bookkeeping), the receiver holds that pushed
     * version, and only the sender modified the file since — a normal transfer, not a conflict. A
     * receiver that moved on from the delivery still conflicts.
     */
    @ParameterizedTest
    @MethodSource("deliveredArbitrationMatrix")
    void findConflicts_deliveredArbitrationMatrix(
            String localContent, String remoteContent, String deliveredContent, int expectedCount)
            throws IOException {
        ConflictSetup setup = setup(localContent, remoteContent);
        // A base neither side holds: the delivery is the only reference for what the peer keeps.
        String baseMd5 =
                FileChangeDetector.manifestMd5("agreed version".getBytes(StandardCharsets.UTF_8));
        String deliveredMd5 =
                deliveredContent != null
                        ? FileChangeDetector.manifestMd5(
                                deliveredContent.getBytes(StandardCharsets.UTF_8))
                        : null;

        List<ConflictInfo> conflicts = findConflicts(setup, baseMd5, deliveredMd5);

        assertEquals(
                expectedCount,
                conflicts.size(),
                "delivered arbitration for local="
                        + localContent
                        + " remote="
                        + remoteContent
                        + " delivered="
                        + deliveredContent);
    }

    private static Stream<Arguments> deliveredArbitrationMatrix() {
        return Stream.of(
                // The receiver holds exactly what this side pushed while the sender moved on:
                // a one-sided modification, not a conflict.
                arguments("newer version", "pushed version", "pushed version", 0),
                // The receiver still holds the base: the pre-existing R == B rule already applies.
                arguments("newer version", "agreed version", "pushed version", 0),
                // The receiver moved on from the delivery: its own change would be overwritten.
                arguments("newer version", "receiver edited", "pushed version", 1),
                // Nothing was ever delivered: unknown history, conservatively a conflict.
                arguments("newer version", "pushed version", null, 1));
    }

    /**
     * The reported shape, end to end: the peer still holds the version this side pushed (the base
     * was never advanced because that session died before its bookkeeping) while the sender has
     * moved on. The plan must call this a one-sided modification, not a conflict.
     */
    @Test
    void receiverHoldsPushedVersionAfterAbortedSession_isNotAConflict() throws IOException {
        ConflictSetup setup = setup("sender's newer version", "previously pushed version");
        String baseMd5 =
                FileChangeDetector.manifestMd5(
                        "older agreed version".getBytes(StandardCharsets.UTF_8));

        List<ConflictInfo> withoutDelivery = findConflicts(setup, baseMd5, null);
        List<ConflictInfo> withDelivery = findConflicts(setup, baseMd5, setup.remoteMd5());

        assertEquals(1, withoutDelivery.size(), "stale base with no delivery record: conflict");
        assertTrue(
                withDelivery.isEmpty(),
                "the receiver holding this side's last delivery is a one-sided modification");
    }

    @Test
    void onlySenderHasFile_notAConflict() throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.writeString(localDir.resolve("senderOnly.txt"), "content");

        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));

        assertTrue(conflicts.isEmpty(), "No conflict when file exists on only sender");
    }

    @Test
    void binaryFile_bothSidesModified_conflicts() throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        byte[] localBinary = new byte[] {0x00, 0x01, 0x02};
        byte[] remoteBinary = new byte[] {0x00, 0x03, 0x04};
        Files.write(localDir.resolve("image.bin"), localBinary);
        Files.write(remoteDir.resolve("image.bin"), remoteBinary);
        Files.setLastModifiedTime(localDir.resolve("image.bin"), FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteDir.resolve("image.bin"), FileTime.fromMillis(5000L));

        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));

        assertEquals(1, conflicts.size(), "both sides modified without a base: conflict");
        assertTrue(conflicts.get(0).isBinary(), "File should be marked as binary");
    }

    // ========== fast-mode timestamp fallback ==========

    @Test
    void fastMode_noHashes_fallsBackToTimestampArbitration() throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        // A binary path: quick mode hashes only text files, so both sides lack an md5 and the
        // arbitration has to fall back to the timestamp rule it always had.
        Path localFile = localDir.resolve("image.bin");
        Path remoteFile = remoteDir.resolve("image.bin");
        Files.write(localFile, new byte[] {0x00, 0x01, 0x02});
        Files.write(remoteFile, new byte[] {0x00, 0x03, 0x04});
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(5000L));

        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, true);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, true);
        assertNull(localManifest.getFiles().get("image.bin").getMd5(), "fast mode: no hash");

        // Receiver newer than the window: conflict, exactly as before the base arbitration.
        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));
        assertEquals(
                1,
                conflicts.size(),
                "fast mode with a newer receiver must keep reporting the conflict");

        // Receiver older than the window: no conflict, exactly as before.
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(5000L));
        FileChangeDetector.FileManifest localManifest2 =
                FileChangeDetector.generateManifest(localDir.toFile(), false, true);
        FileChangeDetector.FileManifest remoteManifest2 =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, true);
        List<ConflictInfo> conflicts2 =
                ConflictAnalyzer.findConflicts(
                        localManifest2,
                        remoteManifest2,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state2.json").toFile()));
        assertTrue(
                conflicts2.isEmpty(),
                "fast mode with an older receiver must keep transferring without a dialog");
    }

    @ParameterizedTest
    @MethodSource("binaryExtensionCases")
    void isBinaryExtension_classifiesByName(String fileName, boolean expected) {
        assertEquals(expected, ConflictAnalyzer.isBinaryExtension(fileName), "for " + fileName);
    }

    private static Stream<Arguments> binaryExtensionCases() {
        return Stream.of(
                // Binary extensions.
                arguments("image.jpg", true),
                arguments("document.pdf", true),
                arguments("archive.zip", true),
                arguments("video.mp4", true),
                arguments("audio.mp3", true),
                // Text extensions.
                arguments("file.txt", false),
                arguments("source.java", false),
                arguments("document.json", false),
                arguments("config.xml", false),
                arguments("script.py", false),
                // Edge cases: no extension, a trailing dot, an empty name and null.
                arguments("noextension", false),
                arguments("file.", false),
                arguments("", false),
                arguments(null, false));
    }

    @ParameterizedTest
    @MethodSource("md5ContentDifferenceCases")
    void contentDiffers_comparesMd5(String localMd5, String remoteMd5, boolean expected) {
        FileChangeDetector.FileInfo local =
                new FileChangeDetector.FileInfo("path", 100, System.currentTimeMillis(), localMd5);
        FileChangeDetector.FileInfo remote =
                new FileChangeDetector.FileInfo("path", 100, System.currentTimeMillis(), remoteMd5);

        assertEquals(expected, ConflictAnalyzer.contentDiffers(local, remote));
    }

    private static Stream<Arguments> md5ContentDifferenceCases() {
        return Stream.of(arguments("abc123", "def456", true), arguments("abc123", "abc123", false));
    }

    @Test
    void contentDiffers_fallsBackToSizeAndTime() {
        // When MD5 is null (fast mode)
        FileChangeDetector.FileInfo local =
                new FileChangeDetector.FileInfo("path", 100, 1000L, null);
        FileChangeDetector.FileInfo remoteSame =
                new FileChangeDetector.FileInfo("path", 100, 1000L, null);
        FileChangeDetector.FileInfo remoteDiffSize =
                new FileChangeDetector.FileInfo("path", 200, 1000L, null);
        // MODIFY_WINDOW_MS is 3000ms, so need > 3000ms difference
        FileChangeDetector.FileInfo remoteDiffTime =
                new FileChangeDetector.FileInfo("path", 100, 5000L, null);

        assertFalse(
                ConflictAnalyzer.contentDiffers(local, remoteSame),
                "Same size and time should be equal");
        assertTrue(
                ConflictAnalyzer.contentDiffers(local, remoteDiffSize),
                "Different size should differ");
        assertTrue(
                ConflictAnalyzer.contentDiffers(local, remoteDiffTime),
                "Different time beyond window should differ");
    }

    // ========== exemptPrefixShapedConflicts tests ==========

    /**
     * Receiver holds the first {@code prefixLength} bytes of the sender's binary file; with no base
     * recorded this classifies as a conflict (first-sync semantics) before the exemption runs.
     */
    private List<ConflictInfo> createBinaryPrefixConflict(
            Path localDir, Path remoteDir, byte[] fullContent, int prefixLength)
            throws IOException {
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);

        byte[] prefix = Arrays.copyOf(fullContent, prefixLength);
        Path localFile = localDir.resolve("archive.gz");
        Path remoteFile = remoteDir.resolve("archive.gz");
        Files.write(localFile, fullContent);
        Files.write(remoteFile, prefix);
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(6000L));

        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        return ConflictAnalyzer.findConflicts(
                localManifest,
                remoteManifest,
                localDir.toFile(),
                new SyncStateStore(localDir.resolve("state.json").toFile()));
    }

    @Test
    void exemptPrefixShapedConflicts_exemptsVerifiedPrefix(@TempDir Path tempDir)
            throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        // Binary-looking content so md5 is raw bytes on both sides
        byte[] fullContent = new byte[96];
        for (int i = 0; i < fullContent.length; i++) {
            fullContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
        }
        List<ConflictInfo> conflicts =
                createBinaryPrefixConflict(localDir, remoteDir, fullContent, 64);
        assertEquals(1, conflicts.size(), "prefix copy must be classified as a conflict first");
        assertTrue(conflicts.get(0).isBinary());

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, localDir.toFile());

        assertTrue(conflicts.isEmpty(), "verified prefix must be exempted from the conflict path");
        assertEquals(1, exempted.size());
        assertTrue(exempted.contains("archive.gz"));
    }

    @Test
    void exemptPrefixShapedConflicts_keepsNonPrefixConflict(@TempDir Path tempDir)
            throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        // Same sizes, but the receiver's bytes differ inside the prefix: a genuine modification.
        // An equal-size receiver file is not an append shape either, so the conflict must stay.
        byte[] localContent = new byte[96];
        byte[] remoteContent = new byte[96];
        for (int i = 0; i < localContent.length; i++) {
            localContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
            remoteContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x61 + (i % 26));
        }
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Path localFile = localDir.resolve("archive.gz");
        Path remoteFile = remoteDir.resolve("archive.gz");
        Files.write(localFile, localContent);
        Files.write(remoteFile, remoteContent);
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(6000L));
        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);
        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));
        assertEquals(1, conflicts.size());

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, localDir.toFile());

        assertEquals(
                1,
                conflicts.size(),
                "non-prefix conflict must be kept (an equal-size receiver file is not a prefix"
                        + " shape)");
        assertTrue(exempted.isEmpty());
    }

    @Test
    void exemptPrefixShapedConflicts_keepsConflictWithoutReceiverMd5(@TempDir Path tempDir)
            throws IOException {
        // Fast mode leaves binary files unhashed: without a receiver md5 the prefix cannot be
        // verified, so the conflict must stay.
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        byte[] fullContent = new byte[96];
        byte[] prefix = new byte[64];
        for (int i = 0; i < fullContent.length; i++) {
            fullContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
        }
        System.arraycopy(fullContent, 0, prefix, 0, prefix.length);
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Path localFile = localDir.resolve("archive.gz");
        Path remoteFile = remoteDir.resolve("archive.gz");
        Files.write(localFile, fullContent);
        Files.write(remoteFile, prefix);
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(6000L));
        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, true);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, true);
        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));
        assertEquals(1, conflicts.size());
        assertNull(conflicts.get(0).getRemoteInfo().getMd5(), "fast mode: no binary md5");

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, localDir.toFile());

        assertEquals(1, conflicts.size(), "unverifiable conflict must be kept");
        assertTrue(exempted.isEmpty());
    }

    @Test
    void exemptPrefixShapedConflicts_keepsTextConflicts(@TempDir Path tempDir) throws IOException {
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        // Receiver holds a textual prefix, but text conflicts keep the merge flow
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Path localFile = localDir.resolve("notes.txt");
        Path remoteFile = remoteDir.resolve("notes.txt");
        Files.writeString(localFile, "line1\nline2\nline3\n");
        Files.writeString(remoteFile, "line1\nline2\n");
        Files.setLastModifiedTime(localFile, FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(remoteFile, FileTime.fromMillis(6000L));
        FileChangeDetector.FileManifest localManifest =
                FileChangeDetector.generateManifest(localDir.toFile(), false, false);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);
        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        localManifest,
                        remoteManifest,
                        localDir.toFile(),
                        new SyncStateStore(localDir.resolve("state.json").toFile()));
        assertEquals(1, conflicts.size());

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, localDir.toFile());

        assertEquals(1, conflicts.size(), "text conflicts are never exempted");
        assertTrue(exempted.isEmpty());
    }

    // ========== findPrefixShapedDeltaCandidates tests ==========

    @Test
    void findPrefixShapedDeltaCandidates_reportsVerifiedAppend(@TempDir Path tempDir)
            throws IOException {
        // The receiver's copy is the first 64 bytes of the sender's 96-byte file: a pure append
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        byte[] fullContent = new byte[96];
        for (int i = 0; i < fullContent.length; i++) {
            fullContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
        }
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.write(localDir.resolve("archive.gz"), fullContent);
        Files.write(remoteDir.resolve("archive.gz"), Arrays.copyOf(fullContent, 64));
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        Set<String> appendShaped =
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                        Set.of("archive.gz", "absent.bin"), remoteManifest, localDir.toFile());

        assertEquals(Set.of("archive.gz"), appendShaped);
    }

    @Test
    void findPrefixShapedDeltaCandidates_rejectsMidFileEdit(@TempDir Path tempDir)
            throws IOException {
        // The receiver's bytes differ inside the prefix: a genuine modification, not a tail
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        byte[] localContent = new byte[96];
        byte[] remoteContent = new byte[64];
        for (int i = 0; i < localContent.length; i++) {
            localContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
            if (i < remoteContent.length) {
                remoteContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x61 + (i % 26));
            }
        }
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.write(localDir.resolve("archive.gz"), localContent);
        Files.write(remoteDir.resolve("archive.gz"), remoteContent);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        Set<String> appendShaped =
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                        Set.of("archive.gz"), remoteManifest, localDir.toFile());

        assertTrue(appendShaped.isEmpty(), "mid-file difference is not an append shape");
    }

    @Test
    void findPrefixShapedDeltaCandidates_skipsFastModeWithoutReceiverMd5(@TempDir Path tempDir)
            throws IOException {
        // Fast mode leaves binary files unhashed: without a receiver md5 the shape is unverifiable
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        byte[] fullContent = new byte[96];
        for (int i = 0; i < fullContent.length; i++) {
            fullContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
        }
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.write(localDir.resolve("archive.gz"), fullContent);
        Files.write(remoteDir.resolve("archive.gz"), Arrays.copyOf(fullContent, 64));
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, true);

        Set<String> appendShaped =
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                        Set.of("archive.gz"), remoteManifest, localDir.toFile());

        assertTrue(appendShaped.isEmpty());
    }

    @Test
    void findPrefixShapedDeltaCandidates_skipsEqualSizeReceiverFile(@TempDir Path tempDir)
            throws IOException {
        // Same size on both sides: nothing to append
        Path localDir = tempDir.resolve("local");
        Path remoteDir = tempDir.resolve("remote");
        byte[] localContent = new byte[96];
        byte[] remoteContent = new byte[96];
        for (int i = 0; i < localContent.length; i++) {
            localContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
            remoteContent[i] = (byte) (i % 2 == 0 ? 0x00 : 0x61 + (i % 26));
        }
        Files.createDirectories(localDir);
        Files.createDirectories(remoteDir);
        Files.write(localDir.resolve("archive.gz"), localContent);
        Files.write(remoteDir.resolve("archive.gz"), remoteContent);
        FileChangeDetector.FileManifest remoteManifest =
                FileChangeDetector.generateManifest(remoteDir.toFile(), false, false);

        Set<String> appendShaped =
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                        Set.of("archive.gz"), remoteManifest, localDir.toFile());

        assertTrue(appendShaped.isEmpty());
    }

    // ========== remaining edge cases ==========

    @Test
    void filterTrivialConflictsKeepsBinaryAndPreResolvesWhitespaceOnlyText() {
        FileChangeDetector.FileInfo info = new FileChangeDetector.FileInfo("a", 3, 0, "m");
        ConflictInfo binary = new ConflictInfo("a.bin", info, info, true, new byte[] {1, 2, 3});
        ConflictInfo meaningfulText =
                new ConflictInfo(
                        "a.txt", info, info, false, "hello".getBytes(StandardCharsets.UTF_8));
        meaningfulText.setRemoteContent("world".getBytes(StandardCharsets.UTF_8));
        ConflictInfo blankLineOnly =
                new ConflictInfo(
                        "b.txt",
                        info,
                        info,
                        false,
                        "line1\n\nline2".getBytes(StandardCharsets.UTF_8));
        blankLineOnly.setRemoteContent("line1\nline2".getBytes(StandardCharsets.UTF_8));
        List<ConflictInfo> conflicts =
                new java.util.ArrayList<>(List.of(binary, meaningfulText, blankLineOnly));

        List<ConflictInfo> result = ConflictAnalyzer.filterTrivialConflicts(conflicts);

        assertEquals(3, result.size(), "nothing is removed from the list");
        assertNull(binary.getDiffResult(), "binary conflicts are never annotated with a diff");
        assertTrue(meaningfulText.hasMeaningfulDifferences());
        assertNotNull(meaningfulText.getDiffResult());
        assertEquals(ConflictInfo.Resolution.UNRESOLVED, meaningfulText.getResolution());
        assertFalse(blankLineOnly.hasMeaningfulDifferences());
        assertEquals(
                ConflictInfo.Resolution.KEEP_LOCAL,
                blankLineOnly.getResolution(),
                "a whitespace-only text conflict is pre-resolved to keep the local version");
    }

    @Test
    void computeConflictDiffIgnoresBinaryConflicts() {
        FileChangeDetector.FileInfo info = new FileChangeDetector.FileInfo("a.bin", 3, 0, "m");
        ConflictInfo binary = new ConflictInfo("a.bin", info, info, true, null);
        binary.setRemoteContent("remote".getBytes(StandardCharsets.UTF_8));

        ConflictAnalyzer.computeConflictDiff(binary);

        assertNull(binary.getDiffResult(), "no diff is computed for binary conflicts");
    }

    @Test
    void exemptPrefixShapedConflictsHandlesEmptyAndUnverifiableInputs(@TempDir Path tempDir) {
        File localFolder = tempDir.toFile();
        assertTrue(ConflictAnalyzer.exemptPrefixShapedConflicts(null, localFolder).isEmpty());
        assertTrue(
                ConflictAnalyzer.exemptPrefixShapedConflicts(
                                new java.util.ArrayList<>(), localFolder)
                        .isEmpty());

        FileChangeDetector.FileInfo info = new FileChangeDetector.FileInfo("x.bin", 10, 0, "md5");
        // Binary conflict with missing local info is skipped.
        ConflictInfo noLocalInfo = new ConflictInfo("x.bin", null, info, true, null);
        // Remote empty (size 0) is not a prefix candidate.
        ConflictInfo emptyRemote =
                new ConflictInfo(
                        "y.bin",
                        new FileChangeDetector.FileInfo("y.bin", 10, 0, "m"),
                        new FileChangeDetector.FileInfo("y.bin", 0, 0, "m"),
                        true,
                        null);
        // Remote md5 missing is skipped.
        ConflictInfo noRemoteMd5 =
                new ConflictInfo(
                        "z.bin",
                        new FileChangeDetector.FileInfo("z.bin", 10, 0, "m"),
                        new FileChangeDetector.FileInfo("z.bin", 5, 0, null),
                        true,
                        null);
        // Prefix candidate whose local file is absent on disk is skipped.
        ConflictInfo missingFile =
                new ConflictInfo(
                        "missing.bin",
                        new FileChangeDetector.FileInfo("missing.bin", 100, 0, "m"),
                        new FileChangeDetector.FileInfo("missing.bin", 50, 0, "remote-md5"),
                        true,
                        null);
        // Prefix candidate whose on-disk file is shorter than the announced prefix is skipped.
        ConflictInfo shortFile =
                new ConflictInfo(
                        "short.bin",
                        new FileChangeDetector.FileInfo("short.bin", 100, 0, "m"),
                        new FileChangeDetector.FileInfo("short.bin", 50, 0, "remote-md5"),
                        true,
                        null);
        List<ConflictInfo> conflicts =
                new java.util.ArrayList<>(
                        List.of(noLocalInfo, emptyRemote, noRemoteMd5, missingFile, shortFile));
        try {
            Files.writeString(tempDir.resolve("short.bin"), "tiny");
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        Set<String> exempted = ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, localFolder);

        assertTrue(exempted.isEmpty());
        assertEquals(5, conflicts.size(), "none of these conflicts can be verified as a prefix");
    }

    @Test
    void exemptPrefixShapedConflictsKeepsMismatchedPrefixHash(@TempDir Path tempDir)
            throws IOException {
        Path localFile = tempDir.resolve("diff.bin");
        byte[] full = new byte[96];
        byte[] differentPrefix = new byte[64];
        for (int i = 0; i < full.length; i++) {
            full[i] = (byte) (i % 2 == 0 ? 0x00 : 0x41 + (i % 26));
        }
        java.util.Arrays.fill(differentPrefix, (byte) 0x55);
        Files.write(localFile, full);
        String remoteMd5 = FileChangeDetector.manifestMd5(differentPrefix);

        ConflictInfo conflict =
                new ConflictInfo(
                        "diff.bin",
                        new FileChangeDetector.FileInfo("diff.bin", 96, 0, "local"),
                        new FileChangeDetector.FileInfo("diff.bin", 64, 0, remoteMd5),
                        true,
                        null);
        List<ConflictInfo> conflicts = new java.util.ArrayList<>(List.of(conflict));

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, tempDir.toFile());

        assertTrue(exempted.isEmpty());
        assertEquals(1, conflicts.size(), "a prefix hash mismatch is a genuine modification");
    }

    @Test
    void findPrefixShapedDeltaCandidatesHandlesNullAndEmptyInputs() {
        assertTrue(
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(null, null, tempDir.toFile())
                        .isEmpty());
        assertTrue(
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(Set.of(), null, tempDir.toFile())
                        .isEmpty());
        assertTrue(
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                                Set.of("a"), null, tempDir.toFile())
                        .isEmpty());
    }

    @Test
    void findConflictsWithoutStateStoreTreatsDifferenceAsConflict() throws IOException {
        ConflictSetup setup = setup("local version", "remote version");

        List<ConflictInfo> conflicts =
                ConflictAnalyzer.findConflicts(
                        setup.localManifest, setup.remoteManifest, setup.localDir.toFile(), null);

        assertEquals(1, conflicts.size(), "a null store means no recorded history");
    }

    @Test
    void contentDiffersHandlesOneSidedHash() {
        FileChangeDetector.FileInfo noHash = new FileChangeDetector.FileInfo("p", 10, 0, null);
        FileChangeDetector.FileInfo hashed = new FileChangeDetector.FileInfo("p", 10, 0, "abc");

        assertFalse(
                ConflictAnalyzer.contentDiffers(hashed, noHash),
                "same size and time fall back to metadata despite one-sided hash");
        assertFalse(ConflictAnalyzer.contentDiffers(noHash, hashed));
        FileChangeDetector.FileInfo newer =
                new FileChangeDetector.FileInfo("p", 10, 10_000L, "abc");
        assertTrue(ConflictAnalyzer.contentDiffers(newer, noHash));
        FileChangeDetector.FileInfo bigger = new FileChangeDetector.FileInfo("p", 20, 0, "abc");
        assertTrue(ConflictAnalyzer.contentDiffers(noHash, bigger));
    }
}
