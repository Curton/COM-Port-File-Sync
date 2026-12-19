package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies graceful {@code disconnect(true)} ({@code CMD_DISCONNECT}) both while idle and
 * mid-transfer: the peer detects the disconnect immediately (without waiting for heartbeat
 * timeout), both sides reset their connection/role/sync state completely, and reconnecting allows
 * subsequent syncs to succeed.
 */
class GracefulDisconnectE2ETest {

    private static final int IDLE_BAUD = 460_800;
    private static final int MID_TRANSFER_BAUD = 5_000_000;
    private static final long AWAIT_MS = 60_000;

    /**
     * Well below the heartbeat-loss timeout (~15s), proving the peer reacted to CMD_DISCONNECT
     * rather than waiting for heartbeats to expire.
     */
    private static final long GRACEFUL_DETECT_BOUND_MS = 5_000;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-graceful-disconnect").toFile();
    }

    @AfterEach
    void tearDown() {
        closeQuietly(peer);
        closeQuietly(app);
        closeQuietly(link);
        deleteRecursively(root);
    }

    private void connectPair(int baud) throws IOException {
        WireModel model = new WireModel().baud(baud).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        await(
                "connection alive and role negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
    }

    @Test
    @Timeout(240)
    void gracefulDisconnectWhenIdleNotifiesPeerImmediatelyAndAllowsReconnectAndSync()
            throws Exception {
        connectPair(IDLE_BAUD);
        RemotePeer initiator = sender();
        RemotePeer remote = receiver();

        long disconnectStart = System.currentTimeMillis();
        initiator.manager().disconnect(true);

        // Peer must perceive CMD_DISCONNECT almost immediately — never via heartbeat timeout.
        await(
                "peer disconnects immediately upon CMD_DISCONNECT",
                () -> !remote.isConnected() && !remote.isRunning(),
                GRACEFUL_DETECT_BOUND_MS);
        long elapsedMs = System.currentTimeMillis() - disconnectStart;
        assertTrue(
                elapsedMs < GRACEFUL_DETECT_BOUND_MS,
                "peer took too long to notice graceful disconnect: " + elapsedMs + "ms");

        // Both ends must have completely reset session state.
        assertStateFullyReset(initiator);
        assertStateFullyReset(remote);
        assertTrue(
                initiator.manager().wasManuallyDisconnected(),
                "initiator must record manual disconnect");
        assertTrue(
                remote.logLines().stream()
                        .anyMatch(line -> line.contains("Connection closed by remote")),
                "peer log must confirm CMD_DISCONNECT teardown: " + remote.logLines());

        // Reconnect on fresh conduits and verify normal sync works.
        link.replug();
        initiator.restart();
        remote.restart();
        await(
                "reconnected and roles re-negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);

        RemotePeer newSender = sender();
        RemotePeer newReceiver = receiver();
        byte[] payload = "synced after graceful idle disconnect\n".getBytes(StandardCharsets.UTF_8);
        writeFile(newSender.workspace(), "after-idle-disconnect.txt", payload);
        newSender.sync();
        awaitFileContent(newReceiver.workspace(), "after-idle-disconnect.txt", payload);
        awaitSyncIdle();
    }

    @Test
    @Timeout(240)
    void gracefulDisconnectMidTransferResetsBothSidesAndAllowsReconnectAndSync() throws Exception {
        connectPair(MID_TRANSFER_BAUD);
        RemotePeer initialSender = sender();
        RemotePeer initialReceiver = receiver();

        // Above PARTIAL_DISK_WRITE_THRESHOLD_BYTES (4 MiB) so it travels as a single FILE_DATA
        // transfer without batch-to-per-file fallback, and takes ~10s at 5 Mbps so disconnect(true)
        // lands cleanly mid-transfer.
        byte[] largePayload = randomBytes(99, 5 * 1024 * 1024);
        writeFile(initialSender.workspace(), "mid-transfer.bin", largePayload);

        SyncPreviewPlan plan = initialSender.manager().previewSync();
        long baselineDelivered = initialSender.outboundStats().releasedBytes();
        initialSender.manager().initiateSync(plan);

        await(
                "transfer actively streaming over the wire",
                () ->
                        initialSender.isSyncing()
                                && initialSender.outboundStats().releasedBytes()
                                        > baselineDelivered + 64 * 1024,
                AWAIT_MS);

        // Gracefully disconnect from the receiver side while XMODEM is actively streaming.
        initialReceiver.manager().disconnect(true);

        // Both sides must unwind cleanly and reset all session state. While XMODEM is mid-block,
        // the sender's retry budget (10 x 10s) plus heartbeat loss can take ~115s to unwind.
        await(
                "both sides disconnected and idle after mid-transfer disconnect",
                () ->
                        !initialReceiver.isConnected()
                                && !initialReceiver.isRunning()
                                && !initialReceiver.isSyncing()
                                && !initialSender.isConnected()
                                && !initialSender.isRunning()
                                && !initialSender.isSyncing(),
                150_000);

        assertStateFullyReset(initialReceiver);
        assertStateFullyReset(initialSender);
        assertTrue(initialReceiver.manager().wasManuallyDisconnected());

        // Reconnect and confirm a full sync completes cleanly (including the interrupted file).
        link.replug();
        initialSender.restart();
        initialReceiver.restart();
        await(
                "reconnected and roles re-negotiated after mid-transfer disconnect",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);

        // Ensure the side holding mid-transfer.bin is the sender for the recovery sync.
        if (!initialSender.isSender()) {
            initialSender.manager().setIsSender(true);
            initialSender.manager().notifyDirectionChange();
            await(
                    "initial sender regains sender role",
                    () -> initialSender.isSender() && !initialReceiver.isSender(),
                    AWAIT_MS);
        }

        byte[] followUp = "post-reconnect file\n".getBytes(StandardCharsets.UTF_8);
        writeFile(initialSender.workspace(), "post-reconnect.txt", followUp);
        initialSender.sync();
        awaitFileContent(initialReceiver.workspace(), "mid-transfer.bin", largePayload);
        awaitFileContent(initialReceiver.workspace(), "post-reconnect.txt", followUp);
        awaitSyncIdle();
    }

    // ------------------------------------------------------------------------------ helpers

    private static void assertStateFullyReset(RemotePeer side) {
        assertFalse(side.isConnected(), "side must not report connected: " + side.state());
        assertFalse(side.isRunning(), "side must not report running: " + side.state());
        assertFalse(side.isRoleNegotiated(), "side must clear roleNegotiated: " + side.state());
        assertFalse(side.isSyncing(), "side must clear syncing: " + side.state());
        assertFalse(
                side.manager().isTransferBusy(), "side must clear transferBusy: " + side.state());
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
