package com.filesync.lab.e2e;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Sender-side preview-plan drift: the UI's preview and the moment the user confirms it are two
 * separate steps, and a file scheduled by the plan can be edited or deleted in between.
 *
 * <ul>
 *   <li>Edited after preview: the batch entry still announces the plan's md5 while the bytes read
 *       at send time are the new content. The receiver verifies every hashed entry before writing
 *       and refuses this one ({@code HASH_MISMATCH}), its end-of-session report withdraws the path
 *       from the sender's base, and the next sync retransfers the edit as a plain (non-conflict)
 *       transfer.
 *   <li>Deleted after preview: the batch header still schedules the vanished path, but building the
 *       batch hits the missing file ({@code FileNotFoundException} from the file read) before
 *       anything reaches the wire. The session ends with a {@code Sync failed} error naming the
 *       path, the receiver is left untouched, the link stays up, and a fresh preview/sync works.
 * </ul>
 *
 * <p>A {@code .txt} file is used deliberately: text files stay hashed even in the
 * production-default Fast Mode that {@code RemotePeer} mirrors, so the md5 verification path is
 * deterministic in both modes.
 */
class StalePreviewPlanE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;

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
        root = Files.createTempDirectory("link-lab-stale-plan").toFile();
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
    @Timeout(180)
    void editBetweenPreviewAndApplyIsRefusedByMd5AndRetransferredNextSync() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] planned = "planned content\nversion one\n".getBytes(UTF_8);
        byte[] edited =
                "edited after preview\nversion two, a little longer than planned\n".getBytes(UTF_8);
        writeFile(sender.workspace(), "drift.txt", planned);

        // The preview snapshots the manifest of this moment; the plan carries its md5.
        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(plan.getConflicts().isEmpty(), "a new text file must not conflict");
        assertEquals(List.of("drift.txt"), pathsOf(plan), "plan must schedule drift.txt");
        FileChangeDetector.FileInfo plannedInfo = plan.getLocalFileInfos().get("drift.txt");
        assertNotNull(plannedInfo, "plan must hold the preview-time local info");
        assertNotNull(
                plannedInfo.getMd5(),
                "text files stay hashed even in the production-default Fast Mode");
        assertEquals(planned.length, plannedInfo.getSize(), "plan must hold the preview-time size");

        // The user edits the file after previewing, before confirming the plan.
        writeFile(sender.workspace(), "drift.txt", edited);
        sender.manager().initiateSync(plan);

        await(
                "receiver rejects the stale-md5 batch entry and writes nothing",
                () ->
                        receiver.logLines().stream()
                                .anyMatch(
                                        l ->
                                                l.contains(
                                                        "Batch entry failed verification and"
                                                                + " was not written: drift.txt")),
                AWAIT_MS);
        await(
                "sender completes the session with one reported write failure",
                () ->
                        sender.logLines().stream()
                                        .anyMatch(
                                                l ->
                                                        l.contains(
                                                                "Receiver could not write 1 file(s);"
                                                                        + " they will be retransmitted"
                                                                        + " on the next sync"))
                                && sender.logLines().stream()
                                        .anyMatch(l -> l.contains("Sync completed successfully")),
                AWAIT_MS);
        awaitSyncIdle();

        assertFalse(
                new File(receiver.workspace(), "drift.txt").exists(),
                "content that fails md5 verification must never be written to the receiver");
        assertTrue(
                traceLines.stream()
                        .anyMatch(l -> l.contains("FRAME [[SYNC:WRITE_FAILURES:1:drift.txt]]")),
                "the receiver's end-of-session report must name drift.txt");

        // The failed path was withdrawn from the base, so the retry is a plain transfer.
        SyncPreviewPlan retry = sender.manager().previewSync();
        assertTrue(
                retry.getConflicts().isEmpty(),
                "the withdrawn write must not turn into a false conflict: " + retry.getConflicts());
        assertEquals(List.of("drift.txt"), pathsOf(retry), "retry must resend drift.txt");
        sender.manager().initiateSync(retry);

        await(
                "receiver gets the edited content on the retry",
                () -> fileContentMatches(receiver.workspace(), "drift.txt", edited),
                AWAIT_MS);
        await(
                "the retry session completes",
                () -> countOccurrences(sender.logLines(), "Sync completed successfully") >= 2,
                AWAIT_MS);
        awaitSyncIdle();

        SyncPreviewPlan converged = sender.manager().previewSync();
        assertTrue(
                converged.getFilesToTransfer().isEmpty(),
                "the retry must converge: " + pathsOf(converged));
        assertTrue(converged.getConflicts().isEmpty(), "converged state must have no conflicts");
    }

    @Test
    @Timeout(180)
    void deleteBetweenPreviewAndApplyFailsTheSyncWithoutTouchingReceiver() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();

        byte[] planned = "will vanish after preview\n".getBytes(UTF_8);
        writeFile(sender.workspace(), "vanished.txt", planned);

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(plan.getConflicts().isEmpty(), "a new text file must not conflict");
        assertEquals(List.of("vanished.txt"), pathsOf(plan), "plan must schedule vanished.txt");

        // The file disappears after the plan snapshot: the plan still names it for transfer.
        assertTrue(
                new File(sender.workspace(), "vanished.txt").delete(),
                "must delete the planned file before applying the plan");
        sender.manager().initiateSync(plan);

        await(
                "sender reports a failed sync naming the vanished file",
                () ->
                        sender.logLines().stream()
                                .anyMatch(
                                        l ->
                                                l.contains("Sync failed")
                                                        && l.contains("vanished.txt")),
                AWAIT_MS);
        await(
                "both ends settle idle on a still-live link",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && app.isConnected()
                                && peer.isConnected(),
                AWAIT_MS);

        assertFalse(
                new File(receiver.workspace(), "vanished.txt").exists(),
                "a vanished sender file must not create anything on the receiver");
        assertTrue(
                receiver.logLines().stream().noneMatch(l -> l.contains("Batch receiving")),
                "the batch was never built, so nothing may reach the receiver: "
                        + receiver.logLines());
        assertTrue(
                sender.logLines().stream()
                        .noneMatch(l -> l.contains("Sync completed successfully")),
                "the failed session must not claim success: " + sender.logLines());

        // A fresh preview sees an empty, consistent plan; nothing haunts the next session.
        SyncPreviewPlan emptyPlan = sender.manager().previewSync();
        assertEquals(
                0,
                emptyPlan.getTotalOperations(),
                "nothing is left to sync or delete: " + pathsOf(emptyPlan));
        assertTrue(emptyPlan.getConflicts().isEmpty(), "no phantom conflict may appear");

        // The link is still usable for an ordinary sync afterwards.
        byte[] followUp = "ordinary sync after the failed plan\n".getBytes(UTF_8);
        writeFile(sender.workspace(), "after.txt", followUp);
        SyncPreviewPlan fresh = sender.manager().previewSync();
        assertTrue(fresh.getConflicts().isEmpty(), "a new file must not conflict");
        assertEquals(List.of("after.txt"), pathsOf(fresh), "fresh plan must schedule after.txt");
        sender.manager().initiateSync(fresh);

        await(
                "receiver gets the follow-up file",
                () -> fileContentMatches(receiver.workspace(), "after.txt", followUp),
                AWAIT_MS);
        await(
                "the follow-up sync completes on the same link",
                () ->
                        sender.logLines().stream()
                                .anyMatch(l -> l.contains("Sync completed successfully")),
                AWAIT_MS);
        awaitSyncIdle();
    }

    private static List<String> pathsOf(SyncPreviewPlan plan) {
        return plan.getFilesToTransfer().stream()
                .map(FileChangeDetector.FileInfo::getPath)
                .sorted()
                .toList();
    }

    private static long countOccurrences(List<String> lines, String needle) {
        return lines.stream().filter(l -> l.contains(needle)).count();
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
