package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.SyncEvent;
import com.filesync.sync.SyncEventType;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Pending-write selection beyond the single Retry and Skip All covered by {@code
 * SyncFeaturePathsTest}: with four receiver files locked at once the sender receives one
 * write-failure report, then the user retries one pending path, skips another, retries a third and
 * skips the last. The pending queue must shrink by exactly the chosen paths, the skipped files must
 * keep their old bytes, and the next preview must arbitrate the mixed outcome cleanly: retried
 * files agree with the sender, skipped files are plain sender-side transfers (not conflicts), and a
 * later edit to a retried file still transfer silently.
 */
class PendingWriteSelectionE2ETest {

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
        root = Files.createTempDirectory("link-lab-pending-selection").toFile();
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

    @Test
    @Timeout(240)
    void partialRetryAndPartialSkipOfLockedWritesResolveIndependentlyAndArbitrateCleanly()
            throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        List<String> paths =
                List.of("pending-a.txt", "pending-b.txt", "pending-c.txt", "pending-d.txt");
        AtomicReference<List<String>> pending = new AtomicReference<>(List.of());
        receiver.manager()
                .getEventBus()
                .register(
                        event -> {
                            if (event.getType() == SyncEventType.PENDING_FILE_WRITE) {
                                pending.set(pendingPathsOf(event));
                            }
                        });

        Map<String, byte[]> base = new LinkedHashMap<>();
        Map<String, byte[]> edited = new LinkedHashMap<>();
        for (String path : paths) {
            byte[] baseBytes = ("base version of " + path + "\n").getBytes(StandardCharsets.UTF_8);
            byte[] editedBytes =
                    ("edited version of " + path + "\n").getBytes(StandardCharsets.UTF_8);
            base.put(path, baseBytes);
            edited.put(path, editedBytes);
            writeFile(sender.workspace(), path, baseBytes);
        }
        sender.sync();
        for (String path : paths) {
            awaitFileContent(receiver.workspace(), path, base.get(path));
        }
        awaitSyncIdle();

        // Lock all four receiver files, then edit all four on the sender. One sync reports all
        // four as pending writes.
        for (String path : paths) {
            assertTrue(
                    new File(receiver.workspace(), path).setWritable(false),
                    "the receiver lock must be in place for " + path);
        }
        for (Map.Entry<String, byte[]> e : edited.entrySet()) {
            writeFile(sender.workspace(), e.getKey(), e.getValue());
        }
        sender.sync();
        await("all four locked writes are queued", () -> pending.get().equals(paths), AWAIT_MS);
        awaitSyncIdle();
        for (String path : paths) {
            assertArrayEquals(
                    base.get(path),
                    readFile(receiver.workspace(), path),
                    "a locked write must leave the receiver's copy untouched: " + path);
        }

        // Retry A only: its bytes land and leave the queue; B, C and D stay pending.
        File fileA = new File(receiver.workspace(), "pending-a.txt");
        assertTrue(fileA.setWritable(true), "releasing A's lock must succeed");
        receiver.manager().retryPendingWrites(List.of("pending-a.txt"));
        await(
                "the retried path A lands",
                () ->
                        fileMatches(
                                receiver.workspace(), "pending-a.txt", edited.get("pending-a.txt")),
                AWAIT_MS);
        await(
                "the pending queue drops A and keeps B, C, D",
                () ->
                        pending.get()
                                .equals(List.of("pending-b.txt", "pending-c.txt", "pending-d.txt")),
                AWAIT_MS);

        // Skip C only: it leaves the queue without being written (C is still locked).
        receiver.manager().skipPendingWrites(List.of("pending-c.txt"));
        await(
                "skipping C leaves B and D queued",
                () -> pending.get().equals(List.of("pending-b.txt", "pending-d.txt")),
                10_000);
        assertArrayEquals(
                base.get("pending-c.txt"),
                readFile(receiver.workspace(), "pending-c.txt"),
                "a skipped write must not touch the still-locked file");

