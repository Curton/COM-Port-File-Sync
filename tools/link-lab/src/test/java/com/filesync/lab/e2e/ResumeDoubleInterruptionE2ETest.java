package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Interrupted-transfer recovery across more than one interruption: a second unplug during the
 * append-only resume of a >4 MiB file (its tail is itself above the staged-append threshold) must
 * salvage the newly arrived tail prefix on top of the first one and let a third session finish; and
 * changing the sender's file header after the first unplug must make the receiver's salvaged copy
 * stop matching the sender's prefix, so the append fast path is abandoned and the file converges
 * through a full transfer instead of appending onto a stale prefix.
 */
class ResumeDoubleInterruptionE2ETest {

    private static final int BAUD = 10_000_000;
    private static final long AWAIT_MS = 120_000;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private WireModel model;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-double-resume").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(0).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        // The append-resume fast path requires the receiver's manifest md5, which fast mode
        // omits for binaries.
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

    /**
     * A 5.5 MiB new file is unplugged twice: once during the initial staged receive, once during the
     * staged append that resumes it. Both salvages must keep a strict byte prefix on disk; the
     * third sync then completes the file through the append fast path with only the final missing
     * tail on the wire.
     */
    @Test
    @Timeout(360)
    void aSecondUnplugDuringTheResumedAppendKeepsTheNewPrefixAndResumesAgain() throws Exception {
        RemotePeer originalSender = sender();
        RemotePeer originalReceiver = receiver();
        int payloadBytes = 5 * 1024 * 1024 + 512 * 1024;
        byte[] payload = randomBytes(0xD0B1E, payloadBytes);
        writeFile(originalSender.workspace(), "big.bin", payload);
        originalSender.sync();

        File stage =
                new File(originalReceiver.workspace(), ".big.bin" + SyncProtocol.PARTIAL_SUFFIX);
        File target = new File(originalReceiver.workspace(), "big.bin");
        await(
                "the first staged receive flushes a prefix",
                () -> stage.length() >= 64 * 1024,
                AWAIT_MS);
        unplugAndTearDown();
        await(
                "both sides notice the first dead link",
                () ->
                        !app.isConnected()
                                && !peer.isConnected()
                                && !app.manager().isRunning()
                                && !peer.manager().isRunning(),
                AWAIT_MS);
        await(
                "the first interruption salvages its prefix",
                () -> target.isFile() && target.length() > 0 && !stage.exists(),
                20_000);
        long kept1 = target.length();
        assertTrue(
                kept1 > 0 && kept1 < payloadBytes,
                "expected a strict prefix on disk, kept " + kept1 + " of " + payloadBytes);
        assertTrue(
                payloadBytes - kept1 > SyncProtocol.PARTIAL_DISK_WRITE_THRESHOLD_BYTES,
                "the resumed tail must exceed the staged-append threshold; kept1=" + kept1);
        assertPrefixOf(payload, readFile(target));

        reconnectAndRestoreRoles(originalSender, originalReceiver);
        originalSender.logLines().clear();
        SyncPreviewPlan resume = originalSender.manager().previewSync();
        assertTrue(
                resume.getConflicts().isEmpty(),
                "the salvaged prefix must not surface as a conflict: " + resume.getConflicts());
        assertTrue(
                resume.getAppendResumablePaths().contains("big.bin"),
                "the salvaged prefix must be labelled append-resumable: "
                        + resume.getAppendResumablePaths());
        originalSender.manager().initiateSync(resume);

        await(
                "the resumed append stages its tail (>4 MiB)",
                () -> stage.length() >= 64 * 1024,
                AWAIT_MS);
        assertTrue(target.length() < payloadBytes, "the resumed transfer must still be partial");
        unplugAndTearDown();
        await(
                "both sides notice the second dead link",
                () ->
                        !app.isConnected()
                                && !peer.isConnected()
                                && !app.manager().isRunning()
                                && !peer.manager().isRunning(),
                AWAIT_MS);
        await(
                "the second interruption salvages the appended prefix",
                () -> target.length() > kept1 && !stage.exists(),
                20_000);
        long kept2 = target.length();
        assertTrue(
                kept2 < payloadBytes,
                "the second interruption must also stop short of the whole file: " + kept2);
        assertTrue(
                payloadBytes - kept2 > SyncProtocol.PARTIAL_DISK_WRITE_THRESHOLD_BYTES,
                "the final tail must still exceed the staged-append threshold; kept2=" + kept2);
        assertPrefixOf(payload, readFile(target));

        reconnectAndRestoreRoles(originalSender, originalReceiver);
        originalSender.logLines().clear();
        SyncPreviewPlan finalPlan = originalSender.manager().previewSync();
        assertTrue(
                finalPlan.getConflicts().isEmpty(),
                "the twice-salvaged prefix must not conflict: " + finalPlan.getConflicts());
        assertTrue(
                finalPlan.getAppendResumablePaths().contains("big.bin"),
                "the twice-salvaged prefix must still be append-resumable: "
                        + finalPlan.getAppendResumablePaths());
        originalSender.manager().initiateSync(finalPlan);

        await(
                "the receiver holds the complete file after the second resume",
                () -> fileMatches(originalReceiver.workspace(), "big.bin", payload),
                AWAIT_MS);
        awaitSyncIdle();
        assertFalse(
                stage.exists(), "the .filesync-part stage must be gone after the clean transfer");
        assertTrue(
                stagingFiles(originalReceiver.workspace()).isEmpty(),
                "no staging residue may remain: " + stagingFiles(originalReceiver.workspace()));
        String expectedTail = "(+" + (payloadBytes - kept2) + " bytes of " + payloadBytes + ")";
        assertTrue(
                originalSender.logLines().stream()
                        .anyMatch(
                                l ->
                                        l.contains("Append-only syncing")
                                                && l.contains("big.bin")
                                                && l.contains(expectedTail)),
                "the final resume must send only the remaining tail "
                        + expectedTail
                        + "; log was: "
                        + originalSender.logLines());
        assertTrue(app.isConnected() && peer.isConnected(), "the link must be up after the resume");
    }

