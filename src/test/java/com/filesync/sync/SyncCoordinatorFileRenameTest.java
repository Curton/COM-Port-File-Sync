package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.filesync.protocol.SyncProtocol;
import com.filesync.serial.SerialPortManager;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;

/**
 * Receiver side of the rename command: the move is performed only when it verifies, and anything
 * that cannot be verified is answered with a rejection the sender turns into a plain
 * transfer-plus-delete fallback.
 */
class SyncCoordinatorFileRenameTest {

    @TempDir java.nio.file.Path tempDir;

    private SyncProtocol mockProtocol;
    private SyncEventBus mockEventBus;
    private PendingFileWriteService pendingWriteService;
    private File syncFolder;

    @BeforeEach
    void setUp() {
        mockProtocol = mock(SyncProtocol.class);
        mockEventBus = mock(SyncEventBus.class);
        pendingWriteService = mock(PendingFileWriteService.class);
        syncFolder = tempDir.toFile();
    }

    private SyncCoordinator createCoordinator() {
        return new SyncCoordinator(
                mockProtocol,
                mockEventBus,
                () -> syncFolder,
                () -> false,
                () -> false,
                () -> true,
                () -> true,
                () -> true,
                () -> true,
                pendingWriteService,
                new AtomicBoolean(false),
                () -> {},
                () -> {},
                () -> {});
    }

    private static SyncProtocol.Message renameMessage(
            String from, String to, long size, long lastModified, String md5) {
        return new SyncProtocol.Message(
                SyncProtocol.CMD_FILE_RENAME,
                new String[] {from, to, String.valueOf(size), String.valueOf(lastModified), md5});
    }

    @Test
    void verifiedMoveRenamesStampsTimestampAndAcks() throws IOException {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        String md5 = FileChangeDetector.manifestMd5("content".getBytes(StandardCharsets.UTF_8));
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("old.bin", "moved.bin", 7L, 5555L, md5));

        File newFile = new File(syncFolder, "moved.bin");
        assertTrue(newFile.isFile(), "the receiver's file must now live at the new path");
        assertFalse(oldFile.exists(), "the old path must be gone");
        assertEquals(5555L, newFile.lastModified());
        verify(mockProtocol).sendAck();
        verify(mockProtocol, never())
                .sendRenameRejected(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString());

