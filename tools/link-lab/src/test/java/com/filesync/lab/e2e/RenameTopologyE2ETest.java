package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Rename-topology regressions that the single-file rename tests cannot see: a case-only rename on
 * the receiver's filesystem semantics (case-insensitive macOS/Windows volumes vs case-sensitive
 * Linux) and swaps / chains of renames where the receiver must not clobber the wrong source while
 * applying transfers, moves and deletes.
 */
class RenameTopologyE2ETest {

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
        root = Files.createTempDirectory("link-lab-rename-topology").toFile();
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
     * A pure case rename must converge without either side fighting over the two spellings.
     *
     * <p>On a case-insensitive receiver filesystem the two spellings are one file: the preview must
     * plan neither a transfer nor a delete (only log the case-only notice), and a later content
     * edit under the new spelling must transfer without a delete loop. On a case-sensitive receiver
     * the rename is a genuine transfer-plus-delete; either way the next preview must be empty and
     * neither side loses the content.
     */
    @Test
    @Timeout(180)
    void caseOnlyRenameConvergesOnBothFilesystemSemantics() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setStrictSyncMode(true);

        byte[] original = "case-only rename payload\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "case-only.txt", original);
        SyncPreviewPlan first = sender.sync();
        assertEquals(
                Set.of("case-only.txt"),
                pathsOf(first.getFilesToTransfer()),
                "the baseline sync carries case-only.txt");
        awaitFileContent(receiver.workspace(), "case-only.txt", original);
        awaitSyncIdle();

        boolean caseInsensitive = isCaseInsensitive(receiver.workspace());
        assertTrue(
                new File(sender.workspace(), "case-only.txt")
                        .renameTo(new File(sender.workspace(), "Case-Only.txt")),
                "the sender-side case rename must succeed");

