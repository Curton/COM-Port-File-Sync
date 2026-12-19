package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.SyncEvent;
import com.filesync.sync.SyncEventType;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Direction can be switched at any time while the link is idle: the user flips the direction
 * button, the new role is applied locally and announced on the live session with DIRECTION_CHANGE,
 * and the peer adopts the complementary role. This is the path behind
 * {@code SyncController.toggleDirection()} ({@code setIsSender} + {@code notifyDirectionChange});
 * no other e2e test exercises it, because roles are otherwise only ever re-negotiated on a fresh
 * connection.
 *
 * <p>The first switch is issued immediately after the opening sync, while the handshake tail may
 * still be delivering the DIRECTION_CHANGE echo each settled end sends in reply to the peer's
 * ROLE_NEGOTIATE ({@code replyWithCurrentRole}). Roles are versioned with a shared role epoch, so
 * that echo carries the superseded epoch and must be discarded instead of reverting the switch;
 * the test therefore also asserts that the flipped roles hold for a grace window.
 */
class DirectionSwitchE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;
    private static final long ROLE_HOLD_MS = 600;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private WireModel model;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-direction-switch").toFile();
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
     * Sync forward, flip the direction on the live session, sync back the other way, flip again and
     * sync forward. The same session must carry all three transfers, and the peer must see the
     * DIRECTION_CHANGED event each time its role is taken over.
     */
    @Test
    @Timeout(180)
    void directionCanBeSwitchedMidSessionAndBackAgain() throws Exception {
        RemotePeer firstSender = sender();
        RemotePeer firstReceiver = receiver();
        List<Boolean> peerDirectionEvents = new CopyOnWriteArrayList<>();
        firstReceiver
                .manager()
                .getEventBus()
                .register(
                        event -> {
                            if (event.getType() == SyncEventType.DIRECTION_CHANGED) {
                                peerDirectionEvents.add(
                                        ((SyncEvent.DirectionEvent) event).isSender());
                            }
                        });

        byte[] forward = "forward before the switch\n".getBytes(StandardCharsets.UTF_8);
        writeFile(firstSender.workspace(), "forward.txt", forward);
        firstSender.sync();
        awaitFileContent(firstReceiver.workspace(), "forward.txt", forward);
        awaitSyncIdle();

        // Flip the direction on the live session straight away: the old sender becomes receiver
        // and announces its new role; the peer takes the complementary sender role. No settling
        // delay: any handshake echo still arriving carries an older role epoch.
        firstSender.manager().setIsSender(false);
        firstSender.manager().notifyDirectionChange();
        BooleanSupplier flipped =
                () ->
                        !firstSender.isSender()
                                && firstReceiver.isSender()
                                && firstSender.isRoleNegotiated()
                                && firstReceiver.isRoleNegotiated();
        await("peer adopts the sender role after the switch", flipped, AWAIT_MS);
        assertRolesHoldFor("the first switch must survive late handshake echoes", ROLE_HOLD_MS, flipped);
        assertTrue(
                peerDirectionEvents.contains(Boolean.TRUE),
                "the peer must post DIRECTION_CHANGED(true) when it takes over: "
                        + peerDirectionEvents);
        assertTrue(
                app.isConnected() && peer.isConnected(),
                "a direction switch must not tear the live session down");

        byte[] reverse = "reverse after the switch\n".getBytes(StandardCharsets.UTF_8);
        writeFile(firstReceiver.workspace(), "reverse.txt", reverse);
        firstReceiver.sync();
        awaitFileContent(firstSender.workspace(), "reverse.txt", reverse);
        awaitSyncIdle();

        // And back: the original sender takes the role again.
        firstReceiver.manager().setIsSender(false);
        firstReceiver.manager().notifyDirectionChange();
        BooleanSupplier back =
                () ->
                        firstSender.isSender()
                                && !firstReceiver.isSender()
                                && firstSender.isRoleNegotiated()
                                && firstReceiver.isRoleNegotiated();
        await("roles flip back to the original sender", back, AWAIT_MS);
        assertRolesHoldFor("the switch back must hold", ROLE_HOLD_MS, back);
        byte[] again = "forward again after switching back\n".getBytes(StandardCharsets.UTF_8);
        writeFile(firstSender.workspace(), "forward-again.txt", again);
        firstSender.sync();
        awaitFileContent(firstReceiver.workspace(), "forward-again.txt", again);
        awaitSyncIdle();

        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up throughout");
        assertArrayEquals(
                reverse,
                Files.readAllBytes(new File(firstSender.workspace(), "reverse.txt").toPath()),
                "the reverse transfer landed on the former sender");
        assertArrayEquals(
                forward,
                Files.readAllBytes(new File(firstReceiver.workspace(), "forward.txt").toPath()),
                "the forward transfer landed on the former receiver");
    }

    // ------------------------------------------------------------------------------ helpers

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

    /**
     * Fails if {@code condition} ever stops holding during {@code ms}. Used after a switch so an
     * announcement that was already on the wire at the time of the switch gets its chance to
     * arrive (and be discarded on its older epoch) inside the test.
     */
    private static void assertRolesHoldFor(String what, long ms, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (!condition.getAsBoolean()) {
                throw new AssertionError("roles flipped back within " + ms + "ms: " + what);
            }
            sleep(20);
        }
    }

    private void awaitFileContent(File dir, String relativePath, byte[] expected) {
        await(
                "file content " + relativePath,
                () -> fileContentMatches(dir, relativePath, expected),
                AWAIT_MS);
    }

    private static boolean fileContentMatches(File dir, String relativePath, byte[] expected) {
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