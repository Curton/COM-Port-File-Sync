package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cancellation and interruption on the protocol paths the other cancel tests do not reach: the
 * preview UI's conflict-content fetch ({@code cancelRemoteFetch()}), a delta transfer, an append
 * transfer, and a drop-file transfer. Each scenario asserts the target bytes are untouched, no
 * {@code .filesync-part} / {@code .filesync-delta} staging residue remains, and the session itself
 * (or the reconnected session) stays usable afterwards.
 */
class ProtocolCancelAndInterruptE2ETest {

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
        root = Files.createTempDirectory("link-lab-protocol-cancel").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        // The conflict fetch, delta and append cancellation scenarios rely on hash-verified
        // binary change detection and md5-backed append candidates; fast mode's metadata quick
        // check and timestamp arbitration are covered by FastModeSyncTest and
        // ModeCombinationE2ETest.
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
     * The preview dialog's large conflict-content fetch is cancelled mid-XMODEM: the worker is
     * interrupted after {@code cancelRemoteFetch()} sends the CAN signal, as the UI's preview
     * dismissal does. The fetch must return no bytes, the peer must stop sending without tearing
     * the link down, and both a follow-up fetch and a full sync must still work.
     */
    @Test
    @Timeout(240)
    void cancelRemoteFetchAbortsTheConflictContentFetchAndTheSessionStaysUsable() throws Exception {
        model.baud(1_000_000);
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        // Above the 64 KiB inline fetch threshold, incompressible so the fetch rides XMODEM.
        byte[] senderBig = randomBytes(1, 100_000);
        byte[] receiverBig = randomBytes(2, 90_000);
        byte[] senderNote = "sender note\n".getBytes(StandardCharsets.UTF_8);
        byte[] receiverNote = "receiver note, different\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender.workspace(), "big-conflict.bin", senderBig);
        writeFile(receiver.workspace(), "big-conflict.bin", receiverBig);
        writeFile(sender.workspace(), "note.txt", senderNote);
        writeFile(receiver.workspace(), "note.txt", receiverNote);

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(
                plan.getConflicts().stream().anyMatch(c -> c.getPath().equals("big-conflict.bin")),
                "the differing binary must surface as a conflict: " + plan.getConflicts());

        AtomicReference<byte[]> fetched = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread fetcher =
                new Thread(
                        () -> {
                            try {
                                fetched.set(sender.fetchContent("big-conflict.bin"));
                            } catch (Throwable t) {
                                failure.set(t);
                            }
                        },
                        "e2e-cancel-fetch");
        long baseline = sender.inboundStats().offeredBytes();
        fetcher.start();
        await(
                "the receiver starts streaming the large conflict content via XMODEM",
                () ->
                        receiver.logLines().stream()
                                .anyMatch(
                                        l ->
                                                l.contains("Sending large file via XMODEM")
                                                        && l.contains("big-conflict.bin")),
                AWAIT_MS);
        await(
                "payload bytes are arriving at the fetch worker",
                () -> sender.inboundStats().offeredBytes() >= baseline + 15_000,
                AWAIT_MS);
        assertTrue(
                sender.manager().isTransferBusy(),
                "a streaming preview fetch must hold the transfer-busy guard");

        sender.manager().cancelRemoteFetch();
        fetcher.interrupt();
        fetcher.join(20_000);
        assertFalse(fetcher.isAlive(), "the interrupted fetch worker must unwind");
        assertNull(failure.get(), "a cancelled fetch is a benign outcome: " + failure.get());
        assertNull(fetched.get(), "a cancelled fetch must not hand back any content bytes");

        await(
                "both ends settle transfer-idle without a link drop",
                () ->
                        !sender.manager().isTransferBusy()
                                && !receiver.manager().isTransferBusy()
                                && !app.isSyncing()
                                && !peer.isSyncing()
                                && app.isConnected()
                                && peer.isConnected(),
                AWAIT_MS);
        assertNoStreamFailure(sender, receiver);
        assertTrue(
                receiver.logLines().stream().anyMatch(l -> l.toLowerCase().contains("cancel")),
                "the serving end must log that its content transfer was cancelled: "
                        + receiver.logLines());
        assertArrayEquals(
                receiverBig,
                readFile(receiver.workspace(), "big-conflict.bin"),
                "a cancelled fetch must not modify the receiver's copy");

        // The fetch exchange and the link are still usable after the abort.
        assertArrayEquals(
                receiverNote,
                sender.fetchContent("note.txt"),
                "a small conflict fetch must still succeed after cancelling the large one");

        SyncPreviewPlan after = sender.manager().previewSync();
        assertTrue(
                after.getConflicts().stream().anyMatch(c -> c.getPath().equals("big-conflict.bin")),
                "the cancelled fetch must not falsely resolve the conflict");
        sender.manager().initiateSync(after);
        awaitFileContent(receiver.workspace(), "big-conflict.bin", senderBig);
        awaitFileContent(receiver.workspace(), "note.txt", senderNote);
        awaitSyncIdle();
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay up throughout");
    }