        SyncPreviewPlan renamed = sender.sync();
        if (caseInsensitive) {
            assertTrue(
                    renamed.getFilesToTransfer().isEmpty(),
                    "a case-insensitive receiver already holds the file: "
                            + renamed.getFilesToTransfer());
            assertTrue(
                    renamed.getFilesToDelete().isEmpty(),
                    "the old spelling must not be scheduled for deletion: "
                            + renamed.getFilesToDelete());
            assertTrue(
                    renamed.getRenames().isEmpty(),
                    "a case-only pair is not a FILE_RENAME move: " + renamed.getRenames());
            assertTrue(
                    sender.logLines().stream()
                            .anyMatch(
                                    l ->
                                            l.contains(
                                                    "differ from the receiver only by letter case")),
                    "the preview must report the case-only rename, log was: " + sender.logLines());
            awaitFileContent(receiver.workspace(), "Case-Only.txt", original);
            awaitSyncIdle();

            // Editing the content under the new spelling must transfer it without deleting the
            // receiver file the write resolves to, and then stop (no endless re-sync loop).
            byte[] edited =
                    "case-only rename payload, edited under new spelling\n"
                            .getBytes(StandardCharsets.UTF_8);
            writeFile(sender.workspace(), "Case-Only.txt", edited);
            SyncPreviewPlan editedPlan = sender.sync();
            assertEquals(
                    Set.of("Case-Only.txt"),
                    pathsOf(editedPlan.getFilesToTransfer()),
                    "the edit under the new spelling must transfer");
            assertTrue(
                    editedPlan.getFilesToDelete().isEmpty(),
                    "the transfer must not be paired with a folded delete: "
                            + editedPlan.getFilesToDelete());
            assertTrue(editedPlan.getRenames().isEmpty(), "the edit is not a rename");
            awaitFileContent(receiver.workspace(), "Case-Only.txt", edited);
            awaitSyncIdle();

            SyncPreviewPlan converged = sender.manager().previewSync();
            assertTrue(
                    converged.getFilesToTransfer().isEmpty(),
                    "no retransfer loop after the edit: " + converged.getFilesToTransfer());
            assertTrue(
                    converged.getFilesToDelete().isEmpty(),
                    "no delete loop after the edit: " + converged.getFilesToDelete());
        } else {
            assertEquals(
                    Set.of("Case-Only.txt"),
                    pathsOf(renamed.getFilesToTransfer()),
                    "a case-sensitive receiver needs the new spelling as a new file");
            assertEquals(
                    List.of("case-only.txt"),
                    renamed.getFilesToDelete(),
                    "the old spelling is obsolete on a case-sensitive receiver");
            assertTrue(
                    renamed.getRenames().isEmpty(),
                    "case-only pairs are deliberately not FILE_RENAME moves");
            awaitFileContent(receiver.workspace(), "Case-Only.txt", original);
            awaitAbsent(receiver.workspace(), "case-only.txt");
            awaitSyncIdle();

            SyncPreviewPlan converged = sender.manager().previewSync();
            assertTrue(
                    converged.getFilesToTransfer().isEmpty(),
                    "the rename must converge: " + converged.getFilesToTransfer());
            assertTrue(
                    converged.getFilesToDelete().isEmpty(),
                    "no leftover delete: " + converged.getFilesToDelete());
        }
    }

    /**
     * Swap {@code a.txt <-> b.txt} and chain {@code chain-a -> chain-b -> chain-c} on the sender.
     * The two swapped paths both exist on the receiver, so they must be written as transfers
     * without any delete; the chain's old path is deleted only after its two new versions are
     * transferred, and every final byte must match the sender's post-operation tree.
     */
    @Test
    @Timeout(240)
    void swapAndChainedRenamesConvergeWithoutClobberingReceiverCopies() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setStrictSyncMode(true);

        byte[] contentA = "original content A\n".getBytes(StandardCharsets.UTF_8);
        byte[] contentB = "original content B\n".getBytes(StandardCharsets.UTF_8);
        byte[] chainP = "chain P was at chain-a\n".getBytes(StandardCharsets.UTF_8);
        byte[] chainQ = "chain Q was at chain-b\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "a.txt", contentA);
        writeFile(sender.workspace(), "b.txt", contentB);
        writeFile(sender.workspace(), "chain-a.txt", chainP);
        writeFile(sender.workspace(), "chain-b.txt", chainQ);
        // A swap through rename preserves timestamps, so give each file a distinct mtime well
        // outside the filesystem granularity: a recycled path with the old file's size and mtime
        // would be indistinguishable to the manifest cache and skipped as unchanged.
        long baseTime = System.currentTimeMillis() - 120_000;
        assertTrue(new File(sender.workspace(), "a.txt").setLastModified(baseTime));
        assertTrue(new File(sender.workspace(), "b.txt").setLastModified(baseTime - 20_000));
        assertTrue(new File(sender.workspace(), "chain-a.txt").setLastModified(baseTime - 40_000));
        assertTrue(new File(sender.workspace(), "chain-b.txt").setLastModified(baseTime - 60_000));
        sender.sync();
        awaitFileContent(receiver.workspace(), "a.txt", contentA);
        awaitFileContent(receiver.workspace(), "b.txt", contentB);
        awaitFileContent(receiver.workspace(), "chain-a.txt", chainP);
        awaitFileContent(receiver.workspace(), "chain-b.txt", chainQ);
        awaitSyncIdle();

        // Swap a.txt and b.txt through a temp name.
        File a = new File(sender.workspace(), "a.txt");
        File b = new File(sender.workspace(), "b.txt");
        File temp = new File(sender.workspace(), ".swap-" + System.nanoTime() + ".tmp");
        assertTrue(a.renameTo(temp), "a -> temp must succeed");
        assertTrue(b.renameTo(a), "b -> a must succeed");
        assertTrue(temp.renameTo(b), "temp -> b must succeed");

        SyncPreviewPlan swapPlan = sender.sync();
        assertTrue(
                swapPlan.getRenames().isEmpty(),
                "a swap is two existing-path transfers, not a rename: " + swapPlan.getRenames());
        assertEquals(
                Set.of("a.txt", "b.txt"),
                pathsOf(swapPlan.getFilesToTransfer()),
                "both swapped paths must transfer");
        assertTrue(
                swapPlan.getFilesToDelete().isEmpty(),
                "nothing is deleted in a swap: " + swapPlan.getFilesToDelete());
        awaitFileContent(receiver.workspace(), "a.txt", contentB);
        awaitFileContent(receiver.workspace(), "b.txt", contentA);
        awaitSyncIdle();

        // Chained rename: chain-a -> chain-b, chain-b -> chain-c (executed b->c first so neither
        // move overwrites the other on the sender).
        File chainA = new File(sender.workspace(), "chain-a.txt");
        File chainB = new File(sender.workspace(), "chain-b.txt");
        File chainC = new File(sender.workspace(), "chain-c.txt");
        assertTrue(chainB.renameTo(chainC), "chain-b -> chain-c must succeed");
        assertTrue(chainA.renameTo(chainB), "chain-a -> chain-b must succeed");

        SyncPreviewPlan chainPlan = sender.sync();
        assertTrue(
                chainPlan.getRenames().isEmpty(),
                "an overlapping chain cannot be paired as disjoint renames: "
                        + chainPlan.getRenames());
        assertEquals(
                Set.of("chain-b.txt", "chain-c.txt"),
                pathsOf(chainPlan.getFilesToTransfer()),
                "both chain targets must transfer");
        assertEquals(
                List.of("chain-a.txt"),
                chainPlan.getFilesToDelete(),
                "only the vanished old head is deleted");
        awaitFileContent(receiver.workspace(), "chain-b.txt", chainP);
        awaitFileContent(receiver.workspace(), "chain-c.txt", chainQ);
        awaitAbsent(receiver.workspace(), "chain-a.txt");
        awaitFileContent(receiver.workspace(), "a.txt", contentB);
        awaitFileContent(receiver.workspace(), "b.txt", contentA);
        awaitSyncIdle();

        SyncPreviewPlan converged = sender.manager().previewSync();
        assertTrue(
                converged.getFilesToTransfer().isEmpty(),
                "swap/chain must converge: " + converged.getFilesToTransfer());
        assertTrue(
                converged.getFilesToDelete().isEmpty(),
                "no leftover deletes: " + converged.getFilesToDelete());
        assertFalse(new File(receiver.workspace(), "chain-a.txt").exists());
        assertArrayEquals(
                chainP, Files.readAllBytes(new File(receiver.workspace(), "chain-b.txt").toPath()));
    }

    /** Probes whether the folder treats two case variants as one file. */
    private static boolean isCaseInsensitive(File dir) {
        String probe = "case-probe-" + Long.toHexString(System.nanoTime());
        File lower = new File(dir, probe + ".tmp");
        try {
            Files.writeString(lower.toPath(), "probe");
            return new File(dir, (probe + ".tmp").toUpperCase(Locale.ROOT)).exists();
        } catch (IOException e) {
            throw new IllegalStateException("cannot probe case sensitivity of " + dir, e);
        } finally {
            try {
                Files.deleteIfExists(lower.toPath());
            } catch (IOException ignored) {
                // best-effort probe cleanup
            }
        }
    }

    private static Set<String> pathsOf(List<FileChangeDetector.FileInfo> files) {
        Set<String> paths = new HashSet<>();
        for (FileChangeDetector.FileInfo file : files) {
            paths.add(file.getPath());
        }
        return paths;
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
                () -> fileContentMatches(dir, relativePath, expected),
                AWAIT_MS);
    }

    private static boolean fileContentMatches(File dir, String relativePath, byte[] expected) {
        try {
            File file = new File(dir, relativePath);
            return file.isFile()
                    && file.length() == expected.length
                    && java.util.Arrays.equals(expected, Files.readAllBytes(file.toPath()));
        } catch (IOException e) {
            return false;
        }
    }

    private static void awaitAbsent(File dir, String relativePath) {
        await("file gone " + relativePath, () -> !new File(dir, relativePath).exists(), AWAIT_MS);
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
