package com.filesync.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Transfer cancellation as the two peers experience it on the wire.
 *
 * <p>The field failure these tests pin down: a user cancel while blocks were in flight left the
 * receiver reading the cancel frame as block data ("too many errors"); its parked receive then kept
 * the XMODEM gate - and with it the heartbeat liveness check - occupied for half a minute, the link
 * was declared lost, and both ends needed a manual reconnect. The contract asserted here is that a
 * cancel is recognised as a cancel, that an idle peer's control frames never keep a receive alive,
 * and that the cancel notification cannot be interleaved into another writer's bytes.
 */
class SyncProtocolTransferCancelTest {

    @TempDir java.nio.file.Path tempDir;

    private static final byte[] CANCEL_FRAME = "[[SYNC:CANCEL]]\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HEARTBEAT_FRAME =
            "[[SYNC:HEARTBEAT]]\n".getBytes(StandardCharsets.UTF_8);

    @Test
    @Timeout(20)
    void aCancelFrameEndingAReceiveIsReportedAsAPeerCancel() {
        // The sender's cancel notification is an interleaved [[SYNC:CANCEL]] frame, not only a bare
        // CAN byte: it can land exactly at the receiver's block-header position. It must abort the
        // session as a peer cancel - immediately, and without a single NAK whose reply the
        // cancelling sender would read as a block acknowledgement.
        RecordingSerialPortManager port = new RecordingSerialPortManager(CANCEL_FRAME);
        SyncProtocol protocol = new SyncProtocol(port);

        long startedAt = System.currentTimeMillis();
        IOException failure =
                assertThrows(
                        TransferCancelledException.class,
                        () -> protocol.receiveBatch(1024, 1, null, tempDir.toFile()));
        long elapsedMs = System.currentTimeMillis() - startedAt;

        assertTrue(
                failure.getMessage().contains("cancelled by sender"),
                "the cancel must be named as such: " + failure.getMessage());
        assertTrue(
                elapsedMs < 2_000,
                "the abort must be immediate, not a retry-exhaustion timeout: " + elapsedMs + "ms");
        assertEquals(
                0,
                countWrites(port.writes, new byte[] {XModemTransfer.NAK}),
                "a cancel frame is not garbage a receiver should NAK");
        assertFalse(
                protocol.isXmodemInProgress(),
                "the XMODEM gate must be released so heartbeats resume");
    }

    @Test
    @Timeout(30)
    void anIdlePeersHeartbeatsAbortAStalledReceiveInsteadOfSustainingIt() {
        // A sender that died (or was cancelled) mid-transfer leaves the receiver's receive parked
        // on a quiet line. Once the peer is back to idle it sends heartbeats: they are proof that
        // no block is coming, so the receive must give up instead of holding the XMODEM gate - and
        // the heartbeat liveness check that comes with it - until a long timeout expires.
        RecordingSerialPortManager port =
                new RecordingSerialPortManager(concat(HEARTBEAT_FRAME, HEARTBEAT_FRAME));
        SyncProtocol protocol = new SyncProtocol(port);

        long startedAt = System.currentTimeMillis();
        IOException failure =
                assertThrows(
                        IOException.class,
                        () -> protocol.receiveBatch(1024, 1, null, tempDir.toFile()));
        long elapsedMs = System.currentTimeMillis() - startedAt;

        assertFalse(
                failure instanceof TransferCancelledException,
                "a stalled peer is a failed receive, not a deliberate cancel");
        assertTrue(
                failure.getMessage().contains("no longer sending blocks"),
                "the abort must name the stalled sender: " + failure.getMessage());
        assertTrue(
                elapsedMs < 5_000,
                "two idle heartbeats must be enough to decide: " + elapsedMs + "ms");
        assertEquals(
                0,
                countWrites(port.writes, new byte[] {XModemTransfer.ACK}),
                "an idle peer's heartbeat must never be acknowledged as a block boundary");
        assertTrue(
                countWrites(port.writes, new byte[] {XModemTransfer.CAN}) > 0,
                "the sender must still be told to stop");
        assertFalse(protocol.isXmodemInProgress(), "the gate must be released on the way out");
    }

