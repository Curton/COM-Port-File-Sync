package com.filesync.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.SyncEvent.ErrorEvent;
import com.filesync.sync.SyncEvent.SyncCompleteEvent;
import com.filesync.sync.SyncPreviewPlan;
import com.filesync.sync.SyncStateStore;
import com.filesync.sync.TestCacheOverride;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

/**
 * End-to-end reproduction of the false CONFLICT reported by combined_log_20261218_131349.txt
 * (11:51:07 one conflict, 12:18:45 five conflicts) under strictly one-sided (sender-only)
 * modifications, covering both transfer paths that can carry the drift.
 *
 * <p>Trigger seen in the log: the 11:30:49 preview planned delta transfers for SyncCoordinator.java
 * and friends (plan hash V1); by the time the deltas were encoded at 11:31:04 the sender's files
 * were back at the old content (V2; the deltas saved 98-99%). The receiver verified the raw
 * sourceMd5 of V2, applied the delta ("Delta applied", no rejection) and stayed at the old bytes,
 * while the manifest MD5 carried with the transfer - and recorded as the confirmed state on both
 * sides - was the stale preview hash of V1. When the sender edited again (V3), the receiver's V2 no
 * longer matched the recorded base and the next preview reported a CONFLICT although the receiver
 * never changed anything.
 *
 * <p>The fix verifies the announced manifest md5 against the bytes actually reconstructed/written
 * on every path (delta and append now join the single-file and batch paths). A transfer of drifted
 * bytes is rejected as a write failure, the receiver keeps its existing copy, the sender keeps its
 * previous confirmed base, and the next preview treats the sender's newer edit as an ordinary
 * one-sided modification that syncs normally.
 */
class OneSidedConflictReproTest {

    @TempDir Path tempDir;

    private PipeSerialPortManager senderPort;
    private PipeSerialPortManager receiverPort;
    private FileSyncManager sender;
    private FileSyncManager receiver;
    private Path senderFolder;
    private Path receiverFolder;

