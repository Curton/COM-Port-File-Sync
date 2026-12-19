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
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.SyncPreviewPlan;
import com.filesync.sync.SyncStateStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies partial-selection sync via {@link SyncPreviewPlan#createFilteredPlan}: unchecked
 * transfers, deletions, renames, and empty-directory operations must not modify the receiver, must
 * not advance {@link SyncStateStore}'s confirmed baseline, and must cleanly resurface on the next
 * preview.
 */
class FilteredPlanSyncE2ETest {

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
        root = Files.createTempDirectory("link-lab-filtered-plan").toFile();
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
    void partialSelectionLeavesUncheckedItemsUntouchedUnconfirmedAndResurfacingOnNextPreview()
            throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        sender.manager().setStrictSyncMode(true);
        receiver.manager().setStrictSyncMode(true);

        // 1. Establish a synced baseline so SyncStateStore has confirmed entries for every initial
        // file.
        byte[] modSelectedV1 = "mod-selected v1\n".getBytes(StandardCharsets.UTF_8);
        byte[] modUnselectedV1 = "mod-unselected v1\n".getBytes(StandardCharsets.UTF_8);
        byte[] delSelectedData = "delete me selected\n".getBytes(StandardCharsets.UTF_8);
        byte[] delUnselectedData = "delete me unselected\n".getBytes(StandardCharsets.UTF_8);
        byte[] renSelectedData =
                "rename selected unique content 001\n".getBytes(StandardCharsets.UTF_8);
        byte[] renUnselectedData =
                "rename unselected unique content 002\n".getBytes(StandardCharsets.UTF_8);

        writeFile(sender.workspace(), "mod-selected.txt", modSelectedV1);
        writeFile(sender.workspace(), "mod-unselected.txt", modUnselectedV1);
        writeFile(sender.workspace(), "del-selected.txt", delSelectedData);
        writeFile(sender.workspace(), "del-unselected.txt", delUnselectedData);
        writeFile(sender.workspace(), "ren-selected-old.txt", renSelectedData);
        writeFile(sender.workspace(), "ren-unselected-old.txt", renUnselectedData);
        assertTrue(new File(sender.workspace(), "empty-del-selected").mkdirs());
        assertTrue(new File(sender.workspace(), "empty-del-unselected").mkdirs());

        sender.sync();
        awaitFileContent(receiver.workspace(), "mod-selected.txt", modSelectedV1);
        awaitFileContent(receiver.workspace(), "mod-unselected.txt", modUnselectedV1);
        awaitFileContent(receiver.workspace(), "del-selected.txt", delSelectedData);
        awaitFileContent(receiver.workspace(), "del-unselected.txt", delUnselectedData);
        awaitFileContent(receiver.workspace(), "ren-selected-old.txt", renSelectedData);
        awaitFileContent(receiver.workspace(), "ren-unselected-old.txt", renUnselectedData);
        await(
                "baseline empty dirs created on receiver",
                () ->
                        new File(receiver.workspace(), "empty-del-selected").isDirectory()
                                && new File(receiver.workspace(), "empty-del-unselected")
                                        .isDirectory(),
                AWAIT_MS);
        awaitSyncIdle();

        String modUnselectedV1Md5 = FileChangeDetector.manifestMd5(modUnselectedV1);

        // 2. Mutate sender across all operation categories: new files, modified files, deletions,
        // renames, empty-dir creations, and empty-dir deletions.
        byte[] newSelectedData = "brand new selected\n".getBytes(StandardCharsets.UTF_8);
        byte[] newUnselectedData = "brand new unselected\n".getBytes(StandardCharsets.UTF_8);
        byte[] modSelectedV2 = "mod-selected v2 updated\n".getBytes(StandardCharsets.UTF_8);
        byte[] modUnselectedV2 = "mod-unselected v2 updated\n".getBytes(StandardCharsets.UTF_8);

        writeFile(sender.workspace(), "new-selected.txt", newSelectedData);
        writeFile(sender.workspace(), "new-unselected.txt", newUnselectedData);
        writeFile(sender.workspace(), "mod-selected.txt", modSelectedV2);
        writeFile(sender.workspace(), "mod-unselected.txt", modUnselectedV2);
        assertTrue(new File(sender.workspace(), "del-selected.txt").delete());
        assertTrue(new File(sender.workspace(), "del-unselected.txt").delete());
        assertTrue(
                new File(sender.workspace(), "ren-selected-old.txt")
                        .renameTo(new File(sender.workspace(), "ren-selected-new.txt")));
        assertTrue(
                new File(sender.workspace(), "ren-unselected-old.txt")
                        .renameTo(new File(sender.workspace(), "ren-unselected-new.txt")));
        assertTrue(new File(sender.workspace(), "empty-create-selected").mkdirs());
        assertTrue(new File(sender.workspace(), "empty-create-unselected").mkdirs());
        assertTrue(new File(sender.workspace(), "empty-del-selected").delete());
        assertTrue(new File(sender.workspace(), "empty-del-unselected").delete());

        // 3. Build the full preview and verify every planned item is present.
        SyncPreviewPlan fullPlan = sender.manager().previewSync();
        assertTrue(fullPlan.getConflicts().isEmpty(), "one-sided edits must not conflict");
        assertEquals(
                List.of(
                        "mod-selected.txt",
                        "mod-unselected.txt",
                        "new-selected.txt",
                        "new-unselected.txt"),
                transferPaths(fullPlan));
        assertEquals(
                List.of("del-selected.txt", "del-unselected.txt"), fullPlan.getFilesToDelete());
        assertEquals(
                List.of("ren-selected-new.txt", "ren-unselected-new.txt"), renameToPaths(fullPlan));
        assertEquals(
                List.of("empty-create-selected", "empty-create-unselected"),
                fullPlan.getEmptyDirectoriesToCreate());
        assertEquals(
                Set.of("empty-del-selected", "empty-del-unselected"),
                Set.copyOf(fullPlan.getEmptyDirectoriesToDelete()));

        // 4. Filter to only the "selected" half of each category and execute.
        SyncPreviewPlan filteredPlan =
                fullPlan.createFilteredPlan(
                        Set.of("new-selected.txt", "mod-selected.txt"),
                        Set.of("empty-create-selected"),
                        Set.of("del-selected.txt"),
                        Set.of("empty-del-selected"),
                        Set.of("ren-selected-new.txt"));

        sender.manager().initiateSync(filteredPlan);
        awaitFileContent(receiver.workspace(), "new-selected.txt", newSelectedData);
        awaitFileContent(receiver.workspace(), "mod-selected.txt", modSelectedV2);
        awaitFileContent(receiver.workspace(), "ren-selected-new.txt", renSelectedData);
        await(
                "selected deletions and directory changes applied on receiver",
                () ->
                        !new File(receiver.workspace(), "del-selected.txt").exists()
                                && !new File(receiver.workspace(), "ren-selected-old.txt").exists()
                                && new File(receiver.workspace(), "empty-create-selected")
                                        .isDirectory()
                                && !new File(receiver.workspace(), "empty-del-selected").exists(),
                AWAIT_MS);
        awaitSyncIdle();

        // 5. Verify unchecked items were NOT modified or deleted on receiver.
        assertFalse(
                new File(receiver.workspace(), "new-unselected.txt").exists(),
                "unchecked new file must not be transferred");
        assertArrayEquals(
                modUnselectedV1,
                Files.readAllBytes(new File(receiver.workspace(), "mod-unselected.txt").toPath()),
                "unchecked modified file must keep its previous bytes on receiver");
        assertArrayEquals(
                delUnselectedData,
                Files.readAllBytes(new File(receiver.workspace(), "del-unselected.txt").toPath()),
                "unchecked deleted file must remain on receiver");
        assertArrayEquals(
                renUnselectedData,
                Files.readAllBytes(
                        new File(receiver.workspace(), "ren-unselected-old.txt").toPath()),
                "unchecked rename source must remain on receiver");
        assertFalse(
                new File(receiver.workspace(), "ren-unselected-new.txt").exists(),
                "unchecked rename target must not be created on receiver");
        assertFalse(
                new File(receiver.workspace(), "empty-create-unselected").exists(),
                "unchecked empty directory must not be created on receiver");
        assertTrue(
                new File(receiver.workspace(), "empty-del-unselected").isDirectory(),
                "unchecked empty directory must not be deleted on receiver");

        // 6. Verify SyncStateStore did NOT advance the confirmed baseline for unchecked items.
        SyncStateStore senderStore = SyncStateStore.forFolder(sender.workspace());
        assertNull(
                senderStore.base("new-unselected.txt"),
                "unchecked new file must not be recorded in confirmed baseline");
        assertNull(
                senderStore.base("ren-unselected-new.txt"),
                "unchecked rename target must not be recorded in confirmed baseline");
        SyncStateStore.Confirmed modUnselectedBase = senderStore.base("mod-unselected.txt");
        assertNotNull(modUnselectedBase, "existing baseline for mod-unselected.txt must remain");
        assertEquals(
                modUnselectedV1Md5,
                modUnselectedBase.md5(),
                "unchecked modified file must keep v1 as confirmed baseline, not v2");

        SyncStateStore.Confirmed modSelectedBase = senderStore.base("mod-selected.txt");
        assertNotNull(modSelectedBase);
        assertEquals(
                FileChangeDetector.manifestMd5(modSelectedV2),
                modSelectedBase.md5(),
                "checked modified file must advance confirmed baseline to v2");
        assertNotNull(
                senderStore.base("new-selected.txt"),
                "checked new file must be recorded in confirmed baseline");
        assertNotNull(
                senderStore.base("ren-selected-new.txt"),
                "checked rename target must be recorded in confirmed baseline");

        // 7. Next preview must resurface every unchecked item and none of the checked ones, with
        // zero false conflicts.
        SyncPreviewPlan nextPlan = sender.manager().previewSync();
        assertTrue(
                nextPlan.getConflicts().isEmpty(),
                "unchecked items must not turn into false conflicts: " + nextPlan.getConflicts());
        assertEquals(List.of("mod-unselected.txt", "new-unselected.txt"), transferPaths(nextPlan));
        assertEquals(List.of("del-unselected.txt"), nextPlan.getFilesToDelete());
        assertEquals(List.of("ren-unselected-new.txt"), renameToPaths(nextPlan));
        assertEquals(List.of("empty-create-unselected"), nextPlan.getEmptyDirectoriesToCreate());
        assertEquals(List.of("empty-del-unselected"), nextPlan.getEmptyDirectoriesToDelete());
    }

    // ------------------------------------------------------------------------------ helpers

    private static List<String> transferPaths(SyncPreviewPlan plan) {
        return plan.getFilesToTransfer().stream()
                .map(FileChangeDetector.FileInfo::getPath)
                .sorted()
                .collect(Collectors.toList());
    }

    private static List<String> renameToPaths(SyncPreviewPlan plan) {
        return plan.getRenames().stream()
                .map(FileChangeDetector.FileRename::getToPath)
                .sorted()
                .collect(Collectors.toList());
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