        // Retry B, then skip D: same mixture in the second half of the queue.
        File fileB = new File(receiver.workspace(), "pending-b.txt");
        assertTrue(fileB.setWritable(true), "releasing B's lock must succeed");
        receiver.manager().retryPendingWrites(List.of("pending-b.txt"));
        await(
                "the retried path B lands",
                () ->
                        fileMatches(
                                receiver.workspace(), "pending-b.txt", edited.get("pending-b.txt")),
                AWAIT_MS);
        await(
                "only the last skipped path D remains queued",
                () -> pending.get().equals(List.of("pending-d.txt")),
                AWAIT_MS);
        receiver.manager().skipPendingWrites(List.of("pending-d.txt"));
        await("skipping D empties the queue", () -> pending.get().isEmpty(), 10_000);
        assertArrayEquals(
                base.get("pending-d.txt"),
                readFile(receiver.workspace(), "pending-d.txt"),
                "a skipped write must not touch the still-locked file");
        assertTrue(
                receiver.logLines().stream()
                        .anyMatch(l -> l.contains("Skipped file: pending-c.txt")),
                "skipping C must be logged: " + receiver.logLines());
        assertTrue(
                receiver.logLines().stream()
                        .anyMatch(l -> l.contains("Skipped file: pending-d.txt")),
                "skipping D must be logged: " + receiver.logLines());

        // Next arbitration: retried A and B already match the sender; skipped C and D still hold
        // the old base, so they are plain sender-side transfers, never conflicts.
        SyncPreviewPlan next = sender.manager().previewSync();
        assertTrue(
                next.getConflicts().isEmpty(),
                "mixed pending handling must not poison the next arbitration: "
                        + next.getConflicts());
        assertEquals(
                Set.of("pending-c.txt", "pending-d.txt"),
                pathsOf(next.getFilesToTransfer()),
                "only the skipped paths remain to transfer: " + next.getFilesToTransfer());
        assertTrue(new File(receiver.workspace(), "pending-c.txt").setWritable(true));
        assertTrue(new File(receiver.workspace(), "pending-d.txt").setWritable(true));
        sender.manager().initiateSync(next);
        awaitFileContent(receiver.workspace(), "pending-c.txt", edited.get("pending-c.txt"));
        awaitFileContent(receiver.workspace(), "pending-d.txt", edited.get("pending-d.txt"));
        awaitSyncIdle();
        assertArrayEquals(
                edited.get("pending-a.txt"), readFile(receiver.workspace(), "pending-a.txt"));
        assertArrayEquals(
                edited.get("pending-b.txt"), readFile(receiver.workspace(), "pending-b.txt"));

        SyncPreviewPlan settled = sender.manager().previewSync();
        assertTrue(
                settled.getFilesToTransfer().isEmpty(),
                "everything converged: " + settled.getFilesToTransfer());
        assertTrue(
                settled.getConflicts().isEmpty(), "no conflicts remain: " + settled.getConflicts());
        assertTrue(
                settled.getFilesToDelete().isEmpty(),
                "nothing may be deleted: " + settled.getFilesToDelete());

        // A later edit to a retried path must still be a silent sender-side transfer.
        byte[] third = "pending-a third version\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "pending-a.txt", third);
        SyncPreviewPlan afterEdit = sender.manager().previewSync();
        assertTrue(
                afterEdit.getConflicts().isEmpty(),
                "a retried file edited again must not conflict: " + afterEdit.getConflicts());
        assertEquals(
                Set.of("pending-a.txt"),
                pathsOf(afterEdit.getFilesToTransfer()),
                "only the edited file needs transfer: " + afterEdit.getFilesToTransfer());
        sender.manager().initiateSync(afterEdit);
        awaitFileContent(receiver.workspace(), "pending-a.txt", third);
        awaitSyncIdle();
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    // ------------------------------------------------------------------------------ helpers

    private static Set<String> pathsOf(List<com.filesync.sync.FileChangeDetector.FileInfo> files) {
        return files.stream()
                .map(com.filesync.sync.FileChangeDetector.FileInfo::getPath)
                .collect(Collectors.toSet());
    }

    /** Reads the pending paths of a package-private event via its public accessor. */
    private static List<String> pendingPathsOf(SyncEvent event) {
        try {
            Method accessor = event.getClass().getMethod("getPendingPaths");
            @SuppressWarnings("unchecked")
            List<String> paths = (List<String>) accessor.invoke(event);
            return paths;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("not a pending-write event: " + event.getType(), e);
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

    private static byte[] readFile(File dir, String relativePath) throws IOException {
        return Files.readAllBytes(new File(dir, relativePath).toPath());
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
