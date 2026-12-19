package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Fast Mode - the production default - end to end. {@code RemotePeer} mirrors the production wiring
 * by copying {@code SettingsManager.fastMode} into each manager, so every link-lab e2e test runs in
 * fast mode unless it explicitly opts out with {@code setFastMode(false)} for hash-verified binary
 * detection.
 *
 * <p>What fast mode changes on the wire: manifests leave binary and unknown-extension files
 * unhashed (size + lastModified only) while text files are still hashed with line-ending
 * normalization, so text conflicts keep full base arbitration and binary arbitration falls back to
 * timestamps.
 */
class FastModeSyncTest {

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
        root = Files.createTempDirectory("link-lab-fast-mode").toFile();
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
     * Fast mode leaves binaries unhashed and arbitrates them by timestamp, while text files stay
     * hashed and keep base arbitration. The test walks all four outcomes through real previews and
     * syncs: the manifest shape itself, a sender-only binary edit (silent transfer), a
     * receiver-newer binary edit (timestamp conflict), and both text directions (hash-based).
     */
    @Test
    @Timeout(180)
    void fastModeLeavesBinariesUnhashedAndArbitratesThemByTimestamp() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setFastMode(true);
        receiver.manager().setFastMode(true);

        long base = System.currentTimeMillis();
        byte[] notes = "fast mode notes\n".getBytes(StandardCharsets.UTF_8);
        byte[] bin1 = randomBytes(1, 64 * 1024);
        writeFile(sender.workspace(), "notes.txt", notes);
        writeFile(sender.workspace(), "data.bin", bin1);
        assertTrue(
                new File(sender.workspace(), "data.bin").setLastModified(base - 10_000),
                "the binary's baseline timestamp must be set");

        // The fast-mode scan itself: text files carry a hash, binaries do not.
        FileChangeDetector.FileManifest fastManifest =
                FileChangeDetector.generateManifest(sender.workspace(), false, true);
        assertNotNull(
                fastManifest.getFiles().get("notes.txt").getMd5(),
                "text files stay hashed in fast mode");
        assertNull(
                fastManifest.getFiles().get("data.bin").getMd5(),
                "binaries carry no hash in fast mode");

        sender.sync();
        awaitFileContent(receiver.workspace(), "data.bin", bin1);
        awaitFileContent(receiver.workspace(), "notes.txt", notes);
        awaitSyncIdle();

        // (1) Sender-only binary edit, stamped newer than the receiver's copy: with no hashes the
        // timestamps decide, and only the sender moved -> silent transfer, no conflict.
        byte[] bin2 = randomBytes(2, 64 * 1024);
        writeFile(sender.workspace(), "data.bin", bin2);
        assertTrue(new File(sender.workspace(), "data.bin").setLastModified(base));
        SyncPreviewPlan senderEdit = sender.manager().previewSync();
        assertEquals(Set.of("data.bin"), pathsOf(senderEdit.getFilesToTransfer()));
        assertTrue(
                senderEdit.getConflicts().isEmpty(),
                "a sender-newer binary is a plain transfer in fast mode: "
                        + senderEdit.getConflicts());
        sender.manager().initiateSync(senderEdit);
        awaitFileContent(receiver.workspace(), "data.bin", bin2);
        awaitSyncIdle();

        // (2) Receiver-only binary edit, stamped newer than the sender's copy: timestamp
        // arbitration reads the receiver as diverged -> conflict.
        byte[] bin3 = randomBytes(3, 64 * 1024);
        writeFile(receiver.workspace(), "data.bin", bin3);
        assertTrue(
                new File(receiver.workspace(), "data.bin").setLastModified(base + 30_000),
                "the receiver edit must be stamped newer");
        SyncPreviewPlan receiverEdit = sender.manager().previewSync();
        assertEquals(
                List.of("data.bin"),
                conflictPaths(receiverEdit),
                "a receiver-newer binary edit must surface as a conflict in fast mode");
        // Unresolved conflicts transfer the sender's version (local wins), so the two copies agree
        // again after the session.
        sender.manager().initiateSync(receiverEdit);
        awaitFileContent(receiver.workspace(), "data.bin", bin2);
        awaitSyncIdle();

