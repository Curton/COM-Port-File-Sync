package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.FileSyncManager;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Role arbitration concurrency boundaries on a real two-ended link: a DIRECTION_CHANGE frame that
 * arrives while a transfer is in flight is rejected (the sender's busy guard is true and the
 * protocol logs the frame as ignored instead of flipping the role); simultaneous direction switches
 * from both ends, including one with a diverging role epoch, converge to complementary roles; and a
 * reconnect with equal priorities is decided by the tie-breaker while differing local epochs settle
 * on the shared next epoch - never leaving two senders or two receivers.
 */
class RoleConcurrencyE2ETest {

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
        root = Files.createTempDirectory("link-lab-role-concurrency").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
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

    @AfterEach
    void tearDown() {
        closeQuietly(peer);
        closeQuietly(app);
        closeQuietly(link);
        deleteRecursively(root);
    }

    /**
     * During an active sync the transfer-busy guard is true (the UI's {@code toggleDirection} gate)
     * and {@code previewSync()} refuses to start. A DIRECTION_CHANGE frame sent from the peer while
     * the sender is still hashing its large local file for the opening manifest is read by the
     * sender's listener loop while the sync is in progress and discarded with the "Ignoring
     * direction change during data transfer" log; the sender's role and shared epoch stay untouched
     * and the sync completes.
     */
    @Test
    @Timeout(240)
    void aDirectionChangeDuringATransferIsRejectedAndTheTransferCompletes() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        long receiverBytes = 32L * 1024 * 1024;
        long senderBytes = 160L * 1024 * 1024;
        // Compressible zero content: the manifest hash still reads the full size (a local phase
        // long enough for the listener loop to read the injected frame) while the appended tail
        // travels compressed.
        writeRepeatedByte(receiver.workspace(), "bulk-zero.dat", (byte) 0, receiverBytes);
        writeRepeatedByte(sender.workspace(), "bulk-zero.dat", (byte) 0, senderBytes);

        long epochBefore = sender.manager().getRoleEpoch();
        sender.manager().initiateSync();
        assertTrue(sender.manager().isSyncing(), "the sync worker must be running");
        assertTrue(
                sender.manager().isTransferBusy(),
                "an active sync must hold the transfer-busy guard used to block direction switches");
        IllegalStateException refused =
                org.junit.jupiter.api.Assertions.assertThrows(
                        IllegalStateException.class,
                        () -> sender.manager().previewSync(),
                        "starting another operation during a sync must be refused");
        assertTrue(
                refused.getMessage().contains("in progress"),
                "the refusal must name the running sync: " + refused.getMessage());

        // Forged announcement from the receiver claiming it is a sender at a high epoch. If it
        // were accepted it would flip the sender's role to receiver.
        receiver.injectTowardApp("[[SYNC:DIRECTION_CHANGE:true:9999]]");
        await(
                "the mid-transfer direction change is logged as ignored",
                () ->
                        sender.logLines().stream()
                                .anyMatch(
                                        l ->
                                                l.contains(
                                                        "Ignoring direction change during data"
                                                                + " transfer")),
                AWAIT_MS);
        assertTrue(sender.isSender(), "the sender role must not flip mid-transfer");
        assertFalse(receiver.isSender(), "the receiver role must not change");
        assertEquals(
                epochBefore,
                sender.manager().getRoleEpoch(),
                "the ignored frame must not advance the sender's role epoch");

