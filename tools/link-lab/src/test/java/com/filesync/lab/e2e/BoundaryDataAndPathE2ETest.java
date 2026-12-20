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
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Boundary data and special-character paths the other two-ended suites do not reach: zero-byte
 * files (initial empty files, empty-to-non-empty growth and non-empty truncation to zero) and
 * non-ASCII / special-character paths through the manifest, delta, rename, delete and drop paths.
 *
 * <p>The zero-byte cases deliberately include both small files (which ride the batch path
 * throughout) and files above the 8 KiB delta floor, where an empty receiver copy could otherwise
 * be mistaken for a resumable append base or a delta candidate when truncated to zero.
 */
class BoundaryDataAndPathE2ETest {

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
        root = Files.createTempDirectory("link-lab-boundary-paths").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        // The special-path lifecycle edits a same-size binary right after the baseline sync and
        // expects hash-verified delta detection; fast mode's modify window would skip it.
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

    /**
     * Zero-byte files must sync as ordinary content in all three shapes: created empty, grown from
     * empty to non-empty (small batch and large append-eligible), and truncated from non-empty to
     * zero (where both the delta and append paths must stay out of the way).
     */
    @Test
    @Timeout(240)
    void zeroByteFilesSyncAndTransitionsConvergeWithoutBrokenDeltaOrAppend() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] shrinkSmall = "non-empty before truncation\n".getBytes(StandardCharsets.UTF_8);
        byte[] shrinkLarge = randomBytes(12_000, 11);
        writeFile(sender.workspace(), "empty-root.txt", new byte[0]);
        writeFile(sender.workspace(), "nested/empty.bin", new byte[0]);
        writeFile(sender.workspace(), "grow-small.txt", new byte[0]);
        writeFile(sender.workspace(), "grow-large.bin", new byte[0]);
        writeFile(sender.workspace(), "shrink-small.txt", shrinkSmall);
        writeFile(sender.workspace(), "shrink-large.bin", shrinkLarge);

        SyncPreviewPlan first = sender.sync();
        assertTrue(first.getConflicts().isEmpty(), "new empty files must not conflict");
        assertEquals(
                Set.of(
                        "empty-root.txt",
                        "nested/empty.bin",
                        "grow-small.txt",
                        "grow-large.bin",
                        "shrink-small.txt",
                        "shrink-large.bin"),
                pathsOf(first.getFilesToTransfer()),
                "every file including the zero-byte ones must be in the first transfer");
        awaitFileContent(receiver.workspace(), "empty-root.txt", new byte[0]);
        awaitFileContent(receiver.workspace(), "nested/empty.bin", new byte[0]);
        awaitFileContent(receiver.workspace(), "grow-small.txt", new byte[0]);
        awaitFileContent(receiver.workspace(), "grow-large.bin", new byte[0]);
        awaitFileContent(receiver.workspace(), "shrink-small.txt", shrinkSmall);
        awaitFileContent(receiver.workspace(), "shrink-large.bin", shrinkLarge);
        awaitSyncIdle();
        assertTrue(new File(receiver.workspace(), "empty-root.txt").isFile());
        assertEquals(0, new File(receiver.workspace(), "empty-root.txt").length());
        assertEquals(0, new File(receiver.workspace(), "nested/empty.bin").length());

        // Empty -> non-empty: one below the delta floor and one large enough to enter the
        // delta/append candidate set with an empty receiver base.
        byte[] grownSmall = "now has bytes\n".getBytes(StandardCharsets.UTF_8);
        byte[] grownLarge = randomBytes(16_000, 12);
        writeFile(sender.workspace(), "grow-small.txt", grownSmall);
        writeFile(sender.workspace(), "grow-large.bin", grownLarge);
        SyncPreviewPlan second = sender.sync();
        assertTrue(second.getConflicts().isEmpty(), "sender-only growth must not conflict");
        Set<String> growing = pathsOf(second.getFilesToTransfer());
        assertTrue(growing.contains("grow-small.txt"), "small growth missing: " + growing);
        assertTrue(growing.contains("grow-large.bin"), "large growth missing: " + growing);
        awaitFileContent(receiver.workspace(), "grow-small.txt", grownSmall);
        awaitFileContent(receiver.workspace(), "grow-large.bin", grownLarge);
        awaitSyncIdle();

        // Non-empty -> zero. The truncated large file must not be selected as a delta candidate
        // (its sender size is zero) or treated as an append (the sender shrank).
        writeFile(sender.workspace(), "shrink-small.txt", new byte[0]);
        writeFile(sender.workspace(), "shrink-large.bin", new byte[0]);
        SyncPreviewPlan third = sender.sync();
        assertTrue(third.getConflicts().isEmpty(), "sender-only truncation must not conflict");
        assertFalse(
                third.getDeltaCandidatePaths().contains("shrink-large.bin"),
                "a zero-byte sender file must not be a delta candidate");
        assertFalse(
                third.getAppendResumablePaths().contains("shrink-large.bin"),
                "a shrunk file must not be misread as an append");
        awaitFileContent(receiver.workspace(), "shrink-small.txt", new byte[0]);
        awaitFileContent(receiver.workspace(), "shrink-large.bin", new byte[0]);
        assertEquals(0, new File(receiver.workspace(), "shrink-small.txt").length());
        assertEquals(0, new File(receiver.workspace(), "shrink-large.bin").length());
        awaitSyncIdle();

        SyncPreviewPlan converged = sender.manager().previewSync();
        assertTrue(
                converged.getFilesToTransfer().isEmpty(),
                "the empty-file transitions must converge: " + converged.getFilesToTransfer());
        assertTrue(converged.getConflicts().isEmpty(), "converged state must have no conflicts");
    }

    /**
     * Chinese names, spaces, parentheses and percent signs must survive the manifest round trip, a
     * compressed delta edit, a rename move and a strict-mode deletion; the drop path must also
     * preserve them when saving the file into Downloads.
     */
    @Test
    @Timeout(240)
    void unicodeAndSpecialCharacterPathsCrossManifestDeltaRenameDeleteAndDrop() throws Exception {
        String token = Long.toHexString(System.nanoTime());
        exerciseSpecialPathLifecycle(
                "资料 目录",
                "报告 (终版) 100% " + token + ".bin",
                "归档 目录",
                "报告 (终版) 100% 已归档 " + token + ".bin",
                "投递 (测试) 100% " + token + ".bin",
                "投递 (测试) 100% " + token + ".bin");
    }

    /**
     * The pipe character is legal on POSIX filesystems but not Windows; on filesystems that can
     * create it, verify it through every sync path. The drop file name is sanitized by the
     * receiver's existing rule replacing {@code |} with {@code _}.
     */
    @Test
    @Timeout(240)
    void pipeCharacterPathsCrossManifestDeltaRenameDeleteAndDrop() throws Exception {
        Assumptions.assumeTrue(
                canCreatePipeName(root), "filesystem does not allow '|' in file names");
        String token = Long.toHexString(System.nanoTime());
        exerciseSpecialPathLifecycle(
                "符号 | 目录",
                "管道 | 文件 50% " + token + ".bin",
                "符号 | 归档",
                "管道 | 已归档 50% " + token + ".bin",
                "投递 | 管道 50% " + token + ".bin",
                "投递 _ 管道 50% " + token + ".bin");
    }

    /**
     * Control characters (CR and LF) are legal POSIX file-name bytes and must survive every
     * command-framed parameter - delete, delta, rename and drop - without the reader's CR stripping
     * or line splitting mutating the path. The drop name is sanitized by the sender's existing rule
     * collapsing whitespace runs (CR/LF included) to a single space. On filesystems that reject
     * such names (Windows) the test is skipped, like the pipe case.
     */
    @Test
    @Timeout(240)
    void controlCharacterPathsCrossManifestDeltaRenameDeleteAndDrop() throws Exception {
        Assumptions.assumeTrue(
                canCreateControlCharacterName(root),
                "filesystem does not allow CR/LF in file names");
        exerciseSpecialPathLifecycle(
                "目录\r回车",
                "文件\n换行 50%.bin",
                "归档 ]] [[SYNC 目录",
                "已归档\r\n混合 ]] 名.bin",
                "投递\r控制\n符.bin",
                "投递 控制 符.bin");
    }

    private void exerciseSpecialPathLifecycle(
            String sourceDir,
            String sourceName,
            String renamedDir,
            String renamedName,
            String dropName,
            String expectedDropName)
            throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setStrictSyncMode(true);

        String sourcePath = sourceDir + "/" + sourceName;
        String renamedPath = renamedDir + "/" + renamedName;
        byte[] base = randomBytes(24_000, 21);
        writeFile(sender.workspace(), sourcePath, base);

        SyncPreviewPlan first = sender.sync();
        assertTrue(first.getConflicts().isEmpty(), "new special path must not conflict");
        assertTrue(
                pathsOf(first.getFilesToTransfer()).contains(sourcePath),
                "manifest must carry the special path: " + pathsOf(first.getFilesToTransfer()));
        awaitFileContent(receiver.workspace(), sourcePath, base);
        awaitSyncIdle();

        // Delta edit: replace 512 bytes in the middle of the large file. The path must round-trip
        // through DELTA_SIG_REQ / FILE_DELTA and still pick the compressed delta path.
        byte[] edited = base.clone();
        byte[] patch = randomBytes(512, 22);
        System.arraycopy(patch, 0, edited, 4096, patch.length);
        writeFile(sender.workspace(), sourcePath, edited);
        SyncPreviewPlan second = sender.sync();
        assertTrue(
                second.getDeltaCandidatePaths().contains(sourcePath),
                "the special path must be a delta candidate: " + second.getDeltaCandidatePaths());
        awaitFileContent(receiver.workspace(), sourcePath, edited);
        awaitSyncIdle();
        assertTrue(
                sender.logLines().stream()
                        .anyMatch(l -> l.contains("Delta syncing") && l.contains(sourcePath)),
                "the special path must travel as a delta, log was: " + sender.logLines());

        // Rename with the same content must pair into a FILE_RENAME move.
        File sourceFile = new File(sender.workspace(), sourcePath);
        File renamedFile = new File(sender.workspace(), renamedPath);
        assertTrue(
                renamedFile.getParentFile().mkdirs() || renamedFile.getParentFile().isDirectory(),
                "must create " + renamedFile.getParentFile());
        assertTrue(
                sourceFile.renameTo(renamedFile),
                "rename " + sourcePath + " -> " + renamedPath + " must succeed");
        SyncPreviewPlan third = sender.sync();
        assertEquals(1, third.getRenames().size(), "must pair the special-path rename");
        assertEquals(sourcePath, third.getRenames().get(0).getFromPath());
        assertEquals(renamedPath, third.getRenames().get(0).getToPath());
        assertTrue(
                third.getFilesToTransfer().isEmpty(),
                "rename must not retransfer: " + third.getFilesToTransfer());
        awaitAbsent(receiver.workspace(), sourcePath);
        awaitFileContent(receiver.workspace(), renamedPath, edited);
        awaitSyncIdle();

        // Strict-mode delete of the renamed path.
        assertTrue(Files.deleteIfExists(renamedFile.toPath()), "delete source for mirror sync");
        SyncPreviewPlan fourth = sender.sync();
        assertTrue(
                fourth.getFilesToDelete().contains(renamedPath),
                "the special path must be planned for deletion: " + fourth.getFilesToDelete());
        assertTrue(fourth.getFilesToTransfer().isEmpty());
        awaitAbsent(receiver.workspace(), renamedPath);
        awaitSyncIdle();

        File dropDir = new File(root, "drop-source-" + System.nanoTime());
        File dropFile = new File(dropDir, dropName);
        byte[] dropPayload = randomBytes(3_500, 23);
        assertTrue(dropDir.mkdirs(), "must create drop source dir");
        Files.write(dropFile.toPath(), dropPayload);
        int before = receiver.receivedFiles().size();
        sender.push(dropFile);
        await(
                "dropped special path saved",
                () -> receiver.receivedFiles().size() > before,
                AWAIT_MS);
        File saved = new File(receiver.receivedFiles().get(before));
        try {
            assertTrue(saved.isFile(), "drop must save a real file: " + saved);
            assertEquals(
                    expectedDropName,
                    saved.getName(),
                    "drop name must preserve the special characters (the receiver sanitizes only | )");
            assertArrayEquals(dropPayload, Files.readAllBytes(saved.toPath()));
        } finally {
            Files.deleteIfExists(saved.toPath());
        }
        await(
                "both ends transfer-idle after the drop",
                () -> !sender.manager().isTransferBusy() && !receiver.manager().isTransferBusy(),
                15_000);
    }

    private static boolean canCreatePipeName(File dir) {
        Path probe;
        try {
            probe = new File(dir, "pipe-|-" + System.nanoTime()).toPath();
        } catch (InvalidPathException e) {
            // Windows rejects '|' in the path syntax itself, before any filesystem call.
            return false;
        }
        try {
            Files.write(probe, new byte[] {1});
            return Files.isRegularFile(probe);
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            try {
                Files.deleteIfExists(probe);
            } catch (IOException | RuntimeException ignored) {
                // best-effort probe cleanup
            }
        }
    }

    private static boolean canCreateControlCharacterName(File dir) {
        Path probe;
        try {
            probe = new File(dir, "cr\rnl\n-" + System.nanoTime()).toPath();
        } catch (InvalidPathException e) {
            // Windows rejects control characters in the path syntax itself.
            return false;
        }
        try {
            Files.write(probe, new byte[] {1});
            return Files.isRegularFile(probe);
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            try {
                Files.deleteIfExists(probe);
            } catch (IOException | RuntimeException ignored) {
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
