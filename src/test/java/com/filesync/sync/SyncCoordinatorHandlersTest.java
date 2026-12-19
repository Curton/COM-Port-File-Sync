package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.filesync.protocol.SyncProtocol;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Direct handler tests for SyncCoordinator's persistence and command edge branches. */
class SyncCoordinatorHandlersTest {

    @TempDir Path tempDir;

    private SyncProtocol protocol;
    private SyncEventBus eventBus;
    private PendingFileWriteService pendingWriteService;
    private AtomicBoolean syncing;
    private AtomicInteger syncIdleCalls;
    private List<SyncEvent> events;

    @BeforeEach
    void setUp() {
        CacheLocations.setOverrideForTest(tempDir.resolve("cache-dir").toFile());
        protocol = mock(SyncProtocol.class);
        eventBus = mock(SyncEventBus.class);
        pendingWriteService = mock(PendingFileWriteService.class);
        syncing = new AtomicBoolean(false);
        syncIdleCalls = new AtomicInteger();
        events = new ArrayList<>();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            Object event = invocation.getArgument(0);
                            if (event instanceof SyncEvent) {
                                events.add((SyncEvent) event);
                            }
                            return null;
                        })
                .when(eventBus)
                .post(any(SyncEvent.class));
    }

    @AfterEach
    void tearDown() {
        CacheLocations.clearOverrideForTest();
    }

    private SyncCoordinator coordinator(Supplier<File> folder) {
        return new SyncCoordinator(
                protocol,
                eventBus,
                folder,
                () -> false,
                () -> false,
                () -> true,
                () -> true,
                () -> true,
                () -> true,
                pendingWriteService,
                syncing,
                () -> syncIdleCalls.incrementAndGet(),
                () -> {},
                () -> {});
    }

    private SyncCoordinator coordinator(File folder) {
        return coordinator(() -> folder);
    }

    private File folder(String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name)).toFile();
    }

    private static SyncProtocol.Message message(String command, String... params) {
        return new SyncProtocol.Message(command, params);
    }

    @Test
    void baseStateStoreReturnsNullForMissingFolderAndReopensOnChange() throws Exception {
        assertNull(coordinator(() -> null).baseStateStore());

        File first = folder("store-a");
        File second = folder("store-b");
        AtomicReference<File> current = new AtomicReference<>(first);
        SyncCoordinator coordinator = coordinator(current::get);

        SyncStateStore storeA = coordinator.baseStateStore();
        assertNotNull(storeA);
        assertSame(storeA, coordinator.baseStateStore());

        current.set(second);
        SyncStateStore storeB = coordinator.baseStateStore();
        assertNotSame(storeA, storeB);
        assertSame(storeB, coordinator.baseStateStore());
    }

    @Test
    void confirmReceiverStateSkipsHashlessAndFlushesEveryBatch() throws Exception {
        coordinator(() -> null).confirmReceiverState("a.txt", "md5", 1L);

        File syncFolder = folder("confirm");
        SyncCoordinator coordinator = coordinator(syncFolder);
        coordinator.confirmReceiverState("empty-hash", null, 1L);
        coordinator.confirmReceiverState("empty-hash", "", 1L);

        for (int i = 0; i < 64; i++) {
            coordinator.confirmReceiverState("p" + i + ".txt", "m" + i, i);
        }
        SyncStateStore store = coordinator.baseStateStore();
        assertNotNull(store.base("p63.txt"));
        assertEquals(63L, store.base("p63.txt").size());
    }

    @Test
    void recordDeliveredSkipsMissingStoreAndFlushesEveryBatch() throws Exception {
        coordinator(() -> null).recordDelivered("a.txt", "m", 1L);

        File syncFolder = folder("delivered");
        SyncCoordinator coordinator = coordinator(syncFolder);
        for (int i = 0; i < 64; i++) {
            coordinator.recordDelivered("d" + i + ".txt", "m" + i, i);
        }
        SyncStateStore store = coordinator.baseStateStore();
        assertNotNull(store.delivered("d63.txt"));
        assertEquals("m0", store.delivered("d0.txt").md5());
    }

    @Test
    void handleWriteFailuresGuardsAndWithdrawal() throws Exception {
        coordinator(() -> null).handleWriteFailures(message("x", "1", "a.txt"));

        File syncFolder = folder("write-failures");
        SyncCoordinator coordinator = coordinator(syncFolder);
        coordinator.confirmReceiverState("a.txt", "md5", 1L);

        coordinator.handleWriteFailures(message("x"));
        coordinator.handleWriteFailures(message("x", "0"));
        coordinator.handleWriteFailures(message("x", "2", "", ""));
        assertNotNull(coordinator.baseStateStore().base("a.txt"));

        coordinator.handleWriteFailures(message("x", "1", "a.txt"));
        assertNull(coordinator.baseStateStore().base("a.txt"));
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent
                                                && ((SyncEvent.LogEvent) e)
                                                        .getMessage()
                                                        .contains("Receiver reported 1 path(s)")));
    }

    @Test
    void handleConflictAdoptedGuardsAndConfirmations() throws Exception {
        coordinator(() -> null).handleConflictAdopted(message("x", "1", "a.txt", "md5", "1"));

        File syncFolder = folder("adopted");
        SyncCoordinator coordinator = coordinator(syncFolder);
        coordinator.handleConflictAdopted(message("x"));
        coordinator.handleConflictAdopted(message("x", "0"));
        coordinator.handleConflictAdopted(message("x", "1", "x.txt", "md5x", "5"));
        assertEquals("md5x", coordinator.baseStateStore().base("x.txt").md5());
        assertEquals(5L, coordinator.baseStateStore().base("x.txt").size());

        coordinator.handleConflictAdopted(
                new SyncProtocol.Message("x", new String[] {"1", null, "m", "1"}));
        coordinator.handleConflictAdopted(message("x", "1", "", "m", "1"));
        assertNotNull(coordinator.baseStateStore().base("x.txt"));
    }

    @Test
    void handleSyncCompleteSwallowsWriteFailureReportError() throws Exception {
        File syncFolder = folder("complete");
        SyncCoordinator coordinator = coordinator(syncFolder);
        coordinator.noteReceiverWriteFailure("locked.txt");
        doThrow(new IOException("link down")).when(protocol).sendWriteFailures(any());

        coordinator.handleSyncComplete();

        verify(protocol).sendWriteFailures(Set.of("locked.txt"));
        verify(protocol).resetXmodemInProgress();
        assertFalse(syncing.get());
        assertTrue(events.stream().anyMatch(e -> e instanceof SyncEvent.SyncCompleteEvent));
    }

    @Test
    void handleFileDeleteCleansEmptyParentsAndHandlesDeleteFailure() throws Exception {
        coordinator(() -> null).handleFileDelete("missing.txt");

        File syncFolder = folder("delete");
        SyncCoordinator coordinator = coordinator(syncFolder);
        File nested = new File(syncFolder, "a/b/file.txt");
        assertTrue(nested.getParentFile().mkdirs());
        Files.writeString(nested.toPath(), "x");
        coordinator.handleFileDelete("a/b/file.txt");
        assertFalse(nested.exists());
        assertFalse(new File(syncFolder, "a").exists());

        File rootFile = new File(syncFolder, "root.txt");
        Files.writeString(rootFile.toPath(), "x");
        coordinator.handleFileDelete("root.txt");
        assertFalse(rootFile.exists());

        File locked = new File(syncFolder, "locked.txt");
        try (FileOutputStream out = new FileOutputStream(locked)) {
            out.write('x');
        }
        try (FileInputStream in = new FileInputStream(locked)) {
            coordinator.handleFileDelete("locked.txt");
            if (locked.exists()) {
                assertTrue(
                        events.stream()
                                .anyMatch(
                                        e ->
                                                e instanceof SyncEvent.ErrorEvent
                                                        && ((SyncEvent.ErrorEvent) e)
                                                                .getMessage()
                                                                .contains(
                                                                        "Failed to delete file")));
            }
        }
    }

    @Test
    void handleFileDeleteRejectsTraversalPathWithoutThrowing() throws Exception {
        File syncFolder = folder("delete-traversal");
        SyncCoordinator coordinator = coordinator(syncFolder);
        File outside = tempDir.resolve("outside-victim.txt").toFile();
        Files.writeString(outside.toPath(), "keep");

        coordinator.handleFileDelete("../" + outside.getName());

        assertTrue(outside.isFile(), "traversal target outside the sync folder must survive");
        assertEquals("keep", Files.readString(outside.toPath()));
        assertTrue(hasError("Path traversal rejected"));
    }

    @Test
    void handleMkdirReportsInvalidOccupiedAndFailedPaths() throws Exception {
        File syncFolder = folder("mkdir");
        SyncCoordinator coordinator = coordinator(syncFolder);

        coordinator.handleMkdir("../escape");
        assertTrue(hasError("Invalid path:"));

        File occupied = new File(syncFolder, "occupied");
        Files.writeString(occupied.toPath(), "x");
        coordinator.handleMkdir("occupied");
        assertTrue(hasError("a file exists at this path"));

        File blocker = new File(syncFolder, "blocker");
        Files.writeString(blocker.toPath(), "x");
        coordinator.handleMkdir("blocker/sub");
        assertTrue(hasError("Failed to create directory: blocker/sub"));

        File existing = new File(syncFolder, "already");
        assertTrue(existing.mkdirs());
        int before = events.size();
        coordinator.handleMkdir("already");
        assertEquals(before, events.size());
    }

    @Test
    void handleRmdirReportsInvalidAndSkipsNonEmpty() throws Exception {
        coordinator(() -> null).handleRmdir("missing");
        File syncFolder = folder("rmdir");
        SyncCoordinator coordinator = coordinator(syncFolder);

        coordinator.handleRmdir("../escape");
        assertTrue(hasError("Invalid path:"));

        File full = new File(syncFolder, "full");
        assertTrue(full.mkdirs());
        Files.writeString(new File(full, "child.txt").toPath(), "x");
        coordinator.handleRmdir("full");
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent
                                                && ((SyncEvent.LogEvent) e)
                                                        .getMessage()
                                                        .contains("Skipping non-empty directory")));
    }

    @Test
    void handleFileRenameRejectsMissingFolderAndUncreatableParent() throws Exception {
        coordinator(() -> null)
                .handleFileRename(message("rename", "from.txt", "to.txt", "3", "0", ""));
        verify(protocol).sendRenameRejected("from.txt", "to.txt", "sync folder not configured");

        File syncFolder = folder("rename");
        SyncCoordinator coordinator = coordinator(syncFolder);
        File source = new File(syncFolder, "src.txt");
        Files.writeString(source.toPath(), "abc");
        File blocker = new File(syncFolder, "blocker");
        Files.writeString(blocker.toPath(), "x");

        coordinator.handleFileRename(
                message("rename", "src.txt", "blocker/sub/new.txt", "3", "0", ""));
        verify(protocol)
                .sendRenameRejected(
                        "src.txt", "blocker/sub/new.txt", "could not create target directory");
    }

    @Test
    void handleFileRenameMovesFileAndCreatesTargetDirectory() throws Exception {
        File syncFolder = folder("rename-ok");
        SyncCoordinator coordinator = coordinator(syncFolder);
        File source = new File(syncFolder, "src.txt");
        Files.writeString(source.toPath(), "abc");

        coordinator.handleFileRename(message("rename", "src.txt", "moved/dst.txt", "3", "0", ""));

        assertFalse(source.exists());
        File moved = new File(syncFolder, "moved/dst.txt");
        assertTrue(moved.isFile());
        assertEquals("abc", Files.readString(moved.toPath(), StandardCharsets.UTF_8));
    }

    @Test
    void estimateCompressedSizeHandlesZeroAndUnreadableFiles() throws Exception {
        SyncCoordinator coordinator = coordinator(folder("estimate"));
        Method method =
                SyncCoordinator.class.getDeclaredMethod(
                        "estimateCompressedSize", File.class, String.class, long.class);
        method.setAccessible(true);

        File empty = new File(tempDir.toFile(), "zero.bin");
        Files.write(empty.toPath(), new byte[0]);
        assertEquals(0L, method.invoke(coordinator, empty, "zero.bin", 0L));

        File missing = new File(tempDir.toFile(), "missing.bin");
        assertEquals(10L, method.invoke(coordinator, missing, "missing.bin", 10L));
    }

    @Test
    void cleanupEmptyDirectoriesIgnoresMissingAndBoundaryPaths() throws Exception {
        File syncFolder = folder("cleanup");
        SyncCoordinator coordinator = coordinator(syncFolder);
        Method method =
                SyncCoordinator.class.getDeclaredMethod(
                        "cleanupEmptyDirectories", File.class, File.class);
        method.setAccessible(true);

        method.invoke(coordinator, new Object[] {null, syncFolder});
        method.invoke(coordinator, new Object[] {new File(syncFolder, "nope"), syncFolder});
        File file = new File(syncFolder, "plain.txt");
        Files.writeString(file.toPath(), "x");
        method.invoke(coordinator, file, syncFolder);
        method.invoke(coordinator, syncFolder, syncFolder);
        assertTrue(file.exists());
        assertTrue(syncFolder.isDirectory());
    }

    private boolean hasError(String fragment) {
        return events.stream()
                .anyMatch(
                        e ->
                                e instanceof SyncEvent.ErrorEvent
                                        && ((SyncEvent.ErrorEvent) e)
                                                .getMessage()
                                                .contains(fragment));
    }
}