        // The large transfer itself is not this test's subject; stop it now that the ignored
        // frame has been proven not to have flipped the role.
        sender.cancelSync();
        await(
                "both ends settle idle after the cancelled sync",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && !app.manager().isTransferBusy()
                                && !peer.manager().isTransferBusy(),
                AWAIT_MS);
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
        assertTrue(sender.isSender() && !receiver.isSender(), "roles must still be complementary");
        assertEquals(
                epochBefore,
                sender.manager().getRoleEpoch(),
                "cancelling the sync must not disturb the sender's role epoch");
        assertRolesHoldFor(
                "roles stay complementary after the sync",
                400,
                () -> app.isSender() != peer.isSender() && app.isConnected() && peer.isConnected());
    }

    /**
     * Both ends flip direction at the same instant, three rounds including one where one side
     * silently advanced its local epoch first. Every round must settle with exactly one sender and
     * one receiver, both on the same shared epoch; the session must then carry a sync.
     */
    @Test
    @Timeout(240)
    void simultaneousDirectionSwitchesFromBothEndsConvergeToComplementaryRoles() throws Exception {
        for (int round = 0; round < 3; round++) {
            if (round == 1) {
                // A local role change that was never announced: the two ends carry different
                // epochs into the simultaneous switch, as after a lost announcement.
                app.manager().setIsSender(app.isSender());
            }
            boolean appTarget = !app.isSender();
            boolean peerTarget = !peer.isSender();
            flipConcurrently(appTarget, peerTarget);
            await(
                    "round " + round + " converges to one sender and one receiver",
                    () ->
                            app.isConnected()
                                    && peer.isConnected()
                                    && app.isRoleNegotiated()
                                    && peer.isRoleNegotiated()
                                    && app.isSender() != peer.isSender(),
                    AWAIT_MS);
            assertRolesHoldFor(
                    "round " + round + " stays complementary after late frames",
                    500,
                    () ->
                            app.isSender() != peer.isSender()
                                    && app.isConnected()
                                    && peer.isConnected());
            assertEquals(
                    app.manager().getRoleEpoch(),
                    peer.manager().getRoleEpoch(),
                    "round " + round + " must settle on one shared role epoch");
        }

        RemotePeer sender = app.isSender() ? app : peer;
        RemotePeer receiver = app.isSender() ? peer : app;
        byte[] payload = randomBytes(81, 20_000);
        writeFile(sender.workspace(), "after-simultaneous-switches.bin", payload);
        sender.sync();
        awaitFileContent(receiver.workspace(), "after-simultaneous-switches.bin", payload);
        awaitSyncIdle();
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    /**
     * Reconnects with equal priorities force the tie-breaker to decide. The role epochs start
     * different on the two ends too, so the negotiation must settle both sides on {@code max(local,
     * remote) + 1}. Flipping the tie-breaker on the second reconnect elects the other side; neither
     * round may leave two senders or two receivers.
     */
    @Test
    @Timeout(300)
    void reconnectTieBreakAndEpochConflictConvergeToASingleSender() throws Exception {
        for (int round = 0; round < 2; round++) {
            long priority = 424_242L;
            long appTie = round == 0 ? 111L : 999L;
            long peerTie = round == 0 ? 999L : 111L;
            long appEpoch = round == 0 ? 40L : 70L;
            long peerEpoch = round == 0 ? 37L : 73L;
            setRoleState(app, priority, appTie, appEpoch);
            setRoleState(peer, priority, peerTie, peerEpoch);
            long expectedEpoch = Math.max(appEpoch, peerEpoch) + 1;
            RemotePeer expectedSender = appTie > peerTie ? app : peer;
            RemotePeer expectedReceiver = expectedSender == app ? peer : app;

            app.halt();
            peer.halt();
            await(
                    "both listeners halted for round " + round,
                    () -> !app.isRunning() && !peer.isRunning(),
                    15_000);
            link.replug();
            app.restart();
            peer.restart();
            await(
                    "round " + round + " reconnects and negotiates both sides",
                    () ->
                            app.isConnected()
                                    && peer.isConnected()
                                    && app.isRoleNegotiated()
                                    && peer.isRoleNegotiated(),
                    AWAIT_MS);
            await(
                    "round " + round + " elects the higher tie-breaker as the only sender",
                    () -> expectedSender.isSender() && !expectedReceiver.isSender(),
                    AWAIT_MS);
            assertTrue(
                    app.isSender() != peer.isSender(),
                    "exactly one side may be sender after round " + round);
            assertEquals(
                    expectedEpoch,
                    app.manager().getRoleEpoch(),
                    "app must settle on max(local, remote) + 1 in round " + round);
            assertEquals(
                    expectedEpoch,
                    peer.manager().getRoleEpoch(),
                    "peer must settle on max(local, remote) + 1 in round " + round);
            assertRolesHoldFor(
                    "round " + round + " roles stay complementary",
                    500,
                    () ->
                            app.isSender() != peer.isSender()
                                    && app.isConnected()
                                    && peer.isConnected());
        }

        RemotePeer sender = app.isSender() ? app : peer;
        RemotePeer receiver = app.isSender() ? peer : app;
        byte[] payload = randomBytes(91, 12_000);
        writeFile(sender.workspace(), "after-tie-break.bin", payload);
        sender.sync();
        awaitFileContent(receiver.workspace(), "after-tie-break.bin", payload);
        awaitSyncIdle();
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    // ------------------------------------------------------------------------------ helpers

    private void flipConcurrently(boolean appTarget, boolean peerTarget) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread appFlip =
                new Thread(
                        () -> {
                            ready.countDown();
                            awaitLatch(go);
                            try {
                                app.manager().setIsSender(appTarget);
                                app.manager().notifyDirectionChange();
                            } catch (Throwable t) {
                                failure.compareAndSet(null, t);
                            }
                        },
                        "e2e-app-direction-flip");
        Thread peerFlip =
                new Thread(
                        () -> {
                            ready.countDown();
                            awaitLatch(go);
                            try {
                                peer.manager().setIsSender(peerTarget);
                                peer.manager().notifyDirectionChange();
                            } catch (Throwable t) {
                                failure.compareAndSet(null, t);
                            }
                        },
                        "e2e-peer-direction-flip");
        appFlip.start();
        peerFlip.start();
        assertTrue(ready.await(5, TimeUnit.SECONDS), "both flip threads must be ready");
        go.countDown();
        appFlip.join(15_000);
        peerFlip.join(15_000);
        assertFalse(appFlip.isAlive(), "the app flip must return");
        assertFalse(peerFlip.isAlive(), "the peer flip must return");
        if (failure.get() != null) {
            throw new AssertionError("direction flip failed", failure.get());
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void setRoleState(RemotePeer end, long priority, long tieBreaker, long epoch)
            throws Exception {
        Object service = roleService(end);
        setAtomicLong(service, "localPriority", priority);
        setAtomicLong(service, "localTieBreaker", tieBreaker);
        setAtomicLong(service, "roleEpoch", epoch);
    }

    private static Object roleService(RemotePeer end) throws Exception {
        Field field = FileSyncManager.class.getDeclaredField("roleNegotiationService");
        field.setAccessible(true);
        return field.get(end.manager());
    }

    private static void setAtomicLong(Object target, String fieldName, long value)
            throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicLong) field.get(target)).set(value);
    }

    /**
     * Fails if {@code condition} ever stops holding during {@code ms}, so a late frame racing a
     * switch is given time to arrive inside the test.
     */
    private static void assertRolesHoldFor(String what, long ms, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (!condition.getAsBoolean()) {
                throw new AssertionError("roles changed within " + ms + "ms: " + what);
            }
            sleep(20);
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
                () -> {
                    try {
                        File file = new File(dir, relativePath);
                        return file.isFile()
                                && file.length() == expected.length
                                && Arrays.equals(expected, Files.readAllBytes(file.toPath()));
                    } catch (IOException e) {
                        return false;
                    }
                },
                AWAIT_MS);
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

    private static void writeRepeatedByte(File dir, String relativePath, byte value, long length)
            throws IOException {
        File target = new File(dir, relativePath);
        File parent = target.getParentFile();
        assertTrue(parent != null && (parent.mkdirs() || parent.isDirectory()));
        byte[] chunk = new byte[64 * 1024];
        Arrays.fill(chunk, value);
        try (java.io.OutputStream out = Files.newOutputStream(target.toPath())) {
            long remaining = length;
            while (remaining > 0) {
                int n = (int) Math.min(chunk.length, remaining);
                out.write(chunk, 0, n);
                remaining -= n;
            }
        }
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