    /** Incompressible text body so the full-file wire size is far above the delta savings bar. */
    private static String body(int lines) {
        StringBuilder sb = new StringBuilder();
        long x = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < lines; i++) {
            x ^= x << 13;
            x ^= x >>> 7;
            x ^= x << 17;
            sb.append("    // ").append(Long.toHexString(x)).append('\n');
        }
        return sb.toString();
    }

    @BeforeEach
    void setUp() throws Exception {
        TestCacheOverride.set(tempDir.resolve("cache").toFile());
        senderFolder = tempDir.resolve("sender");
        receiverFolder = tempDir.resolve("receiver");
        Files.createDirectories(senderFolder);
        Files.createDirectories(receiverFolder);

        Conduit s2r = new Conduit();
        Conduit r2s = new Conduit();
        senderPort = new PipeSerialPortManager(r2s, s2r);
        receiverPort = new PipeSerialPortManager(s2r, r2s);
        senderPort.open("PIPE-S");
        receiverPort.open("PIPE-R");

        sender = new FileSyncManager(senderPort, Mockito.mock(SettingsManager.class));
        receiver = new FileSyncManager(receiverPort, Mockito.mock(SettingsManager.class));
        sender.setSyncFolder(senderFolder.toFile());
        receiver.setSyncFolder(receiverFolder.toFile());

        receiver.startListening("PIPE-R");
        receiver.setIsSender(false);
        sender.startListening("PIPE-S");
        sender.setIsSender(true);
        sender.notifyDirectionChange();

        assertTrue(sender.waitForConnection(10_000), "sender failed to connect");
        assertTrue(receiver.waitForConnection(10_000), "receiver failed to connect");
    }

    @AfterEach
    void tearDown() {
        if (sender != null) {
            sender.stopListening();
        }
        if (receiver != null) {
            receiver.stopListening();
        }
        if (senderPort != null) {
            senderPort.close();
        }
        if (receiverPort != null) {
            receiverPort.close();
        }
        TestCacheOverride.clear();
    }

    @Test
    void deltaPathEditBetweenPreviewAndSendNeverBecomesAConflict() throws Exception {
        // Large text file (> 8 KB) so the sync takes the delta path, mirroring SyncCoordinator.java
        // in the 11:30:49 -> 11:31:05 -> 11:51:07 / 12:18:45 sequence of the log.
        String fileName = "SyncCoordinator.java";
        Path senderFile = senderFolder.resolve(fileName);
        Path receiverFile = receiverFolder.resolve(fileName);

        String base = body(3000);
        String v0 = base + "    // version 0\n}\n";
        String v1 = base + "    // version 1 (previewed)\n}\n";
        // The sender's file changed after previewSync() hashed V1 but before initiateSync(plan)
        // encoded the delta. In the log the bytes were back at the old content; any edit works.
        String v2 = base + "    // version 2 (edited before send)\n}\n";
        String v3 = base + "    // version 3 (next one-sided edit)\n}\n";

        // 1. Initial sync: both sides agree on V0.
        Files.writeString(senderFile, v0, UTF_8);
        SyncPreviewPlan plan0 = sender.previewSync();
        assertNotNull(plan0);
        assertEquals(0, plan0.getConflicts().size());
        runSyncAndAwait(plan0);
        assertEquals(v0, Files.readString(receiverFile, UTF_8));

        assertEquals(FileChangeDetector.manifestMd5(v0.getBytes(UTF_8)), senderBase(fileName));

        // 2. Sender-only edit to V1; previewSync() hashes V1 and plans a delta transfer.
        Files.writeString(senderFile, v1, UTF_8);
        SyncPreviewPlan plan1 = sender.previewSync();
        assertNotNull(plan1);
        assertEquals(0, plan1.getConflicts().size());
        assertTrue(
                plan1.getDeltaCandidatePaths().contains(fileName),
                "the file must be eligible for the delta path (as in the 11:30:49 preview)");

        // 3. Before initiateSync(plan1), the sender's file changes to V2. The receiver is never
        //    touched.
        Files.writeString(senderFile, v2, UTF_8);

        // 4. The delta would carry the live V2 bytes under the stale preview hash of V1. The
        //    receiver must reject it instead of recording V1 as the confirmed base.
        SyncOutcome outcome1 = runSyncAndAwait(plan1);
        assertTrue(
                outcome1.receiverErrors.stream()
                        .anyMatch(m -> m.contains("Delta manifest md5 mismatch")),
                "the drifted delta must be rejected: " + outcome1.receiverErrors);
        assertEquals(
                v0, Files.readString(receiverFile, UTF_8), "the receiver keeps its existing copy");
        assertEquals(
                FileChangeDetector.manifestMd5(v0.getBytes(UTF_8)),
                senderBase(fileName),
                "the sender keeps its previous confirmed base, never the stale preview hash of V1");

        // 5. Sender-only edit to V3: with the receiver still holding the confirmed V0 there is no
        //    divergence and the preview must not invent a conflict.
        Files.writeString(senderFile, v3, UTF_8);
        SyncPreviewPlan plan2 = sender.previewSync();
        assertNotNull(plan2);
        List<ConflictInfo> conflicts = plan2.getConflicts();
        assertTrue(
                conflicts.isEmpty(),
                "only the sender ever changed this file, yet the preview reported a conflict: "
                        + conflicts);
        assertTrue(
                plan2.getDeltaCandidatePaths().contains(fileName),
                "the sender's newer edit must stay a plain delta modification");

        // 6. The next uninterrupted sync converges both sides on V3 and records its hash.
        SyncOutcome outcome2 = runSyncAndAwait(plan2);
        assertTrue(
                outcome2.receiverErrors.isEmpty(), "unexpected errors: " + outcome2.receiverErrors);
        assertEquals(v3, Files.readString(receiverFile, UTF_8));
        assertEquals(FileChangeDetector.manifestMd5(v3.getBytes(UTF_8)), senderBase(fileName));
        assertTrue(sender.previewSync().getConflicts().isEmpty());
    }

    @Test
    void batchPathEditBetweenPreviewAndSendNeverBecomesAConflict() throws Exception {
        // Small text file (< 8 KB) so the sync takes the batch path.
        String fileName = "small.txt";
        Path senderFile = senderFolder.resolve(fileName);
        Path receiverFile = receiverFolder.resolve(fileName);

        String v0 = "version 0\n";
        String v1 = "version 1 (previewed)\n";
        String v2 = "version 2 (edited before send)\n";
        String v3 = "version 3 (next one-sided edit)\n";

        // 1. Initial sync.
        Files.writeString(senderFile, v0, UTF_8);
        runSyncAndAwait(sender.previewSync());
        assertEquals(v0, Files.readString(receiverFile, UTF_8));

        // 2. Sender-only edit to V1, previewSync() plans a batch transfer.
        Files.writeString(senderFile, v1, UTF_8);
        SyncPreviewPlan plan1 = sender.previewSync();
        assertNotNull(plan1);
        assertEquals(0, plan1.getConflicts().size());
        assertFalse(plan1.getDeltaCandidatePaths().contains(fileName));

        // 3. Sender-only edit to V2 between preview and sync; receiver untouched.
        Files.writeString(senderFile, v2, UTF_8);

        // 4. The batch entry carries V2 bytes announced under the preview hash of V1; the batch
        //    verifier rejects it and the sender must not record the stale hash as base.
        SyncOutcome outcome1 = runSyncAndAwait(plan1);
        assertTrue(
                outcome1.receiverErrors.stream().anyMatch(m -> m.contains("manifest md5 mismatch")),
                "the drifted batch entry must be rejected: " + outcome1.receiverErrors);
        assertEquals(v0, Files.readString(receiverFile, UTF_8), "the receiver keeps its old copy");
        assertNotEquals(FileChangeDetector.manifestMd5(v1.getBytes(UTF_8)), senderBase(fileName));
        assertEquals(FileChangeDetector.manifestMd5(v0.getBytes(UTF_8)), senderBase(fileName));

        // 5. Sender-only edit to V3: the next preview must not report a conflict.
        Files.writeString(senderFile, v3, UTF_8);
        SyncPreviewPlan plan2 = sender.previewSync();
        assertNotNull(plan2);
        assertTrue(
                plan2.getConflicts().isEmpty(),
                "only the sender ever changed this file, yet the preview reported a conflict: "
                        + plan2.getConflicts());
        assertTrue(
                plan2.getFilesToTransfer().stream().anyMatch(fi -> fi.getPath().equals(fileName)));

        // 6. The next uninterrupted sync converges both sides on V3.
        SyncOutcome outcome2 = runSyncAndAwait(plan2);
        assertTrue(
                outcome2.receiverErrors.isEmpty(), "unexpected errors: " + outcome2.receiverErrors);
        assertEquals(v3, Files.readString(receiverFile, UTF_8));
        assertEquals(FileChangeDetector.manifestMd5(v3.getBytes(UTF_8)), senderBase(fileName));
        assertTrue(sender.previewSync().getConflicts().isEmpty());
    }

    /** The sender's recorded confirmed base md5 for {@code fileName}, re-read from disk. */
    private String senderBase(String fileName) {
        return SyncStateStore.forFolder(senderFolder.toFile()).base(fileName).md5();
    }

    /** Errors each side reported during one sync; completion comes from SyncCompleteEvent. */
    private static final class SyncOutcome {
        final List<String> senderErrors = new CopyOnWriteArrayList<>();
        final List<String> receiverErrors = new CopyOnWriteArrayList<>();
        final AtomicBoolean senderSyncingAtComplete = new AtomicBoolean();
    }

    private SyncOutcome runSyncAndAwait(SyncPreviewPlan plan) throws Exception {
        CountDownLatch senderDone = new CountDownLatch(1);
        CountDownLatch receiverDone = new CountDownLatch(1);
        SyncOutcome outcome = new SyncOutcome();

        com.filesync.sync.SyncEventListener senderListener =
                event -> {
                    if (event instanceof SyncCompleteEvent) {
                        // The completion event is the listener's signal that the session is over:
                        // the syncing gate must already be released (a listener may start the next
                        // preview from it), not cleared later by the worker's cleanup.
                        outcome.senderSyncingAtComplete.set(sender.isSyncing());
                        senderDone.countDown();
                    } else if (event instanceof ErrorEvent e) {
                        outcome.senderErrors.add(e.getMessage());
                    }
                };
        com.filesync.sync.SyncEventListener receiverListener =
                event -> {
                    if (event instanceof SyncCompleteEvent) {
                        receiverDone.countDown();
                    } else if (event instanceof ErrorEvent e) {
                        outcome.receiverErrors.add(e.getMessage());
                    }
                };

        sender.getEventBus().register(senderListener);
        receiver.getEventBus().register(receiverListener);
        try {
            sender.initiateSync(plan);
            assertTrue(senderDone.await(30, TimeUnit.SECONDS), "sender did not finish sync");
            assertTrue(receiverDone.await(30, TimeUnit.SECONDS), "receiver did not finish sync");
            assertFalse(
                    outcome.senderSyncingAtComplete.get(),
                    "SyncCompleteEvent must be posted after the syncing gate is released");
        } finally {
            sender.getEventBus().unregister(senderListener);
            receiver.getEventBus().unregister(receiverListener);
        }
        return outcome;
    }
}