        // (3) Text still rides the hashed path: a sender-only edit transfers silently (the first
        // sync recorded a base), and a receiver-only edit conflicts even when the receiver's copy
        // is timestamped older than the sender's.
        byte[] notesEdited =
                "fast mode notes\nsender added a line\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "notes.txt", notesEdited);
        SyncPreviewPlan textSenderEdit = sender.manager().previewSync();
        assertEquals(Set.of("notes.txt"), pathsOf(textSenderEdit.getFilesToTransfer()));
        assertTrue(
                textSenderEdit.getConflicts().isEmpty(),
                "a sender-only text edit is a plain transfer: " + textSenderEdit.getConflicts());
        sender.manager().initiateSync(textSenderEdit);
        awaitFileContent(receiver.workspace(), "notes.txt", notesEdited);
        awaitSyncIdle();

        byte[] notesReceiverEdit =
                "fast mode notes\nreceiver rewrote it entirely\n".getBytes(StandardCharsets.UTF_8);
        writeFile(receiver.workspace(), "notes.txt", notesReceiverEdit);
        assertTrue(
                new File(receiver.workspace(), "notes.txt").setLastModified(base - 100_000),
                "the receiver's text edit is deliberately stamped older than the sender's copy");
        SyncPreviewPlan textReceiverEdit = sender.manager().previewSync();
        assertEquals(
                List.of("notes.txt"),
                conflictPaths(textReceiverEdit),
                "text stays hash-arbitrated in fast mode: an older timestamp must not hide the"
                        + " divergence");
        ConflictInfo conflict = textReceiverEdit.getConflicts().get(0);
        assertArrayEquals(
                notesReceiverEdit,
                sender.fetchContent("notes.txt"),
                "the conflict content fetch returns the receiver's bytes");
        assertFalse(conflict.isBinary(), "a .txt conflict follows the text (merge) flow");
        assertArrayEquals(
                notesEdited,
                Files.readAllBytes(new File(sender.workspace(), "notes.txt").toPath()),
                "the sender's copy is untouched by the preview");
    }

    /**
     * The production default path: neither peer calls {@code setFastMode(true)}. {@code RemotePeer}
     * must copy {@code SettingsManager.fastMode} (default true) into its manager, and a default
     * sync must apply the fast-mode quick check on the wire - a binary whose size and timestamp
     * match the receiver's copy is skipped even when its bytes differ.
     */
    @Test
    @Timeout(180)
    void remotePeerMirrorsTheSettingsFastModeDefault() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        assertTrue(
                new SettingsManager(true).isFastMode(),
                "fast mode must stay the production default");
        assertTrue(
                sender.manager().isFastMode(),
                "RemotePeer must copy SettingsManager.fastMode into the manager");
        assertTrue(
                receiver.manager().isFastMode(),
                "RemotePeer must copy SettingsManager.fastMode into the manager");

        long sharedTimestamp = 1_700_000_000_000L;
        byte[] senderBin = randomBytes(11, 4096);
        byte[] receiverBin = randomBytes(12, 4096);
        writeFile(sender.workspace(), "same-meta.bin", senderBin);
        writeFile(receiver.workspace(), "same-meta.bin", receiverBin);
        assertTrue(
                new File(sender.workspace(), "same-meta.bin").setLastModified(sharedTimestamp),
                "the sender binary's baseline timestamp must be set");
        assertTrue(
                new File(receiver.workspace(), "same-meta.bin").setLastModified(sharedTimestamp),
                "the receiver binary's baseline timestamp must be set");
        byte[] marker = "default fast mode marker\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "marker.txt", marker);

        SyncPreviewPlan plan = sender.sync();
        assertTrue(
                plan.getConflicts().isEmpty(),
                "a same-metadata binary must not conflict in the default fast mode: "
                        + plan.getConflicts());
        assertFalse(
                pathsOf(plan.getFilesToTransfer()).contains("same-meta.bin"),
                "the default fast mode must skip the same-size, same-timestamp binary: "
                        + pathsOf(plan.getFilesToTransfer()));
        awaitFileContent(receiver.workspace(), "marker.txt", marker);
        awaitSyncIdle();
        assertArrayEquals(
                receiverBin,
                Files.readAllBytes(new File(receiver.workspace(), "same-meta.bin").toPath()),
                "the default fast mode must leave the receiver's same-metadata binary untouched");
    }

    // ------------------------------------------------------------------------------ helpers

    private static Set<String> pathsOf(List<FileChangeDetector.FileInfo> files) {
        return files.stream().map(FileChangeDetector.FileInfo::getPath).collect(Collectors.toSet());
    }

    private static List<String> conflictPaths(SyncPreviewPlan plan) {
        return plan.getConflicts().stream().map(ConflictInfo::getPath).sorted().toList();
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