    @Test
    @Timeout(30)
    void theCancelNotificationNeverInterleavesWithAnotherWritersBytes() throws Exception {
        // The field log shows the smoking gun: "Failed to send cancel notification to remote: The
        // write operation timed out before all data was written" - the cancel was written by the
        // UI thread straight into the middle of a block the transfer thread was writing. Bytes
        // from two writers must never mix, no matter which thread cancels.
        OverlapDetectingSerialPortManager port = new OverlapDetectingSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(port);
        int rounds = 60;
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean failed = new AtomicBoolean();
        Runnable canceller =
                () -> {
                    await(start);
                    for (int i = 0; i < rounds; i++) {
                        try {
                            protocol.sendTransferCancel();
                        } catch (IOException e) {
                            failed.set(true);
                        }
                    }
                };
        Runnable commander =
                () -> {
                    await(start);
                    for (int i = 0; i < rounds; i++) {
                        try {
                            protocol.sendCommand(SyncProtocol.CMD_HEARTBEAT);
                        } catch (IOException e) {
                            failed.set(true);
                        }
                    }
                };

        Thread cancelThread = new Thread(canceller, "cancel-writer");
        Thread commandThread = new Thread(commander, "command-writer");
        cancelThread.start();
        commandThread.start();
        start.countDown();
        cancelThread.join(20_000);
        commandThread.join(20_000);

        assertFalse(cancelThread.isAlive(), "the cancel writer must not block");
        assertFalse(commandThread.isAlive(), "the command writer must not block");
        assertFalse(failed.get(), "no write may fail on a healthy scripted port");
        assertFalse(port.sawOverlap.get(), "two writers interleaved their bytes on the wire");
        assertEquals(
                rounds * 2,
                port.canBytes,
                "every cancel writes exactly two CAN bytes for the XMODEM layer");
        assertEquals(
                rounds * 2,
                port.lineWrites,
                "each round must put exactly one cancel line and one heartbeat line whole on the"
                        + " wire");
        assertTrue(port.sawCancelLine, "the control-plane cancel must reach the wire");
    }

    @Test
    void transferCancelStaysSilentWhenThePortSessionChanged() {
        // An old session's late cleanup must not put CAN/CMD_CANCEL into the reopened port.
        RecordingSerialPortManager port = new RecordingSerialPortManager(new byte[0]);
        SyncProtocol protocol = new SyncProtocol(port);
        port.simulateReconnect();

        try {
            protocol.sendTransferCancel();
        } catch (IOException e) {
            throw new AssertionError(
                    "a stale cancel must stay silent rather than surface an error", e);
        }

        assertTrue(
                port.writes.isEmpty(),
                "no cancel bytes may be written into the new port session: " + port.writes.size());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int countWrites(List<byte[]> writes, byte[] expected) {
        int count = 0;
        for (byte[] write : writes) {
            if (java.util.Arrays.equals(write, expected)) {
                count++;
            }
        }
        return count;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /** Port manager that serves a fixed byte script and records every write as one call. */
    private static class RecordingSerialPortManager extends SerialPortManager {
        protected final ArrayDeque<Integer> reads = new ArrayDeque<>();
        protected final List<byte[]> writes = new CopyOnWriteArrayList<>();

        RecordingSerialPortManager(byte[] script) {
            for (byte b : script) {
                reads.add(b & 0xFF);
            }
        }

        void simulateReconnect() {
            bumpSessionEpoch();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return reads.size();
        }

        @Override
        public int read() {
            Integer b = reads.poll();
            return b == null ? -1 : b;
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
        }

        @Override
        public void clearInputBuffer() {
            // The script stands in for bytes already on the wire; purging it would only erase the
            // test's input, not bytes the driver has not delivered yet.
        }
    }

    /**
     * Records whether two threads were ever inside a write at the same time, which is exactly what
     * the real driver cannot survive: its OutputStream keeps per-call state, so a second writer
     * that enters mid-write corrupts both calls (the field log's write timeout).
     */
    private static final class OverlapDetectingSerialPortManager
            extends RecordingSerialPortManager {
        final AtomicBoolean sawOverlap = new AtomicBoolean();
        final AtomicBoolean insideWrite = new AtomicBoolean();
        volatile boolean sawCancelLine;
        volatile int canBytes;
        volatile int lineWrites;

        OverlapDetectingSerialPortManager() {
            super(new byte[0]);
        }

        @Override
        public void write(int b) {
            enterWrite();
            try {
                if ((b & 0xFF) == (XModemTransfer.CAN & 0xFF)) {
                    canBytes++;
                }
            } finally {
                exitWrite();
            }
        }

        @Override
        public void write(byte[] data) {
            enterWrite();
            try {
                lineWrites++;
                if (new String(data, StandardCharsets.UTF_8)
                        .contains("SYNC:" + SyncProtocol.CMD_CANCEL)) {
                    sawCancelLine = true;
                }
            } finally {
                exitWrite();
            }
        }

        @Override
        public void writeLine(String line) {
            write((line + "\n").getBytes(StandardCharsets.UTF_8));
        }

        private void enterWrite() {
            if (!insideWrite.compareAndSet(false, true)) {
                sawOverlap.set(true);
            }
            // Widen the window so an unsynchronised writer reliably lands in the middle.
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void exitWrite() {
            insideWrite.set(false);
        }
    }
}
