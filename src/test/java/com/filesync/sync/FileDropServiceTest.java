package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import com.filesync.serial.SerialPortManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers the send path of {@link FileDropService}: how the transfer outcome maps to events and,
 * crucially, the shared-text flush callback that runs once a transfer is over. A drop transfer has
 * no sync boundary to flush at, so this callback is the only thing that releases a shared text
 * queued while the drop was running.
 *
 * <p>The receive path is deliberately untested here: it resolves the real Downloads folder and
 * writes the received file into it.
 */
class FileDropServiceTest {

    @TempDir Path tempDir;

    private static final class RecordingBus extends SimpleSyncEventBus {
        private final List<SyncEvent> events = new ArrayList<>();
        private final List<String> logs = new ArrayList<>();
        private final List<String> errors = new ArrayList<>();
        private final List<SyncEvent.DropFileReceivedEvent> received = new ArrayList<>();
        private int transferCompleteCount;
        private int refreshCount;

        private RecordingBus() {
            register(
                    event -> {
                        events.add(event);
                        if (event instanceof SyncEvent.LogEvent logEvent) {
                            logs.add(logEvent.getMessage());
                        } else if (event instanceof SyncEvent.ErrorEvent errorEvent) {
                            errors.add(errorEvent.getMessage());
                        } else if (event instanceof SyncEvent.TransferCompleteEvent) {
                            transferCompleteCount++;
                        } else if (event instanceof SyncEvent.DropFileReceivedEvent receivedEvent) {
                            received.add(receivedEvent);
                        } else if (event instanceof SyncEvent.SyncControlRefreshEvent) {
                            refreshCount++;
                        }
                    });
        }
    }

    private static final class StubDropProtocol extends SyncProtocol {
        private final List<File> sent = new ArrayList<>();
        private final List<Boolean> unpackFlags = new ArrayList<>();
        private IOException sendFailure;
        private Runnable onLockWire;
        private Runnable onSend;
        private Runnable onReceive;
        private int ackCount;
        private File receiveResult;
        private IOException receiveFailure;
        private File receivedDir;
        private String receivedFileName;
        private int receivedExpectedSize = Integer.MIN_VALUE;
        private boolean receivedCompressed;

        private StubDropProtocol() {
            super(new SerialPortManager());
        }

        @Override
        public void lockWire() {
            if (onLockWire != null) {
                onLockWire.run();
            }
            super.lockWire();
        }

        @Override
        public void unlockWire() {
            super.unlockWire();
        }

        @Override
        public void sendDropFile(File file, boolean unpackAfterReceive) throws IOException {
            // Record before a simulated failure so tests can still inspect the temp archive path.
            sent.add(file);
            unpackFlags.add(unpackAfterReceive);
            if (onSend != null) {
                onSend.run();
            }
            if (sendFailure != null) {
                throw sendFailure;
            }
        }

        @Override
        public void sendAck() {
            ackCount++;
        }

        @Override
        public File receiveDropFile(
                File downloadsDir, String originalFileName, int expectedSize, boolean compressed)
                throws IOException {
            this.receivedDir = downloadsDir;
            this.receivedFileName = originalFileName;
            this.receivedExpectedSize = expectedSize;
            this.receivedCompressed = compressed;
            if (onReceive != null) {
                onReceive.run();
            }
            if (receiveFailure != null) {
                throw receiveFailure;
            }
            if (receiveResult != null) {
                return receiveResult;
            }
            File receivedFile = new File(downloadsDir, originalFileName);
            try {
                Files.writeString(receivedFile.toPath(), "received");
            } catch (IOException e) {
                throw e;
            }
            return receivedFile;
        }
    }

    /** Service whose Downloads resolution is pinned to a test directory (or null). */
    private static final class FixedDownloadsDropService extends FileDropService {
        private final File downloadsDir;

        FixedDownloadsDropService(
                SyncProtocol protocol,
                SyncEventBus bus,
                BooleanSupplier running,
                BooleanSupplier connectionAlive,
                BooleanSupplier syncing,
                BooleanSupplier transferBusy,
                Runnable flushCallback,
                File downloadsDir) {
            super(protocol, bus, running, connectionAlive, syncing, transferBusy, flushCallback);
            this.downloadsDir = downloadsDir;
        }

        @Override
        File getDownloadsDirectory() {
            return downloadsDir;
        }
    }

    private static FileDropService service(
            StubDropProtocol protocol, RecordingBus bus, AtomicInteger flushes) {
        return new FileDropService(
                protocol,
                bus,
                () -> true,
                () -> true,
                () -> false,
                () -> false,
                flushes::incrementAndGet);
    }