    /**
     * An append interrupted once leaves a salvaged tail prefix on the receiver. Editing the file's
     * header on the sender afterwards invalidates that prefix: the preview must not label the file
     * append-resumable (nor a delta candidate) and the full transfer must replace the stale prefix
     * with the sender's new bytes.
     */
    @Test
    @Timeout(300)
    void aHeaderChangeAfterTheFirstInterruptionAbandonsAppendAndFallsBackToFullTransfer()
            throws Exception {
        RemotePeer originalSender = sender();
        RemotePeer originalReceiver = receiver();
        byte[] base = randomBytes(71, 32 * 1024);
        writeFile(originalSender.workspace(), "archive.bin", base);
        originalSender.sync();
        awaitFileContent(originalReceiver.workspace(), "archive.bin", base);
        awaitSyncIdle();

        byte[] tail = randomBytes(72, 4 * 1024 * 1024 + 200_000);
        byte[] grown = concat(base, tail);
        writeFile(originalSender.workspace(), "archive.bin", grown);
        SyncPreviewPlan appendPlan = originalSender.manager().previewSync();
        assertTrue(
                appendPlan.getAppendResumablePaths().contains("archive.bin"),
                "the grown file must start on the append path: "
                        + appendPlan.getAppendResumablePaths());
        originalSender.manager().initiateSync(appendPlan);

        File stage =
                new File(
                        originalReceiver.workspace(), ".archive.bin" + SyncProtocol.PARTIAL_SUFFIX);
        File target = new File(originalReceiver.workspace(), "archive.bin");
        await("the staged append flushes a prefix", () -> stage.length() >= 512 * 1024, AWAIT_MS);
        unplugAndTearDown();
        await(
                "both sides notice the dead link mid-append",
                () ->
                        !app.isConnected()
                                && !peer.isConnected()
                                && !app.manager().isRunning()
                                && !peer.manager().isRunning(),
                AWAIT_MS);
        await(
                "the interrupted append salvages its tail prefix",
                () -> target.length() > base.length && !stage.exists(),
                20_000);
        assertPrefixOf(grown, readFile(target));

        // The sender rewrites the first 4 KiB before the next session. The receiver's salvaged
        // copy is no longer a prefix of the sender's file.
        byte[] edited = grown.clone();
        for (int i = 0; i < 4096; i++) {
            edited[i] = (byte) (edited[i] ^ 0xFF);
        }
        writeFile(originalSender.workspace(), "archive.bin", edited);

        reconnectAndRestoreRoles(originalSender, originalReceiver);
        SyncPreviewPlan afterEdit = originalSender.manager().previewSync();
        ConflictInfo conflict = null;
        for (ConflictInfo c : afterEdit.getConflicts()) {
            if (c.getPath().equals("archive.bin")) {
                conflict = c;
            }
        }
        assertTrue(
                conflict != null,
                "a receiver copy that is no longer a prefix must surface as a conflict: "
                        + afterEdit.getConflicts());
        assertFalse(
                afterEdit.getAppendResumablePaths().contains("archive.bin"),
                "a changed header must abandon the append label: "
                        + afterEdit.getAppendResumablePaths());
        assertFalse(
                afterEdit.getDeltaCandidatePaths().contains("archive.bin"),
                "the conflict must not ride the delta path: " + afterEdit.getDeltaCandidatePaths());
        conflict.setResolution(ConflictInfo.Resolution.KEEP_LOCAL);

        originalSender.logLines().clear();
        originalSender.manager().initiateSync(afterEdit);
        awaitFileContent(originalReceiver.workspace(), "archive.bin", edited);
        awaitSyncIdle();
        assertArrayEquals(edited, readFile(target));
        assertFalse(
                originalSender.logLines().stream()
                        .anyMatch(
                                l ->
                                        l.contains("Append-only syncing")
                                                && l.contains("archive.bin")),
                "the sender must not append onto the stale salvaged prefix: "
                        + originalSender.logLines());
        assertTrue(
                originalSender.logLines().stream()
                        .anyMatch(l -> l.contains("Syncing [") && l.contains("archive.bin")),
                "the file must converge through a full transfer: " + originalSender.logLines());
        assertTrue(
                stagingFiles(originalReceiver.workspace()).isEmpty(),
                "no staging residue may remain: " + stagingFiles(originalReceiver.workspace()));
        assertTrue(
                app.isConnected() && peer.isConnected(), "the link must be up after the fallback");
    }