    /**
     * A delta transfer cancelled mid-XMODEM leaves the receiver's existing base untouched and no
     * {@code .filesync-delta} stage behind; the next sync still takes the delta path and lands the
     * edited bytes.
     */
    @Test
    @Timeout(300)
    void cancellingADeltaTransferLeavesTheTargetUntouchedAndNoStagingFileBehind() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        model.baud(10_000_000);
        byte[] base = randomBytes(41, 512 * 1024);
        writeFile(sender.workspace(), "blob.bin", base);
        SyncPreviewPlan first = sender.sync();
        assertEquals(1, first.getFilesToTransfer().size(), "the baseline sync transfers blob.bin");
        awaitFileContent(receiver.workspace(), "blob.bin", base);
        awaitSyncIdle();

        byte[] edited = base.clone();
        byte[] replacement = randomBytes(42, 300_000);
        System.arraycopy(replacement, 0, edited, 50_000, replacement.length);
        writeFile(sender.workspace(), "blob.bin", edited);

        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(
                plan.getDeltaCandidatePaths().contains("blob.bin"),
                "the mid-file edit must be a delta candidate: " + plan.getDeltaCandidatePaths());
        assertTrue(
                plan.getConflicts().isEmpty(),
                "sender-only edit must not conflict: " + plan.getConflicts());