        // The confirmed state moved with the file: the new path is recorded against the sender's
        // announced md5 and the old path's entry is gone.
        SyncStateStore store = coordinator.baseStateStore();
        assertNotNull(store.base("moved.bin"));
        assertEquals(md5, store.base("moved.bin").md5());
        assertNull(store.base("old.bin"));
    }

    @Test
    void moveCreatesTheTargetDirectoryWhenNeeded() throws IOException {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        String md5 = FileChangeDetector.manifestMd5("content".getBytes(StandardCharsets.UTF_8));
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("old.bin", "sub/dir/moved.bin", 7L, 1L, md5));

        assertTrue(new File(syncFolder, "sub/dir/moved.bin").isFile());
        verify(mockProtocol).sendAck();
    }

    @Test
    void driftedContentIsRejectedAndTheFileStays() throws IOException {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "edited-after-the-preview");
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(
                renameMessage("old.bin", "moved.bin", 7L, 1L, "md5-of-something-else"));

        assertTrue(oldFile.exists(), "a drifted file must not be moved on");
        assertFalse(new File(syncFolder, "moved.bin").exists());
        verify(mockProtocol)
                .sendRenameRejected("old.bin", "moved.bin", "content drifted on the receiver");
        verify(mockProtocol, never()).sendAck();
    }

    @Test
    void missingSourceIsRejected() throws IOException {
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("absent.bin", "moved.bin", 7L, 1L, "md5-x"));

        verify(mockProtocol)
                .sendRenameRejected("absent.bin", "moved.bin", "source file does not exist");
        verify(mockProtocol, never()).sendAck();
    }

    @Test
    void occupiedTargetIsRejected() throws IOException {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        Files.writeString(new File(syncFolder, "taken.bin").toPath(), "something else");
        String md5 = FileChangeDetector.manifestMd5("content".getBytes(StandardCharsets.UTF_8));
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("old.bin", "taken.bin", 7L, 1L, md5));

        assertTrue(oldFile.exists());
        assertEquals(
                "something else", Files.readString(new File(syncFolder, "taken.bin").toPath()));
        verify(mockProtocol).sendRenameRejected("old.bin", "taken.bin", "target path is occupied");
        verify(mockProtocol, never()).sendAck();
    }

    @Test
    void escapingPathIsRejected() throws IOException {
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("../outside.bin", "moved.bin", 7L, 1L, "md5-x"));

        verify(mockProtocol)
                .sendRenameRejected(
                        org.mockito.ArgumentMatchers.eq("../outside.bin"),
                        org.mockito.ArgumentMatchers.eq("moved.bin"),
                        org.mockito.ArgumentMatchers.contains("invalid path"));
        verify(mockProtocol, never()).sendAck();
    }

    @Test
    void malformedMessageIsRejectedWithoutTouchingAnything() throws IOException {
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(
                new SyncProtocol.Message(SyncProtocol.CMD_FILE_RENAME, new String[] {"a", "b"}));

        verify(mockProtocol).sendRenameRejected("?", "?", "malformed rename command");
        verify(mockProtocol, never()).sendAck();
    }

    @Test
    void emptyAnnouncedMd5MovesWithoutVerification() throws IOException {
        // A peer that could not hash the file (fast mode) announces no md5; the move itself still
        // carries the sender's content to its new path, which beats a retransfer.
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        SyncCoordinator coordinator = createCoordinator();

        coordinator.handleFileRename(renameMessage("old.bin", "moved.bin", 7L, 1L, ""));

        assertTrue(new File(syncFolder, "moved.bin").isFile());
        verify(mockProtocol).sendAck();
    }

    @Test
    void acksBeforeFlushingSharedTextOnSyncBoundary() throws IOException {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        String md5 = FileChangeDetector.manifestMd5("content".getBytes(StandardCharsets.UTF_8));
        Runnable onSyncBoundary = mock(Runnable.class);
        SyncCoordinator coordinator =
                new SyncCoordinator(
                        mockProtocol,
                        mockEventBus,
                        () -> syncFolder,
                        () -> false,
                        () -> false,
                        () -> true,
                        () -> true,
                        () -> true,
                        () -> true,
                        pendingWriteService,
                        new AtomicBoolean(false),
                        () -> {},
                        onSyncBoundary,
                        () -> {});

        coordinator.handleFileRename(renameMessage("old.bin", "moved.bin", 7L, 5555L, md5));

        InOrder inOrder = Mockito.inOrder(mockProtocol, onSyncBoundary);
        inOrder.verify(mockProtocol).sendAck();
        inOrder.verify(onSyncBoundary).run();
    }

    @Test
    @Timeout(10)
    void renameWithQueuedOversizedSharedTextDoesNotDeadlock() throws Exception {
        File oldFile = new File(syncFolder, "old.bin");
        Files.writeString(oldFile.toPath(), "content");
        String md5 = FileChangeDetector.manifestMd5("content".getBytes(StandardCharsets.UTF_8));

        BlockingQueue<Byte> senderToReceiver = new LinkedBlockingQueue<>();
        BlockingQueue<Byte> receiverToSender = new LinkedBlockingQueue<>();
        PairedSerialPort senderPort = new PairedSerialPort(receiverToSender, senderToReceiver);
        PairedSerialPort receiverPort = new PairedSerialPort(senderToReceiver, receiverToSender);

        SyncProtocol senderProtocol = new SyncProtocol(senderPort);
        SyncProtocol receiverProtocol = new SyncProtocol(receiverPort);
        senderProtocol.setTimeout(1000);
        receiverProtocol.setTimeout(1000);

        SimpleSyncEventBus receiverBus = new SimpleSyncEventBus();
        SimpleSyncEventBus senderBus = new SimpleSyncEventBus();
        AtomicReference<String> receivedSharedText = new AtomicReference<>();
        senderBus.register(
                event -> {
                    if (event instanceof SyncEvent.SharedTextReceivedEvent e) {
                        receivedSharedText.set(e.getText());
                    }
                });

        SharedTextService receiverSharedText =
                new SharedTextService(
                        receiverProtocol,
                        receiverBus,
                        () -> true,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> true);
        SharedTextService senderSharedText =
                new SharedTextService(
                        senderProtocol,
                        senderBus,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        () -> true);

        // Exceeds the inline encoded limit at 9600 baud (~4.8 KB), forcing CMD_SHARED_TEXT_DATA +
        // waitForCommand(CMD_ACK) over XMODEM when flushed at the sync boundary.
        String oversizedText = "S".repeat(10_000);
        receiverSharedText.queueSharedText(oversizedText, false);

        SyncCoordinator receiverCoordinator =
                new SyncCoordinator(
                        receiverProtocol,
                        receiverBus,
                        () -> syncFolder,
                        () -> false,
                        () -> false,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> true,
                        pendingWriteService,
                        new AtomicBoolean(false),
                        () -> {},
                        receiverSharedText::onSyncBoundary,
                        () -> {});

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> receiverFuture =
                    executor.submit(
                            () -> {
                                try {
                                    SyncProtocol.Message msg = receiverProtocol.receiveCommand();
                                    assertNotNull(msg);
                                    assertEquals(SyncProtocol.CMD_FILE_RENAME, msg.getCommand());
                                    receiverCoordinator.handleFileRename(msg);
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });

            boolean renamed = senderProtocol.sendFileRename("old.bin", "moved.bin", 7L, 5555L, md5);
            assertTrue(renamed, "receiver must ACK the rename before flushing shared text");

            // Now that sendFileRename has completed, the sender's listener loop handles the
            // receiver's subsequent CMD_SHARED_TEXT_DATA frame.
            SyncProtocol.Message next = senderProtocol.pollStashedMessage();
            if (next == null) {
                next = senderProtocol.receiveCommand();
            }
            assertNotNull(next);
            assertEquals(SyncProtocol.CMD_SHARED_TEXT_DATA, next.getCommand());
            senderSharedText.handleIncomingSharedTextData(
                    next.getParamAsLong(0),
                    next.getParamAsBoolean(1),
                    next.getParamAsInt(2),
                    next.getParamAsBoolean(3));

            receiverFuture.get(5, TimeUnit.SECONDS);
            assertTrue(new File(syncFolder, "moved.bin").isFile());
            assertFalse(oldFile.exists());
            assertEquals(oversizedText, receivedSharedText.get());
        } finally {
            senderPort.close();
            receiverPort.close();
            executor.shutdownNow();
        }
    }

    private static final class PairedSerialPort extends SerialPortManager {
        private final BlockingQueue<Byte> inbound;
        private final BlockingQueue<Byte> outbound;
        private volatile boolean open = true;

        PairedSerialPort(BlockingQueue<Byte> inbound, BlockingQueue<Byte> outbound) {
            this.inbound = inbound;
            this.outbound = outbound;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }

        @Override
        public int getBaudRate() {
            return 9600;
        }

        @Override
        public int available() {
            return inbound.size();
        }

        @Override
        public int read() throws IOException {
            try {
                Byte b = inbound.poll(200, TimeUnit.MILLISECONDS);
                return b == null ? -1 : b & 0xFF;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Read interrupted", e);
            }
        }

        @Override
        public int read(byte[] buffer) throws IOException {
            int first = read();
            if (first < 0) {
                return -1;
            }
            buffer[0] = (byte) first;
            int count = 1;
            while (count < buffer.length) {
                Byte next = inbound.poll();
                if (next == null) {
                    break;
                }
                buffer[count++] = next;
            }
            return count;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] buffer = new byte[length];
            int bytesRead = 0;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (bytesRead < length) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw new IOException(
                            "Read timeout: expected " + length + " bytes, got " + bytesRead);
                }
                try {
                    Byte b = inbound.poll(remaining, TimeUnit.MILLISECONDS);
                    if (b == null) {
                        throw new IOException(
                                "Read timeout: expected " + length + " bytes, got " + bytesRead);
                    }
                    buffer[bytesRead++] = b;
                    deadline = System.currentTimeMillis() + timeoutMs;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Read interrupted", e);
                }
            }
            return buffer;
        }

        @Override
        public void clearInputBuffer() {
            inbound.clear();
        }

        @Override
        public void write(byte[] data) {
            for (byte b : data) {
                outbound.add(b);
            }
        }

        @Override
        public void write(int b) {
            outbound.add((byte) b);
        }

        @Override
        public void writeLine(String line) {
            write((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}