    // ------------------------------------------------------------------------------ helpers

    /**
     * Pulls the cable and immediately tears both listeners down (the hardware-free equivalent of
     * the user pressing Disconnect on each end) so a worker parked in a 10-second block read
     * notices the dead link at once instead of delaying the test; the protocol layer still runs its
     * own interrupted-transfer salvage on the way out.
     */
    private void unplugAndTearDown() {
        link.unplug();
        app.halt();
        peer.halt();
    }

    private void reconnectAndRestoreRoles(RemotePeer originalSender, RemotePeer originalReceiver) {
        link.replug();
        app.restart();
        peer.restart();
        await(
                "connection alive and role negotiated after the reconnect",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
        if (!originalSender.isSender()) {
            originalSender.manager().setIsSender(true);
            originalSender.manager().notifyDirectionChange();
            await(
                    "roles restored for the resuming sync",
                    () ->
                            originalSender.isSender()
                                    && !originalReceiver.isSender()
                                    && originalSender.isRoleNegotiated()
                                    && originalReceiver.isRoleNegotiated(),
                    AWAIT_MS);
        }
        await(
                "both ends transfer-idle after the reconnect",
                () ->
                        !app.manager().isTransferBusy()
                                && !peer.manager().isTransferBusy()
                                && !app.isSyncing()
                                && !peer.isSyncing(),
                15_000);
    }

    private static void assertPrefixOf(byte[] payload, byte[] actual) {
        assertTrue(actual.length > 0, "the salvaged prefix must not be empty");
        assertTrue(
                actual.length < payload.length,
                "the salvaged prefix must still stop short of the whole payload: " + actual.length);
        assertTrue(
                Arrays.equals(Arrays.copyOf(payload, actual.length), actual),
                "the salvaged bytes must be the sender's byte prefix");
    }

    /** Recursive list of protocol staging files (.filesync-part / .filesync-delta) in a folder. */
    private static List<String> stagingFiles(File dir) {
        List<String> out = new ArrayList<>();
        collectStaging(dir, "", out);
        return out;
    }

    private static void collectStaging(File dir, String prefix, List<String> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String rel = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
            if (child.isDirectory()) {
                collectStaging(child, rel, out);
            } else if (child.getName().endsWith(SyncProtocol.PARTIAL_SUFFIX)
                    || child.getName().endsWith(SyncProtocol.DELTA_STAGE_SUFFIX)) {
                out.add(rel);
            }
        }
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

    private static byte[] readFile(File file) throws IOException {
        return Files.readAllBytes(file.toPath());
    }

    private static byte[] concat(byte[] head, byte[] tail) {
        byte[] both = new byte[head.length + tail.length];
        System.arraycopy(head, 0, both, 0, head.length);
        System.arraycopy(tail, 0, both, head.length, tail.length);
        return both;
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
