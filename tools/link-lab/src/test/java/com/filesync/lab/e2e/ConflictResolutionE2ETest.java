package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.ConflictAnalyzer;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import com.filesync.sync.SyncStateStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The conflict resolutions the UI applies besides the default local-wins: KEEP_REMOTE (the sender
 * adopts the receiver's bytes and both ends record the adopted state as confirmed), MERGE (the
 * merged text is written locally and sent to the receiver), SKIP (neither side moves, and the
 * divergence must resurface on the next preview because nothing was confirmed), {@link
 * ConflictInfo.ApplyTarget#REMOTE_ONLY}, binary KEEP_LOCAL/KEEP_REMOTE, and the UNRESOLVED
 * sender-wins fallback. The headless harness drives the same objects {@code SyncController} drives:
 * preview conflicts, fetch the remote bytes, filter trivial diffs, set resolution/merged content,
 * then run the session.
 */
class ConflictResolutionE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private WireModel model;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-conflict-resolutions").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        // These resolution scenarios create independently modified copies without a shared base
        // and expect hash-verified conflicts for binaries; fast mode arbitrates by timestamp.
        app.manager().setFastMode(false);
        peer.manager().setFastMode(false);
        await(
                "connection alive and role negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
    }

    @AfterEach
    void tearDown() {
        closeQuietly(peer);
        closeQuietly(app);
        closeQuietly(link);
        deleteRecursively(root);
    }

    @Test
    @Timeout(240)
    void keepRemoteMergeAndSkipResolutionsTakeEffectAndOnlySkipSurvivesTheNextPreview()
            throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] senderKeepRemote =
                "sender version of keep-remote\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverKeepRemote =
                "receiver version of keep-remote\n".getBytes(StandardCharsets.UTF_8);
        byte[] senderMerge = "line one\nsender change\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverMerge = "line one\nreceiver change\n".getBytes(StandardCharsets.UTF_8);
        byte[] mergedBytes =
                "line one\nsender change\nreceiver change\n".getBytes(StandardCharsets.UTF_8);
        byte[] senderSkip = randomBytes(1, 3_000);
        byte[] receiverSkip = randomBytes(2, 3_001);

        writeFile(sender.workspace(), "keep-remote.txt", senderKeepRemote);
        writeFile(receiver.workspace(), "keep-remote.txt", receiverKeepRemote);
        writeFile(sender.workspace(), "merge-text.txt", senderMerge);
        writeFile(receiver.workspace(), "merge-text.txt", receiverMerge);
        writeFile(sender.workspace(), "skip-binary.bin", senderSkip);
        writeFile(receiver.workspace(), "skip-binary.bin", receiverSkip);

        // No sync history exists, so every differing path conflicts.
        SyncPreviewPlan plan = sender.manager().previewSync();
        List<ConflictInfo> conflicts = new ArrayList<>(plan.getConflicts());
        assertEquals(
                3,
                conflicts.size(),
                "all three differing files conflict with no base recorded: " + conflicts);
        for (ConflictInfo conflict : conflicts) {
            byte[] remote = sender.fetchContent(conflict.getPath());
            assertNotNull(
                    remote,
                    "the conflict content fetch must return the receiver's bytes for "
                            + conflict.getPath());
            conflict.setRemoteContent(remote);
        }
        ConflictAnalyzer.filterTrivialConflicts(conflicts);
        assertEquals(3, conflicts.size(), "none of these conflicts is whitespace-only");

        ConflictInfo keepRemote = conflictOf(conflicts, "keep-remote.txt");
        keepRemote.setResolution(ConflictInfo.Resolution.KEEP_REMOTE);

        ConflictInfo merge = conflictOf(conflicts, "merge-text.txt");
        assertFalse(merge.isBinary(), "the .txt conflict follows the text merge flow");
        merge.setMergedContent(new String(mergedBytes, StandardCharsets.UTF_8));
        merge.setResolution(ConflictInfo.Resolution.MERGE);

        ConflictInfo skip = conflictOf(conflicts, "skip-binary.bin");
        assertTrue(skip.isBinary(), "the .bin conflict is binary");
        skip.setResolution(ConflictInfo.Resolution.SKIP);

        // Default ApplyTarget.BOTH: KEEP_REMOTE overwrites the sender's local copy, MERGE writes
        // the merged text locally before sending it, SKIP leaves both sides alone.
        sender.manager().initiateSync(plan);

        await(
                "sender adopts the receiver's keep-remote.txt locally",
                () -> fileMatches(sender.workspace(), "keep-remote.txt", receiverKeepRemote),
                AWAIT_MS);
        awaitFileContent(sender.workspace(), "merge-text.txt", mergedBytes);
        awaitFileContent(receiver.workspace(), "merge-text.txt", mergedBytes);
        awaitSyncIdle();

        awaitFileContent(receiver.workspace(), "keep-remote.txt", receiverKeepRemote);
        assertArrayEquals(
                senderSkip,
                Files.readAllBytes(new File(sender.workspace(), "skip-binary.bin").toPath()),
                "SKIP must leave the sender's bytes untouched");
        assertArrayEquals(
                receiverSkip,
                Files.readAllBytes(new File(receiver.workspace(), "skip-binary.bin").toPath()),
                "SKIP must leave the receiver's bytes untouched");

        // Next preview: the two resolved paths are settled on both ends; only the skipped conflict
        // survives, because SKIP confirms nothing and the divergence was never resolved.
        SyncPreviewPlan next = sender.manager().previewSync();
        assertEquals(
                List.of("skip-binary.bin"),
                next.getConflicts().stream()
                        .map(ConflictInfo::getPath)
                        .sorted()
                        .collect(Collectors.toList()),
                "only the skipped conflict may survive the session: " + next.getConflicts());
        assertTrue(
                next.getFilesToTransfer().stream()
                        .noneMatch(fi -> fi.getPath().equals("keep-remote.txt")),
                "keep-remote.txt must not be transferred again: " + next.getFilesToTransfer());
        assertTrue(
                next.getFilesToTransfer().stream()
                        .noneMatch(fi -> fi.getPath().equals("merge-text.txt")),
                "the merged text must not be transferred again: " + next.getFilesToTransfer());
    }

    @Test
    @Timeout(240)
    void mergeAndKeepRemoteWithRemoteOnlyLeaveLocalUntouchedAndTrackBaseline() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] senderMerge = "line one\nsender local only\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverMerge = "line one\nreceiver old\n".getBytes(StandardCharsets.UTF_8);
        byte[] mergedBytes =
                "line one\nsender local only\nreceiver merged\n".getBytes(StandardCharsets.UTF_8);
        byte[] senderKeepRemote = "sender keep-remote local\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverKeepRemote =
                "receiver keep-remote remote\n".getBytes(StandardCharsets.UTF_8);

        writeFile(sender.workspace(), "merge-remote-only.txt", senderMerge);
        writeFile(receiver.workspace(), "merge-remote-only.txt", receiverMerge);
        writeFile(sender.workspace(), "keep-remote-only.txt", senderKeepRemote);
        writeFile(receiver.workspace(), "keep-remote-only.txt", receiverKeepRemote);

        SyncPreviewPlan plan = sender.manager().previewSync();
        List<ConflictInfo> conflicts = new ArrayList<>(plan.getConflicts());
        assertEquals(2, conflicts.size());
        for (ConflictInfo conflict : conflicts) {
            byte[] remote = sender.fetchContent(conflict.getPath());
            assertNotNull(remote);
            conflict.setRemoteContent(remote);
        }

        ConflictInfo merge = conflictOf(conflicts, "merge-remote-only.txt");
        merge.setMergedContent(new String(mergedBytes, StandardCharsets.UTF_8));
        merge.setApplyTarget(ConflictInfo.ApplyTarget.REMOTE_ONLY);
        merge.setResolution(ConflictInfo.Resolution.MERGE);

        ConflictInfo keepRemote = conflictOf(conflicts, "keep-remote-only.txt");
        keepRemote.setApplyTarget(ConflictInfo.ApplyTarget.REMOTE_ONLY);
        keepRemote.setResolution(ConflictInfo.Resolution.KEEP_REMOTE);

        sender.manager().initiateSync(plan);
        awaitFileContent(receiver.workspace(), "merge-remote-only.txt", mergedBytes);
        awaitSyncIdle();

        // REMOTE_ONLY must never overwrite the sender's local files.
        assertArrayEquals(
                senderMerge,
                Files.readAllBytes(new File(sender.workspace(), "merge-remote-only.txt").toPath()),
                "MERGE + REMOTE_ONLY must not overwrite local file");
        assertArrayEquals(
                senderKeepRemote,
                Files.readAllBytes(new File(sender.workspace(), "keep-remote-only.txt").toPath()),
                "KEEP_REMOTE + REMOTE_ONLY must not overwrite local file");
        assertArrayEquals(
                receiverKeepRemote,
                Files.readAllBytes(new File(receiver.workspace(), "keep-remote-only.txt").toPath()),
                "KEEP_REMOTE + REMOTE_ONLY must leave receiver untouched");

        // Baseline state: MERGE + REMOTE_ONLY confirmed the merged content written to receiver;
        // KEEP_REMOTE + REMOTE_ONLY did not adopt locally, so no base was recorded.
        SyncStateStore senderStore = SyncStateStore.forFolder(sender.workspace());
        SyncStateStore.Confirmed mergedBase = senderStore.base("merge-remote-only.txt");
        assertNotNull(mergedBase, "MERGE + REMOTE_ONLY must confirm the merged content as base");
        assertEquals(FileChangeDetector.manifestMd5(mergedBytes), mergedBase.md5());
        assertEquals(
                null,
                senderStore.base("keep-remote-only.txt"),
                "KEEP_REMOTE + REMOTE_ONLY must not record a confirmed base");

        // Next preview: merge-remote-only.txt has R == B and L != R, so it is a clean one-sided
        // transfer (no conflict); keep-remote-only.txt still has no base and resurfaces as a
        // conflict.
        SyncPreviewPlan next = sender.manager().previewSync();
        assertEquals(
                List.of("keep-remote-only.txt"),
                next.getConflicts().stream()
                        .map(ConflictInfo::getPath)
                        .sorted()
                        .collect(Collectors.toList()),
                "only keep-remote-only.txt should remain a conflict: " + next.getConflicts());
        assertTrue(
                next.getFilesToTransfer().stream()
                        .anyMatch(fi -> fi.getPath().equals("merge-remote-only.txt")),
                "merge-remote-only.txt should now be a plain one-sided transfer");
    }

    @Test
    @Timeout(240)
    void binaryConflictsKeepLocalAndKeepRemoteConvergeBothSides() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] senderKeepLocal = randomBytes(11, 4_096);
        byte[] receiverKeepLocal = randomBytes(12, 4_100);
        byte[] senderKeepRemote = randomBytes(21, 5_000);
        byte[] receiverKeepRemote = randomBytes(22, 5_010);

        writeFile(sender.workspace(), "bin-keep-local.bin", senderKeepLocal);
        writeFile(receiver.workspace(), "bin-keep-local.bin", receiverKeepLocal);
        writeFile(sender.workspace(), "bin-keep-remote.bin", senderKeepRemote);
        writeFile(receiver.workspace(), "bin-keep-remote.bin", receiverKeepRemote);

        SyncPreviewPlan plan = sender.manager().previewSync();
        List<ConflictInfo> conflicts = new ArrayList<>(plan.getConflicts());
        assertEquals(2, conflicts.size());
        for (ConflictInfo conflict : conflicts) {
            assertTrue(conflict.isBinary(), "expected binary conflict for " + conflict.getPath());
            byte[] remote = sender.fetchContent(conflict.getPath());
            assertNotNull(remote);
            conflict.setRemoteContent(remote);
        }

        conflictOf(conflicts, "bin-keep-local.bin")
                .setResolution(ConflictInfo.Resolution.KEEP_LOCAL);
        conflictOf(conflicts, "bin-keep-remote.bin")
                .setResolution(ConflictInfo.Resolution.KEEP_REMOTE);

        sender.manager().initiateSync(plan);
        awaitFileContent(receiver.workspace(), "bin-keep-local.bin", senderKeepLocal);
        awaitFileContent(sender.workspace(), "bin-keep-remote.bin", receiverKeepRemote);
        awaitSyncIdle();

        assertArrayEquals(
                senderKeepLocal,
                Files.readAllBytes(new File(sender.workspace(), "bin-keep-local.bin").toPath()));
        assertArrayEquals(
                receiverKeepRemote,
                Files.readAllBytes(new File(receiver.workspace(), "bin-keep-remote.bin").toPath()));

        SyncPreviewPlan next = sender.manager().previewSync();
        assertTrue(next.getConflicts().isEmpty(), "both binary conflicts must be settled");
        assertTrue(next.getFilesToTransfer().isEmpty(), "no re-transfer after binary convergence");
    }

    @Test
    @Timeout(240)
    void unresolvedConflictsDefaultToSenderWins() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] senderText = "sender wins text\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverText = "receiver loses text\n".getBytes(StandardCharsets.UTF_8);
        byte[] senderBin = randomBytes(31, 3_500);
        byte[] receiverBin = randomBytes(32, 3_505);

        writeFile(sender.workspace(), "unresolved.txt", senderText);
        writeFile(receiver.workspace(), "unresolved.txt", receiverText);
        writeFile(sender.workspace(), "unresolved.bin", senderBin);
        writeFile(receiver.workspace(), "unresolved.bin", receiverBin);

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertEquals(2, plan.getConflicts().size());
        for (ConflictInfo conflict : plan.getConflicts()) {
            assertEquals(
                    ConflictInfo.Resolution.UNRESOLVED,
                    conflict.getResolution(),
                    "fresh preview conflicts must start UNRESOLVED");
        }

        // Sync directly without resolving: default behavior is sender wins.
        sender.manager().initiateSync(plan);
        awaitFileContent(receiver.workspace(), "unresolved.txt", senderText);
        awaitFileContent(receiver.workspace(), "unresolved.bin", senderBin);
        awaitSyncIdle();

        SyncPreviewPlan next = sender.manager().previewSync();
        assertTrue(next.getConflicts().isEmpty(), "unresolved conflicts settled by sender-wins");
        assertTrue(next.getFilesToTransfer().isEmpty(), "both sides now match");
    }

    // ------------------------------------------------------------------------------ helpers

    private static ConflictInfo conflictOf(List<ConflictInfo> conflicts, String path) {
        for (ConflictInfo conflict : conflicts) {
            if (conflict.getPath().equals(path)) {
                return conflict;
            }
        }
        throw new AssertionError("no conflict for " + path + " in " + conflicts);
    }

    private RemotePeer sender() {
        return app.isSender() ? app : peer;
    }

    private RemotePeer receiver() {
        return app.isSender() ? peer : app;
    }

    private void awaitSyncIdle() {
        await(
                "sync workers idle",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && app.isConnected()
                                && peer.isConnected(),
                AWAIT_MS);
    }

    private void awaitFileContent(File dir, String relativePath, byte[] expected) {
        await(
                "file content " + relativePath,
                () -> fileMatches(dir, relativePath, expected),
                AWAIT_MS);
    }

    private static boolean fileMatches(File dir, String relativePath, byte[] expected) {
        try {
            File file = new File(dir, relativePath);
            return file.isFile()
                    && file.length() == expected.length
                    && Arrays.equals(expected, Files.readAllBytes(file.toPath()));
        } catch (IOException e) {
            return false;
        }
    }

    private static void await(String what, BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(25);
        }
        throw new AssertionError("timed out after " + timeoutMs + "ms waiting for: " + what);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] randomBytes(long seed, int length) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void writeFile(File dir, String relativePath, byte[] data) throws IOException {
        File target = new File(dir, relativePath);
        File parent = target.getParentFile();
        assertTrue(parent != null && (parent.mkdirs() || parent.isDirectory()));
        Files.write(target.toPath(), data);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Teardown must not mask a test failure.
        }
    }

    private static void deleteRecursively(File dir) {
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        dir.delete();
    }
}
