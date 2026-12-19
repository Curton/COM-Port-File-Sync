package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Interrupted-transfer recovery above the 4 MiB partial-disk-write threshold, end to end. A new
 * file whose wire payload exceeds {@link SyncProtocol#PARTIAL_DISK_WRITE_THRESHOLD_BYTES} is
 * streamed to a {@code .filesync-part} stage while it arrives; pulling the cable mid-transfer must
 * salvage the verified byte prefix to the target path, and the next sync must recognise that prefix
 * as append-resumable and send only the missing tail - never restart from byte zero.
 *
 * <p>Runs at 10 Mbps (like {@link HighSpeedSyncTest}) so a 5 MiB payload crosses in seconds and the
 * unplug can land at a controlled point mid-stage.
 */
class InterruptedResumeE2ETest {

    private static final int BAUD = 10_000_000;
    private static final int PAYLOAD_BYTES = 5 * 1024 * 1024;
    private static final long STAGE_FLUSH_BYTES = 512 * 1024;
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
        root = Files.createTempDirectory("link-lab-interrupted-resume").toFile();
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

    @Test
    @Timeout(240)
    void anInterruptedTransferAboveFourMiBKeepsItsPrefixAndSendsOnlyTheTailNextTime()
            throws Exception {
        RemotePeer originalSender = sender();
        RemotePeer originalReceiver = receiver();
        byte[] payload = randomBytes(PAYLOAD_BYTES);
        writeFile(originalSender.workspace(), "big.bin", payload);

        originalSender.sync();

        // The staged receive writes to ".big.bin.filesync-part" while blocks arrive; the target
        // itself must not exist yet. Pull the cable once the stage has flushed a useful prefix.
        File stage =
                new File(originalReceiver.workspace(), ".big.bin" + SyncProtocol.PARTIAL_SUFFIX);
        await(
                "the staged receive flushes its .filesync-part prefix",
                () -> stage.length() >= STAGE_FLUSH_BYTES,
                AWAIT_MS);
        assertFalse(
                new File(originalReceiver.workspace(), "big.bin").exists(),
                "the target must not exist before the interrupted receive is salvaged");
        link.unplug();
        await(
                "both sides notice the dead link mid-transfer",
                () ->
                        !app.isConnected()
                                && !peer.isConnected()
                                && !app.manager().isRunning()
                                && !peer.manager().isRunning(),
                AWAIT_MS);

        // The interrupted staged receive salvages the verified prefix to the target path, stamped
        // with the sender's lastModified, and drops the stage.
        File salvaged = new File(originalReceiver.workspace(), "big.bin");
        await("the interrupted transfer salvages its prefix", salvaged::isFile, 15_000);
        int kept = (int) salvaged.length();
        assertTrue(
                kept >= STAGE_FLUSH_BYTES && kept < PAYLOAD_BYTES,
                "expected a strict prefix on disk, kept " + kept + " of " + PAYLOAD_BYTES);
        assertArrayEquals(
                Arrays.copyOf(payload, kept),
                Files.readAllBytes(salvaged.toPath()),
                "the salvaged bytes must be the sender's byte prefix");
        assertFalse(stage.exists(), "the .filesync-part stage must be gone after salvage");

        // Reconnect the way the user does; negotiation picks roles fresh, so make sure the side
        // that holds the complete file is the sender again before the resuming sync.
        link.replug();
        app.restart();
        peer.restart();
        awaitSessionAlive();
        if (!originalSender.isSender()) {
            originalSender.manager().setIsSender(true);
            originalSender.manager().notifyDirectionChange();
            await(
                    "roles restored for the resuming sync",
                    () -> originalSender.isSender() && !originalReceiver.isSender(),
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

        // The salvaged prefix is exempted from the conflict path and labelled append-resumable.
        SyncPreviewPlan plan = originalSender.manager().previewSync();
        assertTrue(
                plan.getConflicts().isEmpty(),
                "the salvaged prefix must not surface as a conflict: " + plan.getConflicts());
        assertTrue(
                plan.getAppendResumablePaths().contains("big.bin"),
                "the salvaged prefix must be labelled append-resumable: "
                        + plan.getAppendResumablePaths());
        originalSender.manager().initiateSync(plan);

        await(
                "the receiver holds the complete file after the resumed sync",
                () -> fileMatches(originalReceiver.workspace(), "big.bin", payload),
                AWAIT_MS);
        awaitSyncIdle();

        int tail = PAYLOAD_BYTES - kept;
        String expectedAppendLog = "(+" + tail + " bytes of " + PAYLOAD_BYTES + ")";
        assertTrue(
                originalSender.logLines().stream()
                        .anyMatch(
                                line ->
                                        line.contains("Append-only syncing")
                                                && line.contains("big.bin")
                                                && line.contains(expectedAppendLog)),
                "the resumed sync must send only the missing tail "
                        + expectedAppendLog
                        + "; log was: "
                        + originalSender.logLines());
        assertFalse(
                originalSender.logLines().stream()
                        .anyMatch(line -> line.contains("Requesting block signatures")),
                "the append fast path must skip the signature exchange");
        assertTrue(app.isConnected() && peer.isConnected(), "the link must be up after the resume");
    }

    // ------------------------------------------------------------------------------ helpers

    private RemotePeer sender() {
        return app.isSender() ? app : peer;
    }

    private RemotePeer receiver() {
        return app.isSender() ? peer : app;
    }

    private void awaitSessionAlive() {
        await(
                "connection alive and role negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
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

    private static byte[] randomBytes(int length) {
        byte[] data = new byte[length];
        new Random(0xC0FFEE).nextBytes(data);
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