        long baseline = receiver.inboundStats().offeredBytes();
        sender.manager().initiateSync(plan);
        await(
                "delta payload bytes crossing the wire",
                () -> receiver.inboundStats().offeredBytes() >= baseline + 60_000,
                AWAIT_MS);
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "the delta payload is received before the stage file is opened: "
                        + stagingFiles(receiver.workspace()));
        sender.cancelSync();

        await(
                "both ends idle after the delta cancel",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && !app.manager().isTransferBusy()
                                && !peer.manager().isTransferBusy(),
                AWAIT_MS);
        assertTrue(
                app.isConnected() && peer.isConnected(),
                "a cancelled delta transfer must not tear down the session");
        assertArrayEquals(
                base,
                readFile(receiver.workspace(), "blob.bin"),
                "the cancelled delta must leave the receiver's existing base untouched");
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "no .filesync-delta or .filesync-part residue may remain: "
                        + stagingFiles(receiver.workspace()));
        assertCancelWasBenign(sender, receiver);
        awaitSyncIdle();

        sender.logLines().clear();
        SyncPreviewPlan retry = sender.manager().previewSync();
        assertTrue(
                retry.getDeltaCandidatePaths().contains("blob.bin"),
                "the retry must still take the delta path: " + retry.getDeltaCandidatePaths());
        sender.manager().initiateSync(retry);
        awaitFileContent(receiver.workspace(), "blob.bin", edited);
        awaitSyncIdle();
        assertTrue(
                sender.logLines().stream()
                        .anyMatch(l -> l.contains("Delta syncing") && l.contains("blob.bin")),
                "the resumed sync must apply the delta, log was: " + sender.logLines());
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "no staging file may survive the successful delta: "
                        + stagingFiles(receiver.workspace()));
    }

    /**
     * An append-only transfer cancelled from the receiving end mid-XMODEM must leave the base file
     * byte-for-byte intact and no staging residue behind; the link stays up and the next sync sends
     * only the tail through the append fast path.
     */
    @Test
    @Timeout(240)
    void receiverCancellingAnAppendTransferLeavesTheBaseUntouchedAndTheNextSyncResumesTheTail()
            throws Exception {
        model.baud(2_000_000);
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        byte[] base = randomBytes(51, 100_000);
        writeFile(sender.workspace(), "data.bin", base);
        sender.sync();
        awaitFileContent(receiver.workspace(), "data.bin", base);
        awaitSyncIdle();

        byte[] tail = randomBytes(52, 150_000);
        byte[] full = concat(base, tail);
        writeFile(sender.workspace(), "data.bin", full);
        SyncPreviewPlan plan = sender.manager().previewSync();
        assertTrue(
                plan.getAppendResumablePaths().contains("data.bin"),
                "the grown file must be labelled append-resumable: "
                        + plan.getAppendResumablePaths());
        long baseline = receiver.inboundStats().offeredBytes();
        sender.manager().initiateSync(plan);
        await(
                "append tail bytes crossing the wire",
                () -> receiver.inboundStats().offeredBytes() >= baseline + 20_000,
                AWAIT_MS);
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "a 150 kB tail is buffered, never staged: " + stagingFiles(receiver.workspace()));
        receiver.cancelSync();

        await(
                "both ends idle after the append cancel",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && !app.manager().isTransferBusy()
                                && !peer.manager().isTransferBusy(),
                AWAIT_MS);
        assertTrue(
                app.isConnected() && peer.isConnected(),
                "a cancelled append transfer must not tear down the session");
        assertArrayEquals(
                base,
                readFile(receiver.workspace(), "data.bin"),
                "a cancelled buffered append must not touch the base file");
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "no staging residue may remain after the append cancel: "
                        + stagingFiles(receiver.workspace()));
        assertCancelWasBenign(sender, receiver);

        sender.logLines().clear();
        SyncPreviewPlan resume = sender.manager().previewSync();
        assertTrue(
                resume.getConflicts().isEmpty(),
                "the intact base must not conflict: " + resume.getConflicts());
        assertTrue(
                resume.getAppendResumablePaths().contains("data.bin"),
                "the base is still the sender's prefix: " + resume.getAppendResumablePaths());
        sender.manager().initiateSync(resume);
        awaitFileContent(receiver.workspace(), "data.bin", full);
        awaitSyncIdle();
        String expectedTail = "(+" + tail.length + " bytes of " + full.length + ")";
        assertTrue(
                sender.logLines().stream()
                        .anyMatch(
                                l ->
                                        l.contains("Append-only syncing")
                                                && l.contains("data.bin")
                                                && l.contains(expectedTail)),
                "the resumed sync must append only the tail "
                        + expectedTail
                        + "; log was: "
                        + sender.logLines());
        assertTrue(
                stagingFiles(receiver.workspace()).isEmpty(),
                "no staging file may survive the resumed append: "
                        + stagingFiles(receiver.workspace()));
        assertTrue(
                app.isConnected() && peer.isConnected(), "the link must stay up after the resume");
    }

    /**
     * A drop-file transfer cancelled by the receiving end mid-XMODEM saves no file on either side
     * and leaves no stale busy flag; a follow-up sync on the same session succeeds.
     */
    @Test
    @Timeout(240)
    void receiverCancellingADropTransferSavesNothingAndKeepsTheSessionUsable() throws Exception {
        model.baud(2_000_000);
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        File dropDir = new File(root, "drop-source");
        assertTrue(dropDir.mkdirs(), "the drop source directory must be created");
        String unique = "link-lab-cancelled-drop-" + Long.toHexString(System.nanoTime()) + ".bin";
        File dropFile = new File(dropDir, unique);
        byte[] payload = randomBytes(61, 200_000);
        Files.write(dropFile.toPath(), payload);

        Thread dropper = new Thread(() -> sender.push(dropFile), "e2e-drop-sender");
        long baseline = receiver.inboundStats().offeredBytes();
        dropper.start();
        await(
                "drop payload bytes crossing the wire",
                () -> receiver.inboundStats().offeredBytes() >= baseline + 20_000,
                AWAIT_MS);
        assertTrue(
                sender.manager().isTransferBusy(),
                "the drop sender must hold the transfer-busy guard while streaming");
        assertTrue(
                receiver.manager().isTransferBusy(),
                "the drop receiver must hold the transfer-busy guard while receiving");

        receiver.cancelSync();
        dropper.join(20_000);
        assertFalse(dropper.isAlive(), "the drop sender must unwind after the receiver's cancel");
        await(
                "both ends idle after the drop cancel",
                () ->
                        !app.isSyncing()
                                && !peer.isSyncing()
                                && !app.manager().isTransferBusy()
                                && !peer.manager().isTransferBusy(),
                AWAIT_MS);
        assertTrue(
                app.isConnected() && peer.isConnected(),
                "a cancelled drop transfer must not tear down the session");
        assertTrue(
                receiver.receivedFiles().isEmpty(),
                "a cancelled drop must not report a received file: " + receiver.receivedFiles());
        File downloads = downloadsDirectory(receiver);
        if (downloads != null) {
            assertFalse(
                    new File(downloads, unique).exists(),
                    "a cancelled drop must not leave a file in " + downloads);
        }
        assertCancelWasBenign(sender, receiver);
        // The receiver's redundant control-plane CMD_CANCEL must be consumed by the sender's
        // listener before the next preview starts; otherwise the preview's command wait reads it
        // as a cancel of the new sync.
        await(
                "the sender consumes the cancel notification",
                () ->
                        sender.logLines().stream()
                                .anyMatch(
                                        l ->
                                                l.contains("Remote cancelled transfer")
                                                        || l.contains("Remote cancelled sync")),
                AWAIT_MS);

        byte[] after = randomBytes(62, 8_000);
        writeFile(sender.workspace(), "after-drop-cancel.bin", after);
        sender.sync();
        awaitFileContent(receiver.workspace(), "after-drop-cancel.bin", after);
        awaitSyncIdle();
        assertTrue(app.isConnected() && peer.isConnected(), "the link must stay usable");
    }

    // ------------------------------------------------------------------------------ helpers

    private static void assertCancelWasBenign(RemotePeer sender, RemotePeer receiver) {
        for (RemotePeer end : List.of(sender, receiver)) {
            assertNoStreamFailure(end);
            assertTrue(
                    end.logLines().stream().anyMatch(l -> l.toLowerCase().contains("cancel")),
                    "each end must log the cancellation it took part in, log was: "
                            + end.logLines());
        }
    }

    private static void assertNoStreamFailure(RemotePeer... ends) {
        for (RemotePeer end : ends) {
            List<String> abortErrors =
                    end.logLines().stream()
                            .filter(
                                    l ->
                                            l.contains("Too many errors")
                                                    || l.contains("no longer sending blocks"))
                            .toList();
            assertTrue(
                    abortErrors.isEmpty(),
                    "a cancel must not surface as a stream failure, got: " + abortErrors);
        }
    }

    private void restoreSenderRole(RemotePeer originalSender, RemotePeer originalReceiver) {
        if (!originalSender.isSender()) {
            originalSender.manager().setIsSender(true);
            originalSender.manager().notifyDirectionChange();
            await(
                    "roles restored for the resuming sync",
                    () ->
                            originalSender.isSender()
                                    && !originalReceiver.isSender()
                                    && originalSender.isRoleNegotiated()
                                    && originalReceiver.isRoleNegotiated(),
                    AWAIT_MS);
        }
    }

    private static File downloadsDirectory(RemotePeer peer) {
        try {
            Field serviceField = FileSyncManager.class.getDeclaredField("fileDropService");
            serviceField.setAccessible(true);
            Object service = serviceField.get(peer.manager());
            Method method = service.getClass().getDeclaredMethod("getDownloadsDirectory");
            method.setAccessible(true);
            return (File) method.invoke(service);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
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

    private void awaitSessionAlive() {
        await(
                "connection alive and role negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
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
