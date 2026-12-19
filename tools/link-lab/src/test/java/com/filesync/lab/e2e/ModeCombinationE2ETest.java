package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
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
 * Mode combinations the single-mode suites leave open: Fast Mode together with the append/delta
 * fast paths and rename pairing (text files stay hashed, unhashed binaries fall back), Fast Mode's
 * conflict resolution of a large unhashed binary whose content fetch rides XMODEM, and strict-mode
 * RMDIR against a receiver directory holding .filesyncignore-protected local files - both when the
 * receiver manifest already marks the directory non-empty and when an ignored file races the
 * planned RMDIR.
 */
class ModeCombinationE2ETest {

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
        root = Files.createTempDirectory("link-lab-mode-combos").toFile();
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
     * Fast Mode + append/delta + renames. Text files stay hashed, so a text log still rides the
     * append fast path and a text file renamed on the sender is still paired as a rename. Binary
     * files have no MD5 in Fast Mode: an edited binary still transfers through the delta path
     * (verified by raw MD5), while a renamed binary cannot be hash-paired and falls back to the
     * strict-mode delete + full transfer of its new path.
     */
    @Test
    @Timeout(240)
    void fastModeCombinesWithAppendDeltaAndRenames() throws Exception {
        model.baud(2_000_000);
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setFastMode(true);
        receiver.manager().setFastMode(true);
        sender.manager().setStrictSyncMode(true);
        receiver.manager().setStrictSyncMode(true);

        long baseTime = System.currentTimeMillis() - 60_000;
        byte[] logBase =
                textLines(1200, "INFO  baseline log line %04d padding padding padding\n")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] blobBase = randomBytes(101, 64 * 1024);
        byte[] textRename =
                textLines(200, "rename me line %04d some stable textual content\n")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] binRename = randomBytes(102, 12 * 1024);
        writeFile(sender.workspace(), "log.txt", logBase);
        writeFile(sender.workspace(), "blob.bin", blobBase);
        writeFile(sender.workspace(), "rename-me.txt", textRename);
        writeFile(sender.workspace(), "raw-rename.bin", binRename);
        for (String path : List.of("log.txt", "blob.bin", "rename-me.txt", "raw-rename.bin")) {
            assertTrue(
                    new File(sender.workspace(), path).setLastModified(baseTime),
                    "the baseline timestamp must be set on " + path);
        }

        sender.sync();
        awaitFileContent(receiver.workspace(), "log.txt", logBase);
        awaitFileContent(receiver.workspace(), "blob.bin", blobBase);
        awaitFileContent(receiver.workspace(), "rename-me.txt", textRename);
        awaitFileContent(receiver.workspace(), "raw-rename.bin", binRename);
        awaitSyncIdle();

        // (1) append-only text log; (2) mid-file binary edit.
        byte[] logTail =
                textLines(600, "INFO  appended line %04d trailing padding padding\n")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] logGrown = concat(logBase, logTail);
        writeFile(sender.workspace(), "log.txt", logGrown);
        assertTrue(new File(sender.workspace(), "log.txt").setLastModified(baseTime + 30_000));

        byte[] blobEdited = blobBase.clone();
        byte[] patch = randomBytes(103, 8 * 1024);
        System.arraycopy(patch, 0, blobEdited, 20_000, patch.length);
        writeFile(sender.workspace(), "blob.bin", blobEdited);
        assertTrue(new File(sender.workspace(), "blob.bin").setLastModified(baseTime + 30_000));

        // (3) renames: the hashed text pairs, the unhashed binary cannot.
        assertTrue(
                new File(sender.workspace(), "rename-me.txt")
                        .renameTo(new File(sender.workspace(), "renamed-text.txt")),
                "the text rename must succeed");
        assertTrue(
                new File(sender.workspace(), "raw-rename.bin")
                        .renameTo(new File(sender.workspace(), "renamed-bin.bin")),
                "the binary rename must succeed");
        assertTrue(
                new File(sender.workspace(), "renamed-text.txt").setLastModified(baseTime),
                "the renamed text mtime must stay deterministic");
        assertTrue(
                new File(sender.workspace(), "renamed-bin.bin").setLastModified(baseTime),
                "the renamed binary mtime must stay deterministic");

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(
                plan.getConflicts().isEmpty(),
                "fast-mode edits must not conflict: " + plan.getConflicts());
        assertTrue(
                plan.getAppendResumablePaths().contains("log.txt"),
                "text stays hashed in fast mode, so the append shape is recognised: "
                        + plan.getAppendResumablePaths());
        assertTrue(
                plan.getDeltaCandidatePaths().contains("blob.bin"),
                "the edited binary stays a delta candidate: " + plan.getDeltaCandidatePaths());
        assertEquals(
                1,
                plan.getRenames().size(),
                "only the hashed text rename can be paired: " + plan.getRenames());
        assertEquals("rename-me.txt", plan.getRenames().get(0).getFromPath());
        assertEquals("renamed-text.txt", plan.getRenames().get(0).getToPath());
        assertTrue(
                plan.getFilesToDelete().contains("raw-rename.bin"),
                "the unhashed binary rename falls back to delete + transfer: "
                        + plan.getFilesToDelete());
        assertTrue(
                pathsOf(plan.getFilesToTransfer()).contains("renamed-bin.bin"),
                "the renamed binary must be transferred as a new path: "
                        + pathsOf(plan.getFilesToTransfer()));

        sender.manager().initiateSync(plan);
        awaitFileContent(receiver.workspace(), "log.txt", logGrown);
        awaitFileContent(receiver.workspace(), "blob.bin", blobEdited);
        awaitFileContent(receiver.workspace(), "renamed-text.txt", textRename);
        awaitFileContent(receiver.workspace(), "renamed-bin.bin", binRename);
        await(
                "the old paths are removed on the receiver",
                () ->
                        !receiver.workspaceHas("rename-me.txt")
                                && !receiver.workspaceHas("raw-rename.bin"),
                AWAIT_MS);
        awaitSyncIdle();

        List<String> log = sender.logLines();
        assertTrue(
                log.stream()
                        .anyMatch(l -> l.contains("Append-only syncing") && l.contains("log.txt")),
                "the append fast path must carry the text log: " + log);
        assertTrue(
                log.stream().anyMatch(l -> l.contains("Delta syncing") && l.contains("blob.bin")),
                "the delta path must carry the edited binary: " + log);
        assertTrue(
                log.stream().anyMatch(l -> l.contains("Renamed rename-me.txt -> renamed-text.txt")),
                "the text rename must execute as a move: " + log);
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "no staging residue may remain: " + stagingFiles(receiver.workspace()));
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    /**
     * Fast Mode + a large unhashed binary conflict. Both sides rewrote the binary and the receiver
     * copy is newer, so timestamps raise a binary conflict whose manifest entries carry no MD5.
     * Fetching the remote version crosses the XMODEM threshold; choosing KEEP_REMOTE adopts the
     * receiver's bytes locally and leaves both sides agreeing on the next preview.
     */
    @Test
    @Timeout(240)
    void fastModeLargeUnhashedBinaryConflictFetchesAndAdoptsTheRemoteVersion() throws Exception {
        model.baud(2_000_000);
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setFastMode(true);
        receiver.manager().setFastMode(true);
        long baseTime = System.currentTimeMillis() - 120_000;
        byte[] base = randomBytes(111, 120_000);
        writeFile(sender.workspace(), "big-conflict.bin", base);
        assertTrue(new File(sender.workspace(), "big-conflict.bin").setLastModified(baseTime));
        sender.sync();
        awaitFileContent(receiver.workspace(), "big-conflict.bin", base);
        awaitSyncIdle();

        byte[] senderEdit = randomBytes(112, 120_000);
        byte[] receiverEdit = randomBytes(113, 120_000);
        writeFile(sender.workspace(), "big-conflict.bin", senderEdit);
        assertTrue(
                new File(sender.workspace(), "big-conflict.bin")
                        .setLastModified(baseTime + 20_000));
        writeFile(receiver.workspace(), "big-conflict.bin", receiverEdit);
        assertTrue(
                new File(receiver.workspace(), "big-conflict.bin")
                        .setLastModified(baseTime + 60_000));

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertEquals(
                List.of("big-conflict.bin"),
                plan.getConflicts().stream()
                        .map(ConflictInfo::getPath)
                        .sorted()
                        .collect(Collectors.toList()),
                "a receiver-newer fast-mode binary edit must conflict: " + plan.getConflicts());
        ConflictInfo conflict = plan.getConflicts().get(0);
        assertTrue(conflict.isBinary(), "a .bin conflict follows the binary flow");
        assertNull(conflict.getLocalInfo().getMd5(), "fast mode leaves the local binary unhashed");
        assertNull(
                conflict.getRemoteInfo().getMd5(), "fast mode leaves the remote binary unhashed");
        assertFalse(
                plan.getDeltaCandidatePaths().contains("big-conflict.bin"),
                "a conflict must not ride the delta path");

        byte[] remote = sender.fetchContent("big-conflict.bin");
        assertNotNull(remote, "the large conflict content fetch must return the receiver's bytes");
        assertArrayEquals(receiverEdit, remote, "the fetch must return the receiver's version");
        assertTrue(
                receiver.logLines().stream()
                        .anyMatch(
                                l ->
                                        l.contains("Sending large file via XMODEM")
                                                && l.contains("big-conflict.bin")),
                "an incompressible 120 kB fetch must ride XMODEM: " + receiver.logLines());

        conflict.setRemoteContent(remote);
        conflict.setResolution(ConflictInfo.Resolution.KEEP_REMOTE);
        sender.manager().initiateSync(plan);
        await(
                "the sender adopts the receiver's version locally",
                () -> fileMatches(sender.workspace(), "big-conflict.bin", receiverEdit),
                AWAIT_MS);
        awaitSyncIdle();
        assertArrayEquals(
                receiverEdit,
                readFile(receiver.workspace(), "big-conflict.bin"),
                "the receiver's copy must stay untouched by KEEP_REMOTE");
        SyncPreviewPlan after = sender.manager().previewSync();
        assertTrue(
                after.getConflicts().isEmpty(),
                "both sides agree after the adoption: " + after.getConflicts());
        assertTrue(
                after.getFilesToTransfer().isEmpty(),
                "nothing may transfer after the adoption: " + after.getFilesToTransfer());
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    /**
     * Strict mode + receiver-side .filesyncignore protecting non-empty directories. The receiver
     * manifest hides ignored local files and does not report their parent directories as empty, so
     * the sender never schedules them for RMDIR (and never deletes the ignored files). A genuinely
     * empty directory is removed, while a second directory that receives an ignored local file
     * after the receiver manifest was taken but before its planned RMDIR executes must be refused
     * by the receiver's non-empty guard.
     */
    @Test
    @Timeout(240)
    void strictModeRmdirLeavesReceiverIgnoredNonEmptyDirectoriesIntact() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setStrictSyncMode(true);
        receiver.manager().setStrictSyncMode(true);
        writeFile(sender.workspace(), "keep/keep.txt", "kept\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(new File(sender.workspace(), "will-be-removed").mkdirs());
        assertTrue(new File(sender.workspace(), "raced-dir").mkdirs());

        writeFile(
                receiver.workspace(),
                ".filesyncignore",
                "protected/local.db\nprotected-tree/cache/\nraced-dir/secret.tmp\n"
                        .getBytes(StandardCharsets.UTF_8));
        byte[] localDb = "receiver local db".getBytes(StandardCharsets.UTF_8);
        byte[] cacheBin = "receiver cache".getBytes(StandardCharsets.UTF_8);
        writeFile(receiver.workspace(), "protected/local.db", localDb);
        writeFile(receiver.workspace(), "protected-tree/cache/data.bin", cacheBin);

        SyncPreviewPlan first = sender.manager().previewSync();
        assertEquals(
                Set.of("keep/keep.txt"),
                pathsOf(first.getFilesToTransfer()),
                "only the sender's managed file may transfer");
        assertTrue(
                first.getEmptyDirectoriesToCreate()
                        .containsAll(List.of("will-be-removed", "raced-dir")),
                "the sender's empty directories must be created: "
                        + first.getEmptyDirectoriesToCreate());
        assertTrue(
                first.getFilesToDelete().isEmpty(),
                "receiver-ignored files are not deletion candidates: " + first.getFilesToDelete());
        sender.manager().initiateSync(first);
        awaitFileContent(
                receiver.workspace(), "keep/keep.txt", "kept\n".getBytes(StandardCharsets.UTF_8));
        await(
                "the receiver created both empty directories",
                () ->
                        new File(receiver.workspace(), "will-be-removed").isDirectory()
                                && new File(receiver.workspace(), "raced-dir").isDirectory(),
                AWAIT_MS);
        awaitSyncIdle();

        deleteRecursively(new File(sender.workspace(), "will-be-removed"));
        deleteRecursively(new File(sender.workspace(), "raced-dir"));
        writeFile(
                sender.workspace(), "keep/second.txt", "second\n".getBytes(StandardCharsets.UTF_8));

        SyncPreviewPlan second = sender.manager().previewSync();
        assertTrue(
                second.getConflicts().isEmpty(),
                "no conflicts expected in the strict sync plan: " + second.getConflicts());
        assertTrue(
                second.getEmptyDirectoriesToDelete()
                        .containsAll(List.of("will-be-removed", "raced-dir")),
                "the receiver's genuinely empty directories are scheduled for RMDIR: "
                        + second.getEmptyDirectoriesToDelete());
        assertFalse(
                second.getEmptyDirectoriesToDelete().contains("protected"),
                "a directory holding a receiver-ignored file must not be scheduled: "
                        + second.getEmptyDirectoriesToDelete());
        assertFalse(
                second.getEmptyDirectoriesToDelete().contains("protected-tree"),
                "a directory holding a receiver-ignored subtree must not be scheduled: "
                        + second.getEmptyDirectoriesToDelete());
        assertTrue(
                second.getFilesToDelete().isEmpty(),
                "receiver-ignored files must never be deletion candidates: "
                        + second.getFilesToDelete());
        assertEquals(
                Set.of("keep/second.txt"),
                pathsOf(second.getFilesToTransfer()),
                "only the new sender file is planned for transfer");

        // Race the planned RMDIR: an ignored local file appears in raced-dir after the receiver's
        // manifest was taken but before the sender's RMDIR command reaches the receiver.
        byte[] racedSecret = "raced local secret".getBytes(StandardCharsets.UTF_8);
        writeFile(receiver.workspace(), "raced-dir/secret.tmp", racedSecret);
        sender.manager().initiateSync(second);
        await(
                "the empty directory is removed",
                () -> !new File(receiver.workspace(), "will-be-removed").exists(),
                AWAIT_MS);
        awaitFileContent(
                receiver.workspace(),
                "keep/second.txt",
                "second\n".getBytes(StandardCharsets.UTF_8));
        awaitSyncIdle();

        assertTrue(
                new File(receiver.workspace(), "raced-dir").isDirectory(),
                "RMDIR must not delete a directory that became non-empty");
        assertArrayEquals(
                racedSecret,
                readFile(receiver.workspace(), "raced-dir/secret.tmp"),
                "the ignored file inside the raced directory must survive");
        assertArrayEquals(
                localDb,
                readFile(receiver.workspace(), "protected/local.db"),
                "the .filesyncignore-protected file must survive strict mode");
        assertArrayEquals(
                cacheBin,
                readFile(receiver.workspace(), "protected-tree/cache/data.bin"),
                "the .filesyncignore-protected subtree must survive strict mode");
        assertTrue(
                receiver.logLines().stream()
                        .anyMatch(l -> l.contains("Skipping non-empty directory: raced-dir")),
                "the receiver must log the refused RMDIR: " + receiver.logLines());
        assertTrue(
                receiver.logLines().stream()
                        .noneMatch(l -> l.contains("Deleting directory: raced-dir")),
                "the non-empty directory must not be deleted: " + receiver.logLines());

        SyncPreviewPlan third = sender.manager().previewSync();
        assertTrue(
                third.getEmptyDirectoriesToDelete().isEmpty(),
                "no protected directory may be scheduled again: "
                        + third.getEmptyDirectoriesToDelete());
        assertTrue(
                third.getFilesToTransfer().isEmpty(),
                "nothing is left to transfer: " + pathsOf(third.getFilesToTransfer()));
        assertTrue(
                third.getFilesToDelete().isEmpty(),
                "nothing is left to delete: " + third.getFilesToDelete());
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up");
    }

    // ------------------------------------------------------------------------------ helpers

    private static Set<String> pathsOf(List<FileChangeDetector.FileInfo> files) {
        return files.stream().map(FileChangeDetector.FileInfo::getPath).collect(Collectors.toSet());
    }

    private static String textLines(int lines, String format) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append(String.format(format, i));
        }
        return sb.toString();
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

    private static byte[] readFile(File dir, String relativePath) throws IOException {
        return Files.readAllBytes(new File(dir, relativePath).toPath());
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