    private File newDropFile() throws IOException {
        File file = tempDir.resolve("drop-" + System.nanoTime() + ".txt").toFile();
        Files.writeString(file.toPath(), "payload");
        return file;
    }

    @Test
    void sendDropFileFlushesSharedTextAfterSuccess() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File file = newDropFile();

        service.sendDropFile(file);

        assertEquals(1, flushes.get(), "a finished drop transfer must flush the queued text");
        assertEquals(List.of(file), protocol.sent, "the dropped file reached the protocol");
        assertTrue(
                bus.logs.contains("Dropped file sent: " + file.getName()),
                "the success is logged, got: " + bus.logs);
        assertEquals(
                1,
                bus.transferCompleteCount,
                "a successful drop posts TRANSFER_COMPLETE so the UI reverts the bar to Ready");
        assertFalse(service.isTransferInProgress(), "the slot is free for the next drop");
    }

    @Test
    void sendDropFileFlushesSharedTextEvenWhenTheSendFails() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.sendFailure = new IOException("port gone");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File file = newDropFile();

        service.sendDropFile(file);

        assertEquals(
                1, flushes.get(), "the flush runs in the finally, success or not: a queued text");
        assertTrue(
                bus.errors.stream().anyMatch(msg -> msg.contains("Failed to send dropped file")),
                "the failure surfaces as an error, got: " + bus.errors);
        assertEquals(
                0, bus.transferCompleteCount, "a failed drop must not report a completed transfer");
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFileTreatsAPeerCancelAsBenignAndStillFlushes() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.sendFailure = new TransferCancelledException("Transfer cancelled by receiver");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File file = newDropFile();

        service.sendDropFile(file);

        assertEquals(1, flushes.get(), "a cancelled drop still ends the transfer, so flush");
        assertTrue(bus.errors.isEmpty(), "a peer cancel is expected, not an error");
        assertTrue(bus.logs.contains("Transfer cancelled by receiver"), "logged benignly");
    }

    @Test
    void sendDropFileDoesNotFlushWhenNoTransferHappened() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service =
                new FileDropService(
                        protocol,
                        bus,
                        () -> true,
                        () -> false, // not connected
                        () -> false,
                        () -> false,
                        flushes::incrementAndGet);
        File file = newDropFile();

        service.sendDropFile(file);

        assertEquals(0, flushes.get(), "nothing was transferred, so there is nothing to flush");
        assertTrue(protocol.sent.isEmpty(), "the protocol was never called");
        assertTrue(
                bus.errors.contains("Dropped file transfer failed: not connected"),
                "the rejection is reported, got: " + bus.errors);
    }

    @Test
    void sendDropFileWorksWithoutAFlushCallback() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        // A null callback is accepted so callers that do not care about shared text stay simple.
        FileDropService service =
                new FileDropService(
                        protocol, bus, () -> true, () -> true, () -> false, () -> false, null);
        File file = newDropFile();

        service.sendDropFile(file);

        assertEquals(1, protocol.sent.size(), "the drop transfer itself is unaffected");
    }

    @Test
    void sendDropFilesPacksTheSelectionIntoOneArchiveTransfer() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File folder = tempDir.resolve("photos-" + System.nanoTime()).toFile();
        File nested = new File(folder, "nested");
        assertTrue(nested.mkdirs());
        Files.writeString(new File(nested, "pic.bin").toPath(), "bytes");
        File loose = newDropFile();

        service.sendDropFiles(List.of(folder, loose));

        assertEquals(1, protocol.sent.size(), "the whole selection is one archive transfer");
        File archive = protocol.sent.get(0);
        assertEquals(List.of(true), protocol.unpackFlags, "archive drops ask the peer to unpack");
        assertTrue(
                archive.getName().startsWith("dropped-files-"),
                "a multi-item archive is timestamped, got: " + archive.getName());
        assertTrue(archive.getName().endsWith(".zip"));
        assertTrue(
                bus.logs.stream().anyMatch(msg -> msg.contains("Dropped items sent")),
                "the packed send is logged, got: " + bus.logs);
        assertEquals(1, bus.transferCompleteCount);
        assertEquals(1, flushes.get(), "a finished archive drop flushes the queued text too");
        assertFalse(archive.exists(), "the temp archive is cleaned up after the send");
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFilesNamesALoneFolderArchiveAfterTheFolder() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        FileDropService service = service(protocol, new RecordingBus(), new AtomicInteger());
        File folder = tempDir.resolve("holiday").toFile();
        assertTrue(folder.mkdirs());
        Files.writeString(new File(folder, "a.txt").toPath(), "a");

        service.sendDropFiles(List.of(folder));

        assertEquals("holiday.zip", protocol.sent.get(0).getName());
        assertEquals(List.of(true), protocol.unpackFlags);
    }

    @Test
    void sendDropFilesCleansUpTheTempArchiveAndFlushesWhenTheSendFails() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.sendFailure = new IOException("port gone");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File folder = tempDir.resolve("stuck").toFile();
        assertTrue(folder.mkdirs());
        Files.writeString(new File(folder, "a.txt").toPath(), "a");

        service.sendDropFiles(List.of(folder));

        assertEquals(1, flushes.get(), "the flush runs in the finally, success or not");
        assertTrue(
                bus.errors.stream().anyMatch(msg -> msg.contains("Failed to send dropped items")),
                "the failure surfaces as an error, got: " + bus.errors);
        assertEquals(0, bus.transferCompleteCount);
        assertFalse(protocol.sent.get(0).exists(), "the temp archive is removed on failure too");
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFilesTreatsAPeerCancelAsBenignAndStillFlushes() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.sendFailure = new TransferCancelledException("Transfer cancelled by receiver");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = service(protocol, bus, flushes);
        File folder = tempDir.resolve("cancelled").toFile();
        assertTrue(folder.mkdirs());

        service.sendDropFiles(List.of(folder));

        assertEquals(1, flushes.get());
        assertTrue(bus.errors.isEmpty(), "a peer cancel is expected, not an error");
        assertTrue(bus.logs.contains("Transfer cancelled by receiver"));
        assertFalse(protocol.sent.get(0).exists());
    }

    // ========== send validation and busy gates ==========

    @Test
    void sendDropFileRejectsInvalidFiles() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service = service(protocol, bus, new AtomicInteger());

        service.sendDropFile(null);
        service.sendDropFile(tempDir.resolve("missing.txt").toFile());
        service.sendDropFile(tempDir.toFile());

        assertTrue(bus.errors.contains("Dropped file transfer failed: file is null"));
        assertTrue(bus.errors.stream().anyMatch(e -> e.contains("not a valid file: missing.txt")));
        assertTrue(
                bus.errors.stream()
                        .anyMatch(e -> e.contains("not a valid file: " + tempDir.getFileName())));
        assertTrue(protocol.sent.isEmpty());
    }

    @Test
    void sendDropFileRejectsDisconnectedSyncingAndBusyStates() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        File file = newDropFile();

        new FileDropService(protocol, bus, () -> false, () -> true, () -> false, () -> false, null)
                .sendDropFile(file);
        new FileDropService(protocol, bus, () -> true, () -> true, () -> true, () -> false, null)
                .sendDropFile(file);
        new FileDropService(protocol, bus, () -> true, () -> true, () -> false, () -> true, null)
                .sendDropFile(file);

        assertTrue(bus.errors.contains("Dropped file transfer failed: not connected"));
        assertEquals(
                2,
                bus.errors.stream()
                        .filter(
                                e ->
                                        e.equals(
                                                "Dropped file transfer blocked while a transfer is in"
                                                        + " progress"))
                        .count());
        assertTrue(protocol.sent.isEmpty());
    }

    @Test
    void sendDropFileRechecksBusyStateInsideTheWireLock() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        AtomicBoolean syncing = new AtomicBoolean(false);
        protocol.onLockWire = () -> syncing.set(true);
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                new FileDropService(
                        protocol, bus, () -> true, () -> true, syncing::get, () -> false, null);

        service.sendDropFile(newDropFile());

        assertTrue(
                bus.errors.contains(
                        "Dropped file transfer blocked while a transfer is in progress"));
        assertTrue(protocol.sent.isEmpty());
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFileRejectsWhenAnotherDropAlreadyOwnsTheSlot() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service = service(protocol, bus, new AtomicInteger());
        setTransferInProgress(service, true);

        service.sendDropFile(newDropFile());

        assertTrue(bus.errors.contains("Dropped file transfer is already running"));
        assertTrue(protocol.sent.isEmpty());
        assertTrue(service.isTransferInProgress());
        service.resetTransferInProgress();
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFileOmitsTheErrorAfterTeardown() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        AtomicBoolean running = new AtomicBoolean(true);
        protocol.sendFailure = new IOException("port gone");
        protocol.onSend = () -> running.set(false);
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                new FileDropService(
                        protocol, bus, running::get, () -> true, () -> false, () -> false, null);

        service.sendDropFile(newDropFile());

        assertTrue(bus.errors.isEmpty(), "late failure after teardown must not be reported");
        assertEquals(1, bus.refreshCount);
        assertEquals(0, bus.transferCompleteCount);
    }

    @Test
    void sendDropFilesRejectsNothingOrInvalidState() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        File file = newDropFile();
        FileDropService service = service(protocol, bus, new AtomicInteger());

        service.sendDropFiles(null);
        service.sendDropFiles(List.of());
        new FileDropService(protocol, bus, () -> false, () -> true, () -> false, () -> false, null)
                .sendDropFiles(List.of(file));
        new FileDropService(protocol, bus, () -> true, () -> true, () -> true, () -> false, null)
                .sendDropFiles(List.of(file));
        new FileDropService(protocol, bus, () -> true, () -> true, () -> false, () -> true, null)
                .sendDropFiles(List.of(file));

        assertEquals(
                2,
                bus.errors.stream()
                        .filter(e -> e.equals("Dropped items transfer failed: nothing to send"))
                        .count());
        assertTrue(bus.errors.contains("Dropped items transfer failed: not connected"));
        assertEquals(
                2,
                bus.errors.stream()
                        .filter(
                                e ->
                                        e.equals(
                                                "Dropped items transfer blocked while a transfer is"
                                                        + " in progress"))
                        .count());
        assertTrue(protocol.sent.isEmpty());
    }

    @Test
    void sendDropFilesRechecksBusyStateInsideTheWireLock() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        AtomicBoolean busy = new AtomicBoolean(false);
        protocol.onLockWire = () -> busy.set(true);
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                new FileDropService(
                        protocol, bus, () -> true, () -> true, () -> false, busy::get, null);
        File folder = tempDir.resolve("folder").toFile();
        assertTrue(folder.mkdirs());
        Files.writeString(new File(folder, "a.txt").toPath(), "a");

        service.sendDropFiles(List.of(folder));

        assertTrue(
                bus.errors.contains(
                        "Dropped items transfer blocked while a transfer is in progress"));
        assertTrue(protocol.sent.isEmpty());
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void sendDropFilesRejectsWhenAnotherDropAlreadyOwnsTheSlot() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service = service(protocol, bus, new AtomicInteger());
        setTransferInProgress(service, true);

        service.sendDropFiles(List.of(newDropFile()));

        assertTrue(bus.errors.contains("Dropped file transfer is already running"));
        assertTrue(protocol.sent.isEmpty());
    }

    @Test
    void sendDropFilesWorksWithoutAFlushCallback() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                new FileDropService(
                        protocol, bus, () -> true, () -> true, () -> false, () -> false, null);

        service.sendDropFiles(List.of(newDropFile()));

        assertEquals(1, protocol.sent.size());
        assertEquals(1, bus.transferCompleteCount);
        assertFalse(protocol.sent.get(0).exists(), "temp archive cleaned up");
    }

    @Test
    void sendDropFilesOmitsTheErrorAfterTeardown() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        AtomicBoolean running = new AtomicBoolean(true);
        protocol.sendFailure = new IOException("port gone");
        protocol.onSend = () -> running.set(false);
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                new FileDropService(
                        protocol, bus, running::get, () -> true, () -> false, () -> false, null);

        service.sendDropFiles(List.of(newDropFile()));

        assertTrue(bus.errors.isEmpty());
        assertEquals(1, bus.refreshCount);
        assertEquals(0, bus.transferCompleteCount);
    }

    // ========== receive path ==========

    @Test
    void handleIncomingDropFileIgnoresNullMessage() {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, "dl-null");

        service.handleIncomingDropFile(null);

        assertTrue(bus.events.isEmpty());
        assertEquals(0, protocol.ackCount);
    }

    @Test
    void handleIncomingDropFileValidatesFilenameAndSizeHeader() {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, "dl-validate");

        service.handleIncomingDropFile(new SyncProtocol.Message("DROP_FILE", new String[0]));
        service.handleIncomingDropFile(new SyncProtocol.Message("DROP_FILE", new String[] {"  "}));
        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt", "abc"}));
        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt", "-5"}));

        assertTrue(bus.errors.contains("Dropped file transfer failed: no filename"));
        assertTrue(bus.errors.stream().anyMatch(e -> e.contains("invalid size header 'abc'")));
        assertTrue(bus.errors.stream().anyMatch(e -> e.contains("negative size header -5")));
        assertEquals(0, protocol.ackCount, "nothing may be acknowledged for a rejected header");
        assertTrue(bus.received.isEmpty());
    }

    @Test
    void handleIncomingDropFileSanitizesAndReceivesPlainFile() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        File downloads = tempDir.resolve("dl-plain").toFile();
        Files.createDirectories(downloads.toPath());
        FileDropService service = receiveService(protocol, bus, flushes, () -> true, downloads);

        service.handleIncomingDropFile(
                new SyncProtocol.Message(
                        "DROP_FILE", new String[] {"../dir\\report.txt", "", "true", "false"}));

        assertEquals("report.txt", protocol.receivedFileName);
        assertEquals(-1, protocol.receivedExpectedSize, "blank size header means unknown size");
        assertTrue(protocol.receivedCompressed);
        assertEquals(downloads, protocol.receivedDir);
        assertEquals(1, protocol.ackCount);
        assertEquals(1, bus.received.size());
        assertEquals("report.txt", bus.received.get(0).getFileName());
        assertFalse(bus.received.get(0).isUnpackedArchive());
        assertTrue(bus.logs.stream().anyMatch(l -> l.startsWith("Dropped file received: ")));
        assertEquals(1, bus.transferCompleteCount);
        assertEquals(1, flushes.get());
        assertTrue(bus.errors.isEmpty());
    }

    @Test
    void handleIncomingDropFileReportsMissingDownloadsFolder() {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, (File) null);

        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertTrue(
                bus.errors.contains(
                        "Dropped file transfer failed: unable to resolve Downloads folder"));
        assertEquals(0, protocol.ackCount);
    }

    @Test
    void handleIncomingDropFileRejectsConcurrentTransfer() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, "dl-busy");
        setTransferInProgress(service, true);

        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertTrue(bus.errors.contains("Dropped file transfer is already running"));
        assertEquals(0, protocol.ackCount);
    }

    @Test
    void handleIncomingDropFileUnpacksReceivedArchive() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        File downloads = tempDir.resolve("dl-unpack").toFile();
        Files.createDirectories(downloads.toPath());
        File zip = tempDir.resolve("bundle.zip").toFile();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("inner.txt"));
            out.write("inside".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        protocol.receiveResult = zip;
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, downloads);

        service.handleIncomingDropFile(
                new SyncProtocol.Message(
                        "DROP_FILE", new String[] {"bundle.zip", "100", "false", "true"}));

        assertFalse(zip.exists(), "received archive is removed after extraction");
        assertEquals("inside", Files.readString(downloads.toPath().resolve("bundle/inner.txt")));
        assertEquals(1, bus.received.size());
        assertTrue(bus.received.get(0).isUnpackedArchive());
        assertEquals("bundle", bus.received.get(0).getFileName());
        assertTrue(bus.logs.stream().anyMatch(l -> l.startsWith("Dropped folder received: ")));
        assertEquals(1, bus.transferCompleteCount);
        assertTrue(bus.errors.isEmpty());
    }

    @Test
    void handleIncomingDropFileKeepsArchiveWhenExtractionFails() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        File downloads = tempDir.resolve("dl-badzip").toFile();
        Files.createDirectories(downloads.toPath());
        File evil = tempDir.resolve("evil.zip").toFile();
        // A traversing entry makes extraction throw after the archive arrived intact.
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(evil))) {
            out.putNextEntry(new ZipEntry("../escape.txt"));
            out.write("payload".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        protocol.receiveResult = evil;
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, downloads);

        service.handleIncomingDropFile(
                new SyncProtocol.Message(
                        "DROP_FILE", new String[] {"evil.zip", "100", "false", "true"}));

        assertTrue(evil.exists(), "failed archive is kept for manual recovery");
        assertTrue(
                bus.errors.stream()
                        .anyMatch(
                                e ->
                                        e.startsWith(
                                                "Failed to unpack the dropped archive (kept at ")));
        assertTrue(bus.received.isEmpty());
        assertEquals(1, bus.transferCompleteCount, "the wire transfer itself succeeded");
    }

    @Test
    void handleIncomingDropFileReportsWhenArchiveCannotBeDeleted() throws Exception {
        StubDropProtocol protocol = new StubDropProtocol();
        RecordingBus bus = new RecordingBus();
        File downloads = tempDir.resolve("dl-lockedzip").toFile();
        Files.createDirectories(downloads.toPath());
        File zip = tempDir.resolve("locked.zip").toFile();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("inner.txt"));
            out.write("inside".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        protocol.receiveResult = zip;
        FileDropService service =
                receiveService(protocol, bus, new AtomicInteger(), () -> true, downloads);

        // Holding the archive open blocks deletion on Windows; platforms that allow deleting an
        // open file simply take the other branch, so only the delivered folder is asserted.
        try (FileInputStream heldOpen = new FileInputStream(zip)) {
            service.handleIncomingDropFile(
                    new SyncProtocol.Message(
                            "DROP_FILE", new String[] {"locked.zip", "0", "false", "true"}));
        }

        assertEquals(1, bus.received.size());
        assertTrue(bus.received.get(0).isUnpackedArchive());
        assertTrue(bus.errors.isEmpty());
    }

    @Test
    void handleIncomingDropFileTreatsPeerCancelAsBenign() {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.receiveFailure = new TransferCancelledException("cancelled by receiver");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = receiveService(protocol, bus, flushes, () -> true, "dl-cancel");

        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertTrue(bus.logs.contains("cancelled by receiver"));
        assertTrue(bus.errors.isEmpty());
        assertEquals(1, bus.refreshCount);
        assertEquals(0, bus.transferCompleteCount);
        assertEquals(1, flushes.get());
        assertFalse(service.isTransferInProgress());
    }

    @Test
    void handleIncomingDropFileReportsReceiveFailure() {
        StubDropProtocol protocol = new StubDropProtocol();
        protocol.receiveFailure = new IOException("line noise");
        RecordingBus bus = new RecordingBus();
        AtomicInteger flushes = new AtomicInteger();
        FileDropService service = receiveService(protocol, bus, flushes, () -> true, "dl-io");

        service.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertTrue(bus.errors.contains("Failed to receive dropped file: line noise"));
        assertEquals(1, bus.refreshCount);
        assertEquals(0, bus.transferCompleteCount);
        assertEquals(1, flushes.get());
    }

    @Test
    void handleIncomingDropFileHandlesTeardownAndNullFlushCallback() throws Exception {
        StubDropProtocol teardownProtocol = new StubDropProtocol();
        AtomicBoolean running = new AtomicBoolean(true);
        teardownProtocol.receiveFailure = new IOException("port gone");
        teardownProtocol.onReceive = () -> running.set(false);
        RecordingBus teardownBus = new RecordingBus();
        File dl = tempDir.resolve("dl-teardown").toFile();
        Files.createDirectories(dl.toPath());
        FileDropService teardownService =
                new FixedDownloadsDropService(
                        teardownProtocol,
                        teardownBus,
                        running::get,
                        () -> true,
                        () -> false,
                        () -> false,
                        () -> {},
                        dl);

        teardownService.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertTrue(teardownBus.errors.isEmpty(), "late failure after teardown must be silent");
        assertEquals(1, teardownBus.refreshCount);

        StubDropProtocol nullCallbackProtocol = new StubDropProtocol();
        RecordingBus nullCallbackBus = new RecordingBus();
        File dl2 = tempDir.resolve("dl-nullcb").toFile();
        Files.createDirectories(dl2.toPath());
        FileDropService nullCallbackService =
                new FixedDownloadsDropService(
                        nullCallbackProtocol,
                        nullCallbackBus,
                        () -> true,
                        () -> true,
                        () -> false,
                        () -> false,
                        null,
                        dl2);

        nullCallbackService.handleIncomingDropFile(
                new SyncProtocol.Message("DROP_FILE", new String[] {"a.txt"}));

        assertEquals(1, nullCallbackBus.transferCompleteCount);
        assertEquals(1, nullCallbackBus.received.size());
    }

    // ========== Downloads directory resolution ==========

    @Test
    void getDownloadsDirectoryPrefersExplicitDownloadsFolder(@TempDir Path home) throws Exception {
        Path downloads = Files.createDirectories(home.resolve("Downloads"));
        withLinuxHome(
                home,
                () -> {
                    try {
                        assertEquals(
                                downloads.toFile().getCanonicalFile(),
                                newPlainDropService().getDownloadsDirectory().getCanonicalFile());
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                });
    }

    @Test
    void getDownloadsDirectoryReadsXdgUserDirsConfig(@TempDir Path home) throws Exception {
        Path downloads = Files.createDirectories(home.resolve("dl"));
        Path config = Files.createDirectories(home.resolve(".config"));
        Files.writeString(
                config.resolve("user-dirs.dirs"),
                "# comment\nXDG_DESKTOP_DIR=\"$HOME/Desktop\"\nXDG_DOWNLOAD_DIR=\"$HOME/dl\"\n");

        withLinuxHome(
                home,
                () -> {
                    try {
                        assertEquals(
                                downloads.toFile().getCanonicalFile(),
                                newPlainDropService().getDownloadsDirectory().getCanonicalFile());
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                });
    }

    @Test
    void getDownloadsDirectoryFallsBackToHome(@TempDir Path home) {
        withLinuxHome(
                home,
                () -> {
                    try {
                        assertEquals(
                                home.toFile().getCanonicalFile(),
                                newPlainDropService().getDownloadsDirectory().getCanonicalFile(),
                                "no Downloads folder and no xdg config: the home directory wins");
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                });
    }

    @Test
    void getXdgDownloadsDirectoryHandlesUnquotedMissingAndBlankValues(@TempDir Path home)
            throws Exception {
        FileDropService service = newPlainDropService();
        assertNull(service.getXdgDownloadsDirectory(home.toFile()), "no config file");
        Path xdgAsDirectory = Files.createDirectories(home.resolve(".config/user-dirs.dirs"));
        assertNull(service.getXdgDownloadsDirectory(home.toFile()), "directory is not a file");
        Files.delete(xdgAsDirectory);

        Path config = Files.createDirectories(home.resolve(".config"));
        Path dl = Files.createDirectories(home.resolve("dl2"));
        Path dirs = config.resolve("user-dirs.dirs");

        Files.writeString(dirs, "XDG_DOWNLOAD_DIR=$HOME/dl2\n");
        assertEquals(
                dl.toFile().getCanonicalFile(),
                service.getXdgDownloadsDirectory(home.toFile()).getCanonicalFile());

        Files.writeString(dirs, "XDG_DOWNLOAD_DIR=\"$HOME/missing\"\n");
        assertNull(service.getXdgDownloadsDirectory(home.toFile()), "missing target is skipped");

        Files.writeString(dirs, "XDG_DOWNLOAD_DIR=\"\"\n");
        assertNull(service.getXdgDownloadsDirectory(home.toFile()), "blank target is skipped");

        Files.writeString(dirs, "XDG_DESKTOP_DIR=\"$HOME/Desktop\"\n");
        assertNull(service.getXdgDownloadsDirectory(home.toFile()), "no download line");
    }

    @Test
    void decodeXdgDirectoryValueHandlesQuotesHomeAndPlainValues() {
        FileDropService service = newPlainDropService();
        File home = tempDir.resolve("xdg-home").toFile();
        String homeDl = new File(home, "/dl").getAbsolutePath();

        assertEquals("", service.decodeXdgDirectoryValue(null, home));
        assertEquals("", service.decodeXdgDirectoryValue("   ", home));
        assertEquals("/opt/dl", service.decodeXdgDirectoryValue("/opt/dl", home));
        assertEquals("\"", service.decodeXdgDirectoryValue("\"", home));
        assertEquals(homeDl, service.decodeXdgDirectoryValue("\"$HOME/dl\"", home));
        assertEquals(homeDl, service.decodeXdgDirectoryValue("$HOME/dl", home));
    }

    @Test
    void looksLikeDownloadsFolderMatchesCaseInsensitiveNames() {
        FileDropService service = newPlainDropService();
        File base = tempDir.toFile();

        assertFalse(service.looksLikeDownloadsFolder(null));
        assertTrue(service.looksLikeDownloadsFolder(new File(base, "Downloads")));
        assertTrue(service.looksLikeDownloadsFolder(new File(base, "Download")));
        assertTrue(service.looksLikeDownloadsFolder(new File(base, "downloads")));
        assertFalse(service.looksLikeDownloadsFolder(new File(base, "Documents")));
    }

    @Test
    void resolveExplicitDownloadsRequiresADirectoryNamedDownloads(@TempDir Path home)
            throws Exception {
        FileDropService service = newPlainDropService();
        Path realHome = Files.createDirectories(home.resolve("home1"));
        assertNull(service.resolveExplicitDownloads(realHome.toFile()));

        Path downloads = Files.createDirectories(realHome.resolve("Downloads"));
        assertEquals(downloads.toFile(), service.resolveExplicitDownloads(realHome.toFile()));

        Path fileHome = Files.createDirectories(home.resolve("home2"));
        Files.writeString(fileHome.resolve("Downloads"), "not a dir");
        assertNull(
                service.resolveExplicitDownloads(fileHome.toFile()),
                "a regular file named Downloads is not a folder");
    }

    @Test
    void getWindowsKnownDownloadsDirectoryReturnsNullOnNonWindows(@TempDir Path home) {
        withLinuxHome(
                home, () -> assertNull(newPlainDropService().getWindowsKnownDownloadsDirectory()));
    }

    @Test
    void getWindowsKnownDownloadsDirectoryReturnsExistingDirectoryOrNull() {
        File result = newPlainDropService().getWindowsKnownDownloadsDirectory();
        if (result != null) {
            assertTrue(result.isDirectory(), "a resolved known folder must be a directory");
        }
    }

    @Test
    void parseKnownFolderFromRegLineParsesRegistryOutput() {
        FileDropService service = newPlainDropService();

        assertNull(service.parseKnownFolderFromRegLine(null));
        assertNull(service.parseKnownFolderFromRegLine("   "));
        assertNull(service.parseKnownFolderFromRegLine("Some other value REG_SZ C:\\Temp"));

        String literal = "{374DE290-123F-4565-9164-39C4925E467B}    REG_SZ    C:\\Temp\\Downloads";
        assertEquals(new File("C:\\Temp\\Downloads"), service.parseKnownFolderFromRegLine(literal));

        String lowerGuid = "{374de290-123f-4565-9164-39c4925e467b}    REG_EXPAND_SZ    D:\\DL";
        assertEquals(new File("D:\\DL"), service.parseKnownFolderFromRegLine(lowerGuid));

        String unknownEnv =
                "{374DE290-123F-4565-9164-39C4925E467B}    REG_EXPAND_SZ    %NO_SUCH_ENV_FOR_TEST%\\x";
        assertEquals(
                new File("%NO_SUCH_ENV_FOR_TEST%\\x"),
                service.parseKnownFolderFromRegLine(unknownEnv));

        String sysRoot = System.getenv("SystemRoot");
        if (sysRoot != null) {
            String withEnv =
                    "{374DE290-123F-4565-9164-39C4925E467B}    REG_EXPAND_SZ    %SystemRoot%\\Downloads";
            assertEquals(
                    new File(sysRoot + "\\Downloads"),
                    service.parseKnownFolderFromRegLine(withEnv));
        }
    }

    @Test
    void expandEnvironmentVariablesReplacesKnownAndKeepsUnknownVariables() {
        FileDropService service = newPlainDropService();

        assertEquals("plain", service.expandEnvironmentVariables("plain"));
        assertEquals("abc%def", service.expandEnvironmentVariables("abc%def"));
        assertEquals("a%%b", service.expandEnvironmentVariables("a%%b"));
        assertEquals("%NOPE_XYZ_123%", service.expandEnvironmentVariables("%NOPE_XYZ_123%"));
        String sysRoot = System.getenv("SystemRoot");
        if (sysRoot != null) {
            assertEquals(sysRoot + "\\x", service.expandEnvironmentVariables("%SystemRoot%\\x"));
            assertEquals(
                    sysRoot + "/" + sysRoot,
                    service.expandEnvironmentVariables("%SystemRoot%/%SystemRoot%"));
        }
    }

    @Test
    void sanitizeFileNameStripsPathsAndDangerousCharacters() {
        assertEquals("file", FileDropService.sanitizeFileName(null));
        assertEquals("file", FileDropService.sanitizeFileName("   "));
        assertEquals("report.txt", FileDropService.sanitizeFileName("../dir\\report.txt"));
        assertEquals("passwd", FileDropService.sanitizeFileName("/etc/passwd"));
        assertEquals("dir_", FileDropService.sanitizeFileName("dir/"));
        assertEquals("a_b_c_.txt", FileDropService.sanitizeFileName("a:b*c?.txt"));
    }

    // ========== helpers ==========

    private FixedDownloadsDropService receiveService(
            StubDropProtocol protocol,
            RecordingBus bus,
            AtomicInteger flushes,
            BooleanSupplier running,
            String downloadsName) {
        File downloads = downloadsName == null ? null : tempDir.resolve(downloadsName).toFile();
        return receiveService(protocol, bus, flushes, running, downloads);
    }

    private FixedDownloadsDropService receiveService(
            StubDropProtocol protocol,
            RecordingBus bus,
            AtomicInteger flushes,
            BooleanSupplier running,
            File downloads) {
        if (downloads != null) {
            downloads.mkdirs();
        }
        return new FixedDownloadsDropService(
                protocol,
                bus,
                running,
                () -> true,
                () -> false,
                () -> false,
                flushes::incrementAndGet,
                downloads);
    }

    private FileDropService newPlainDropService() {
        return new FileDropService(
                new StubDropProtocol(),
                new RecordingBus(),
                () -> true,
                () -> true,
                () -> false,
                () -> false,
                null);
    }

    private static void withLinuxHome(Path home, Runnable body) {
        String oldOs = System.getProperty("os.name");
        String oldHome = System.getProperty("user.home");
        try {
            System.setProperty("os.name", "Linux");
            System.setProperty("user.home", home.toString());
            body.run();
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("user.home", oldHome);
        }
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static void setTransferInProgress(FileDropService service, boolean value)
            throws Exception {
        java.lang.reflect.Field f = FileDropService.class.getDeclaredField("transferInProgress");
        f.setAccessible(true);
        ((AtomicBoolean) f.get(service)).set(value);
    }
}
