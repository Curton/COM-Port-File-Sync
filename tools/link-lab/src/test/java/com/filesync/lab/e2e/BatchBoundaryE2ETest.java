package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies multi-batch splitting boundaries in {@code SyncCoordinator} and {@code
 * BatchTransferSession}:
 *
 * <ul>
 *   <li>Entry-count cap ({@code MAX_ENTRIES_PER_BATCH = 256}) with tiny files whose total encoded
 *       size stays well below the ~32 KiB byte target.
 *   <li>Byte-target cap (~32 KiB) with fewer than 256 incompressible files whose total encoded size
 *       exceeds the target.
 * </ul>
 */
class BatchBoundaryE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;
    private static final int MAX_ENTRIES_PER_BATCH = 256;
    private static final Pattern BATCH_SENT_PATTERN =
            Pattern.compile("Batch of (\\d+) files sent in \\d+ms");

    private List<String> traceLines;
    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private WireModel model;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        traceLines = new CopyOnWriteArrayList<>();
        trace = new Trace(true, null, traceLines::add);
        root = Files.createTempDirectory("link-lab-batch-boundary").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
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
    void moreThan256SmallFilesSplitAcrossMultipleBatchesAtEntryCap() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        int fileCount = 270;
        int expectedRemainder = fileCount - MAX_ENTRIES_PER_BATCH;
        Map<String, byte[]> expected = new LinkedHashMap<>();
        for (int i = 0; i < fileCount; i++) {
            String path = String.format("f%03d.txt", i);
            byte[] content = ("entry-" + i + "\n").getBytes(StandardCharsets.UTF_8);
            writeFile(sender.workspace(), path, content);
            expected.put(path, content);
        }

        traceLines.clear();
        SyncPreviewPlan plan = sender.sync();
        assertTrue(plan.getConflicts().isEmpty(), "new small files must not conflict");
        assertEquals(fileCount, plan.getFilesToTransfer().size());

        awaitAllFileContents(receiver.workspace(), expected);
        awaitSyncIdle();
        await(
                "sender records sync completion",
                () ->
                        sender.logLines().stream()
                                .anyMatch(l -> l.contains("Sync completed successfully")),
                AWAIT_MS);

        long batchDataFrames = countWireFrames("BATCH_DATA:");
        assertEquals(
                2,
                batchDataFrames,
                "270 tiny files must split into exactly 2 BATCH_DATA frames (256 + "
                        + expectedRemainder
                        + ")");
        assertTrue(
                hasWireFrame("SYNC_COMPLETE"),
                "wire trace must contain SYNC_COMPLETE after multi-batch transfer");
        assertTrue(
                hasWireFrame("WRITE_FAILURES:0"),
                "receiver must report 0 write failures after multi-batch transfer");

        List<Integer> batchCounts = extractBatchSentCounts(sender.logLines());
        assertEquals(
                List.of(MAX_ENTRIES_PER_BATCH, expectedRemainder),
                batchCounts,
                "sender must send 256 entries in the first batch and "
                        + expectedRemainder
                        + " in the second, logs="
                        + sender.logLines());

        SyncPreviewPlan converged = sender.manager().previewSync();
        assertTrue(
                converged.getFilesToTransfer().isEmpty(),
                "multi-batch transfer must converge: " + converged.getFilesToTransfer());
        assertTrue(converged.getConflicts().isEmpty(), "converged state must have no conflicts");
    }

    @Test
    @Timeout(240)
    void byteTargetSplitsPayloadIntoMultipleBatchesBelowEntryCap() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        int fileCount = 16;
        int fileSize = 3_000; // ~48 KiB raw incompressible total (> 32 KiB target, < 256 files)
        Map<String, byte[]> expected = new LinkedHashMap<>();
        for (int i = 0; i < fileCount; i++) {
            String path = String.format("b%02d.bin", i);
            byte[] content = randomBytes(fileSize, 100L + i);
            writeFile(sender.workspace(), path, content);
            expected.put(path, content);
        }

        traceLines.clear();
        SyncPreviewPlan plan = sender.sync();
        assertTrue(plan.getConflicts().isEmpty(), "new binary files must not conflict");
        assertEquals(fileCount, plan.getFilesToTransfer().size());

        awaitAllFileContents(receiver.workspace(), expected);
        awaitSyncIdle();
        await(
                "sender records sync completion",
                () ->
                        sender.logLines().stream()
                                .anyMatch(l -> l.contains("Sync completed successfully")),
                AWAIT_MS);

        long batchDataFrames = countWireFrames("BATCH_DATA:");
        assertTrue(
                batchDataFrames >= 2,
                "48 KiB incompressible payload must split into >= 2 BATCH_DATA frames, got "
                        + batchDataFrames);
        assertTrue(
                hasWireFrame("SYNC_COMPLETE"),
                "wire trace must contain SYNC_COMPLETE after byte-split batches");
        assertTrue(
                hasWireFrame("WRITE_FAILURES:0"),
                "receiver must report 0 write failures after byte-split batches");

        List<Integer> batchCounts = extractBatchSentCounts(sender.logLines());
        assertTrue(
                batchCounts.size() >= 2,
                "expected >= 2 batches in sender logs, got " + batchCounts);
        int totalSent = 0;
        for (int count : batchCounts) {
            assertTrue(
                    count > 0 && count < MAX_ENTRIES_PER_BATCH,
                    "byte-target batch size must stay below entry cap: " + batchCounts);
            totalSent += count;
        }
        assertEquals(
                fileCount,
                totalSent,
                "total entries across all batches must match file count: " + batchCounts);

        SyncPreviewPlan converged = sender.manager().previewSync();
        assertTrue(
                converged.getFilesToTransfer().isEmpty(),
                "byte-split multi-batch transfer must converge: " + converged.getFilesToTransfer());
        assertTrue(converged.getConflicts().isEmpty(), "converged state must have no conflicts");
    }

    private long countWireFrames(String commandPrefix) {
        // Each frame on the back-to-back DuplexLink is traced once on the sender's outbound tap
        // ([LAB->APP]) and once on the receiver's inbound tap ([APP->LAB]); count outbound only.
        String needle = "FRAME [[SYNC:" + commandPrefix;
        return traceLines.stream()
                .filter(l -> l.contains("[LAB->APP]") && l.contains(needle))
                .count();
    }

    private boolean hasWireFrame(String commandAndParams) {
        String needle = "FRAME [[SYNC:" + commandAndParams + "]]";
        return traceLines.stream().anyMatch(l -> l.contains(needle));
    }

    private static List<Integer> extractBatchSentCounts(List<String> logs) {
        List<Integer> counts = new ArrayList<>();
        for (String line : logs) {
            Matcher m = BATCH_SENT_PATTERN.matcher(line);
            if (m.find()) {
                counts.add(Integer.parseInt(m.group(1)));
            }
        }
        return counts;
    }

    private void awaitAllFileContents(File dir, Map<String, byte[]> expected) {
        await(
                "all " + expected.size() + " files synced with matching content",
                () -> {
                    for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
                        if (!fileContentMatches(dir, entry.getKey(), entry.getValue())) {
                            return false;
                        }
                    }
                    return true;
                },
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

    private static byte[] randomBytes(int length, long seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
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
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs(), "must create " + parent);
        }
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
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
