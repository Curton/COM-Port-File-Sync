package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.protocol.FileWriteException;
import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for the XMODEM content-transfer entry points on {@link SyncProtocol}: {@link
 * SyncProtocol#sendFileContentViaXmodem(byte[], int)} and {@link
 * SyncProtocol#receiveFileContentViaXmodem(int)}.
 *
 * <p>These methods wrap a real {@link com.filesync.serial.XModemTransfer} and use long handshake
 * timeouts, so a full successful transfer is integration-level. Here we cover the entry sequencing
 * and the critical invariant that the {@code xmodemInProgress} flag is always reset (even when the
 * underlying transfer throws), so the manager's listen loop is never permanently gated off.
 */
class SyncProtocolXmodemContentTest {

    @TempDir java.nio.file.Path tempDir;

    // ========== receiveFile write failures (locked target) ==========

    @Test
    void receiveFile_writeFailure_throwsFileWriteExceptionWithPayload() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        byte[] payload = "payload".getBytes(StandardCharsets.UTF_8);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(payload));
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        List<String> confirmations = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);
        protocol.setTransferConfirmedHandler((path, md5, size) -> confirmations.add(path));

        File extractDir = tempDir.toFile();
        // A directory at the target path makes FileOutputStream fail on every platform, which is
        // how a file locked by another program surfaces on Windows.
        new File(extractDir, "locked.txt").mkdirs();

        FileWriteException thrown =
                assertThrows(
                        FileWriteException.class,
                        () ->
                                protocol.receiveFile(
                                        extractDir,
                                        "locked.txt",
                                        payload.length,
                                        false,
                                        42L,
                                        null));

        assertEquals("locked.txt", thrown.getRelativePath(), "Exception must carry the path");
        assertEquals(
                "payload",
                new String(thrown.getData(), StandardCharsets.UTF_8),
                "Exception must carry the received payload for a later retry");
        assertEquals(42L, thrown.getLastModified(), "Exception must carry the sender timestamp");
        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be reset after a write failure");
        // A locked target must be reported through the write-failed handler (path only) and must
        // never be confirmed as transferred.
        assertEquals(
                List.of("locked.txt"),
                writeFailures,
                "the write failure must be reported through the write-failed handler");
        assertTrue(confirmations.isEmpty(), "a failed write confirms nothing");
    }

    @Test
    void receiveFile_xmodemFailure_stillThrowsPlainIOException() {
        FailingXmodemSerialPort serial = new FailingXmodemSerialPort();
        SyncProtocol protocol = new SyncProtocol(serial);

        File extractDir = tempDir.toFile();
        extractDir.mkdirs();

        IOException thrown =
                assertThrows(
                        IOException.class,
                        () -> protocol.receiveFile(extractDir, "a.txt", 7, false, 0L, null));

        assertFalse(
                thrown instanceof FileWriteException,
                "XMODEM/communication failures must stay plain IOExceptions so the listener"
                        + " tears down the connection as before");
    }

    @Test
    void sendFileContentViaXmodem_resetsInProgressFlagWhenXmodemFails() throws IOException {
        FailingXmodemSerialPort serial = new FailingXmodemSerialPort();
        // The ACK waited for between the FILE_CONTENT_XFER announcement and the XMODEM send.
        serial.enqueueLine("[[SYNC:ACK]]");
        SyncProtocol protocol = new SyncProtocol(serial);

        // The XMODEM send itself fails on the stub; only the announcement frame matters here. The
        // announced size (70000) deliberately differs from the buffer length (8) so the frame
        // proves the size parameter - not the actual payload length - is what gets announced.
        assertThrows(
                IOException.class, () -> protocol.sendFileContentViaXmodem(new byte[8], 70000));

        // The error must propagate (from the simulated read failure during handshake), and the
        // announcement command must have been written before the failure.
        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be reset even when the XMODEM send fails");
        assertTrue(
                serial.getWrittenLines().stream().anyMatch(l -> l.contains("FILE_CONTENT_XFER")),
                "sendFileContentViaXmodem should announce the transfer before sending");
        // FileSyncManager.fetchRemoteFileContent parses the size from parameter index 0, so the
        // announcement must carry it as the sole first parameter. A frame like
        // "[[SYNC:FILE_CONTENT_XFER:<path>:70000]]" would break the requester.
        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:FILE_CONTENT_XFER:70000]]"),
                "Announcement must carry the file size as the sole first parameter (index 0)");
    }

    @Test
    void receiveFileContentViaXmodem_resetsInProgressFlagWhenXmodemFails() throws IOException {
        FailingXmodemSerialPort serial = new FailingXmodemSerialPort();
        SyncProtocol protocol = new SyncProtocol(serial);

        assertThrows(IOException.class, () -> protocol.receiveFileContentViaXmodem(64));

        // sendAck() is written (writeLine, overridden), then xmodem.receive attempts the handshake
        // whose first action (write 'C') fails because the stub has no real output stream.
        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be reset even when the XMODEM receive fails");
        assertTrue(
                serial.getWrittenLines().stream().anyMatch(l -> l.contains("ACK")),
                "receiveFileContentViaXmodem should send an ACK before receiving");
    }

    // ========== Remote log transfer entry points ==========

    @Test
    void sendLogCommands_writeExactFrames() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        protocol.sendCommand(SyncProtocol.CMD_LOG_REQ);
        protocol.sendLogMarkerRequest();
        protocol.sendLogData("QUJD");

        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:LOG_REQ]]"),
                "the LOG_REQ command must be written as a bare LOG_REQ frame");
        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:LOG_MARKER_REQ]]"),
                "sendLogMarkerRequest must write a bare LOG_MARKER_REQ frame");
        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:LOG_DATA:QUJD]]"),
                "sendLogData must carry the base64 log as the sole parameter");
    }

    @Test
    void sendLogViaXmodem_success_announcesAckAndTransfers() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        // Scripted peer: ACK the LOG_XFER announcement, then handshake with 'C' and ACK the single
        // 128-byte SOH block and the EOT. The drain steps (extra handshake char, stale pre-block
        // char) consume the middle ACKs.
        serial.feedLine("[[SYNC:ACK]]");
        serial.feedBytes(
                new byte[] {
                    XModemTransfer.C,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK
                });
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] data = "log text".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        protocol.sendLogViaXmodem(data, data.length);

        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:LOG_XFER:" + data.length + "]]"),
                "sendLogViaXmodem must announce the exact size as its sole parameter");
        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be cleared after a successful send");
    }

    @Test
    void sendLogViaXmodem_failure_resetsFlagAndThrows() throws IOException {
        FailingXmodemSerialPort serial = new FailingXmodemSerialPort();
        // The ACK waited for between the LOG_XFER announcement and the XMODEM send.
        serial.enqueueLine("[[SYNC:ACK]]");
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] data = "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> protocol.sendLogViaXmodem(data, data.length));

        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be reset even when the log XMODEM send fails");
        assertTrue(
                serial.getWrittenLines().stream().anyMatch(l -> l.contains("LOG_XFER")),
                "sendLogViaXmodem should announce the transfer before sending");
    }

    @Test
    void sendLogViaXmodem_failure_whenPeerRejectsBlock_throwsWithDetail() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        // Scripted peer: ACK the LOG_XFER announcement, then handshake with 'C'. Each drain step
        // (extra handshake char, stale pre-block char) consumes one non-C/NAK byte, so the third
        // CAN is what readByteWithTimeout sees as the block response, failing sendBlock. A CAN
        // block response is a deliberate peer cancel and must surface as such.
        serial.feedLine("[[SYNC:ACK]]");
        serial.feedBytes(
                new byte[] {
                    XModemTransfer.C, XModemTransfer.CAN, XModemTransfer.CAN, XModemTransfer.CAN
                });
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] data = "log text".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        IOException thrown =
                assertThrows(IOException.class, () -> protocol.sendLogViaXmodem(data, data.length));

        assertTrue(
                thrown instanceof TransferCancelledException,
                "a CAN block response is a deliberate peer cancel: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("cancelled by receiver"));
        assertFalse(
                protocol.isXmodemInProgress(),
                "xmodemInProgress must be reset even when the log XMODEM send fails");
        assertTrue(
                serial.getWrittenLines().contains("[[SYNC:LOG_XFER:" + data.length + "]]"),
                "sendLogViaXmodem must announce the transfer before sending");
    }

    /**
     * A {@link SerialPortManager} stub with no real streams. The scripted frames are served byte by
     * byte - the command reader takes a frame apart byte by byte - and once they are gone the read
     * throws, which is what breaks the XMODEM handshake read; {@link #write(int)} is intentionally
     * <em>not</em> overridden so the base implementation throws because no output stream exists
     * (failing the receive-side handshake write). {@link #available()} always reports data so the
     * read paths are entered immediately.
     */
    private static final class FailingXmodemSerialPort extends SerialPortManager {
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final ConcurrentLinkedQueue<Byte> readQueue = new ConcurrentLinkedQueue<>();
        private final List<String> written = new CopyOnWriteArrayList<>();

        void enqueueLine(String line) {
            for (byte b : (line + "\n").getBytes(StandardCharsets.UTF_8)) {
                readQueue.add(b);
            }
        }

        List<String> getWrittenLines() {
            return written;
        }

        @Override
        public boolean isOpen() {
            return open.get();
        }

        @Override
        public void close() {
            open.set(false);
        }

        @Override
        public String getPortName() {
            return "TEST";
        }

        @Override
        public int available() {
            return 1; // Always "data available" so XMODEM read attempts a single-byte read.
        }

        @Override
        public int read() throws IOException {
            Byte b = readQueue.poll();
            if (b == null) {
                throw new IOException("simulated read failure");
            }
            return b & 0xFF;
        }

        @Override
        public String readLine(int timeoutMs) throws IOException {
            StringBuilder line = new StringBuilder();
            while (true) {
                Byte b = readQueue.poll();
                if (b == null) {
                    throw new IOException("no scripted line available");
                }
                if (b == '\n') {
                    return line.toString();
                }
                if (b != '\r') {
                    line.append((char) (int) b);
                }
            }
        }

        @Override
        public void writeLine(String line) {
            written.add(line);
        }

        @Override
        public void clearInputBuffer() {
            // No-op: no real input stream to drain.
        }
    }
}
