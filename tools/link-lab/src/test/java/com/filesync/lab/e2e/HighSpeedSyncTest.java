package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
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
 * Full application stack on a 10 Mbps loopback: a single large file must cross the emulated link
 * without a stall, a false disconnect, or a retransmission plateau. The other e2e classes run at
 * 460800 baud; this one pins the rate the field report used (a real virtual COM pair driven by
 * {@code link-lab peer --baud 10000000}).
 *
 * <p>Runs under the {@code e2e} profile only, like the rest of this package.
 */
class HighSpeedSyncTest {

    private static final int BAUD = 10_000_000;
    private static final int PAYLOAD_BYTES = 8 * 1024 * 1024;
    private static final long AWAIT_MS = 120_000;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-highspeed").toFile();
        WireModel model = new WireModel().baud(BAUD).latencyMillis(0).jitterMillis(1);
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

    @Test
    @Timeout(180)
    void eightMegabytesCrossTheTenMegabitLink() throws Exception {
        RemotePeer sender = app.isSender() ? app : peer;
        RemotePeer receiver = app.isSender() ? peer : app;
        byte[] payload = randomBytes(PAYLOAD_BYTES);
        writeFile(sender.workspace(), "large.bin", payload);

        long started = System.currentTimeMillis();
        sender.sync();
        await(
                "large file delivered intact",
                () -> fileMatches(receiver.workspace(), "large.bin", payload),
                AWAIT_MS);
        await("both sync workers idle", () -> !app.isSyncing() && !peer.isSyncing(), AWAIT_MS);
        long elapsedMs = System.currentTimeMillis() - started;

        System.out.println(
                "[highspeed] "
                        + (PAYLOAD_BYTES / (1024 * 1024))
                        + " MiB in "
                        + elapsedMs
                        + " ms ("
                        + (PAYLOAD_BYTES / 1024 * 1000L / Math.max(1, elapsedMs))
                        + " KiB/s)");
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
        assertArrayEquals(
                payload, Files.readAllBytes(new File(receiver.workspace(), "large.bin").toPath()));
        assertTrue(
                sender.logLines().stream().anyMatch(l -> l.contains("Sync completed successfully")),
                "the sender must report success after an intact transfer; log was: "
                        + sender.logLines());
        assertTrue(
                sender.logLines().stream().noneMatch(l -> l.contains("Sync failed")),
                "the sender must not report a completed transfer as failed; log was: "
                        + sender.logLines());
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
