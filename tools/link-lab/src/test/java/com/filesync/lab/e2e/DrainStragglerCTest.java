package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.port.DuplexLink;
import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression pin for the XMODEM handshake drain pause. The drain exists to absorb a receiver 'C'
 * straggler - a 'C' written but not yet delivered when the sender's handshake completed - so it
 * cannot be mistaken for a block response. 8670fca shrank the pause to a 20ms quiet window; the
 * fixed pause is back at 50ms, and the mid-band case below is what distinguishes the two: a
 * straggler landing inside the pause is swept away, one landing after it costs exactly one
 * duplicate-block re-send, which the real receiver ACKs without saving. Session survival is not the
 * observable - both windows deliver intact data - the packet count is.
 *
 * <p>The pause is adaptive per connection: every connection's first session waits it out, later
 * sessions skip it after one clean session, and the first straggler a fast session observes re-arms
 * it (77d3739's unconditional skip of a pre-first-ACK 'C' is what broke 1.6.53 in the field - there
 * the 'C' may be a live handshake retry whose re-send response is the only thing that recovers a
 * lost first block inside the receiver's handshake window).
 *
 * <p>The straggler is timed from the sender's own handshake read (see {@link TapPortManager}), not
 * from a receiver-side write: the drain pause starts when the sender reads the handshake 'C', so
 * anchoring the straggler to that instant keeps the mid-pause (35ms) and past-pause (140ms)
 * landings deterministic even when a loaded CI runner delays one end's startup by tens of
 * milliseconds. The link runs at 19200 baud, so the first 4096-byte block occupies the wire for
 * ~2.1s and a straggler past the pause lands deep inside a live block-ACK wait.
 */
class DrainStragglerCTest {

    /** 5000 bytes cross as one 4096 block plus eight 128-byte blocks; EOT is not a data packet. */
    private static final int BASELINE_DATA_PACKETS = 9;

    private static final int PAYLOAD_SIZE = 5_000;
    private static final int BAUD = 19_200;

    /** Mid-band straggler: past the old 20ms quiet window, well inside the 50ms pause. */
    private static final int MID_PAUSE_STRAGGLER_MILLIS = 35;

    /** Far past the 50ms pause, into the first block's ACK wait. */
    private static final int PAST_PAUSE_STRAGGLER_MILLIS = 140;

    @Test
    @Timeout(90)
    void drainPauseAbsorbsAStragglerThatLandsMidPause() throws Exception {
        // 35ms after the handshake read: past the 20ms quiet window, well inside the 50ms pause.
        // The straggler must be swept and the first block must be written exactly once.
        Result result = runWithStraggler(MID_PAUSE_STRAGGLER_MILLIS);
        assertTrue(result.sent, "the session must complete: " + result);
        assertArrayEquals(result.payload, result.received, "the payload must arrive intact");
        assertEquals(
                BASELINE_DATA_PACKETS,
                result.dataPackets,
                "a straggler inside the drain pause must not reach the block ACK position");
    }

    @Test
    @Timeout(90)
    void aStragglerBeyondThePauseCostsExactlyOneToleratedResend() throws Exception {
        // 140ms: far past the pause and into a live block ACK wait. The re-send is the duplicate
        // block the receiver ACKs without saving - bounded, never the session.
        Result result = runWithStraggler(PAST_PAUSE_STRAGGLER_MILLIS);
        assertTrue(result.sent, "the session must complete: " + result);
        assertArrayEquals(result.payload, result.received, "the payload must arrive intact");
        assertEquals(
                BASELINE_DATA_PACKETS + 1,
                result.dataPackets,
                "a straggler past the pause costs exactly one duplicate-block re-send");
    }

    @Test
    @Timeout(150)
    void adaptiveFastPathCostsOneResendThenReArmsTheConservativePause() throws Exception {
        // One connection, three sessions. A is the connection's first (conservative, clean) and
        // arms the fast path; B pays the fast path's one-straggler price - the 35ms straggler now
        // lands past the absent pause, at block 1's ACK position, and costs exactly one
        // duplicate-block re-send while downgrading the connection; C runs conservative again and
        // absorbs the same straggler in the pause. The fast path's exposure is thus bounded to a
        // single straggler per connection.
        Trace trace = new Trace(false, (File) null);
        WireModel model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        DuplexLink link = new DuplexLink(trace, model);
        TapPortManager senderPort = new TapPortManager(link.sideA(), -1);
        TapPortManager receiverPort = new TapPortManager(link.sideB(), -1);
        try {
            XModemTransfer sender = new XModemTransfer(senderPort);
            XModemTransfer receiver = new XModemTransfer(receiverPort);
            // This class pins the classic drain-pause semantics (straggler inside the pause is
            // swept, past it costs exactly one duplicate-block re-send). Windowed mode answers a
            // straggler with nothing at all because responses are block-numbered, so the packet
            // count it produces is a different expectation, covered by XModemTransferTest.
            sender.setWindowBlocks(1);
            List<String> notices = new CopyOnWriteArrayList<>();
            sender.setProgressListener(
                    new XModemTransfer.TransferProgressListener() {
                        @Override
                        public void onProgress(
                                int currentBlock,
                                int totalBlocks,
                                long bytesTransferred,
                                double speedBytesPerSec) {}

                        @Override
                        public void onError(String message) {}

                        @Override
                        public void onNotice(String message) {
                            notices.add(message);
                        }
                    });

            Session a = runSession(sender, receiver, senderPort, 11);
            assertTrue(a.sent, "session A must complete: " + a);
            assertArrayEquals(a.payload, a.received, "session A's payload must arrive intact");
            assertEquals(
                    BASELINE_DATA_PACKETS,
                    a.dataPackets,
                    "the connection's first session runs the conservative pause");

            senderPort.setStragglerAfterMillis(MID_PAUSE_STRAGGLER_MILLIS);
            Session b = runSession(sender, receiver, senderPort, 22);
            assertTrue(b.sent, "session B must complete: " + b);
            assertArrayEquals(b.payload, b.received, "session B's payload must arrive intact");
            assertEquals(
                    BASELINE_DATA_PACKETS + 1,
                    b.dataPackets,
                    "the fast session's straggler must cost exactly one duplicate-block re-send");

            Session c = runSession(sender, receiver, senderPort, 33);
            assertTrue(c.sent, "session C must complete: " + c);
            assertArrayEquals(c.payload, c.received, "session C's payload must arrive intact");
            assertEquals(
                    BASELINE_DATA_PACKETS,
                    c.dataPackets,
                    "the downgraded session must absorb the straggler in the pause");

            assertEquals(1, notices.size(), "exactly session B's downgrade may be reported");
            assertTrue(
                    notices.get(0).contains("re-armed the conservative"),
                    "the notice must report the downgrade: " + notices);
        } finally {
            link.close();
        }
    }

    /** Runs one send/receive session over the live link and reports its outcome. */
    private static Session runSession(
            XModemTransfer sender, XModemTransfer receiver, TapPortManager senderPort, int seed)
            throws Exception {
        byte[] payload = new byte[PAYLOAD_SIZE];
        new Random(seed).nextBytes(payload);
        senderPort.beginSession();
        int packetsBefore = senderPort.dataPackets;

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Throwable[] failure = new Throwable[1];
        Thread reader =
                new Thread(
                        () -> {
                            try {
                                sink.write(receiver.receive(payload.length));
                            } catch (Throwable e) {
                                failure[0] = e;
                            }
                        });
        reader.start();
        boolean sent = sender.send(payload);
        reader.join(60_000);
        if (failure[0] != null) {
            throw new AssertionError("receiver failed", failure[0]);
        }
        return new Session(
                payload, sent, sink.toByteArray(), senderPort.dataPackets - packetsBefore);
    }

    private record Session(byte[] payload, boolean sent, byte[] received, int dataPackets) {
        @Override
        public String toString() {
            return "sent="
                    + sent
                    + " received="
                    + received.length
                    + "/"
                    + payload.length
                    + " dataPackets="
                    + dataPackets;
        }
    }

    private static Result runWithStraggler(int stragglerAfterMillis) throws Exception {
        Trace trace = new Trace(false, (File) null);
        WireModel model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        DuplexLink link = new DuplexLink(trace, model);
        TapPortManager senderPort = new TapPortManager(link.sideA(), stragglerAfterMillis);
        TapPortManager receiverPort = new TapPortManager(link.sideB(), -1);
        try {
            XModemTransfer sender = new XModemTransfer(senderPort);
            XModemTransfer receiver = new XModemTransfer(receiverPort);
            sender.setWindowBlocks(1); // classic stop-and-wait: this class pins its straggler cost
            byte[] payload = new byte[PAYLOAD_SIZE];
            new Random(7).nextBytes(payload);

            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            Throwable[] failure = new Throwable[1];
            Thread reader =
                    new Thread(
                            () -> {
                                try {
                                    sink.write(receiver.receive(payload.length));
                                } catch (Throwable e) {
                                    failure[0] = e;
                                }
                            });
            reader.start();
            boolean sent = sender.send(payload);
            reader.join(60_000);
            if (failure[0] != null) {
                throw new AssertionError("receiver failed", failure[0]);
            }
            return new Result(payload, sent, sink.toByteArray(), senderPort.dataPackets);
        } finally {
            link.close();
        }
    }

    private record Result(byte[] payload, boolean sent, byte[] received, int dataPackets) {
        @Override
        public String toString() {
            return "sent=" + sent + " received=" + received.length + "/" + payload.length;
        }
    }

    /**
     * Delegating port manager. On the sender end it can arm a straggler handshake 'C' that becomes
     * readable a fixed time after the sender read the real handshake 'C': the straggler is then
     * present when the drain pause ends (inside the pause) or surfaces while the first block's ACK
     * is awaited (past the pause). Timing from the sender's own read - instead of scheduling a
     * receiver-side write on a wall clock - keeps the landing point independent of runner startup
     * latency and thread-pool scheduling. The sender end also counts data-packet writes; epoch and
     * open state delegate so the production session fencing keeps working through the wrapper.
     */
    private static final class TapPortManager extends SerialPortManager {
        private final SerialPortManager delegate;
        private volatile long stragglerAfterNanos;
        private volatile boolean stragglerPending;
        private volatile boolean strayCReadable;
        private volatile boolean strayCDelivered;
        private volatile long handshakeReadAtNanos;
        private volatile int dataPackets;

        private TapPortManager(SerialPortManager delegate, int stragglerAfterMillis) {
            super(9600, 8, 1, 0);
            this.delegate = delegate;
            setStragglerAfterMillis(stragglerAfterMillis);
            armForSession();
        }

        /** Enables or disables the stray-'C' injection for the sessions still to come. */
        void setStragglerAfterMillis(int stragglerAfterMillis) {
            this.stragglerAfterNanos =
                    stragglerAfterMillis < 0 ? -1 : stragglerAfterMillis * 1_000_000L;
        }

        /** Re-arms the per-session probes before the next send/receive session starts. */
        void beginSession() {
            handshakeReadAtNanos = 0L;
            armForSession();
        }

        private void armForSession() {
            stragglerPending = stragglerAfterNanos >= 0;
            strayCReadable = false;
            strayCDelivered = false;
        }

        @Override
        public boolean isOpen() {
            return delegate.isOpen();
        }

        @Override
        public long currentEpoch() {
            return delegate.currentEpoch();
        }

        @Override
        public int available() throws IOException {
            maybeDeliverStraggler();
            return (strayCReadable ? 1 : 0) + delegate.available();
        }

        @Override
        public int read() throws IOException {
            if (strayCReadable) {
                strayCReadable = false;
                return XModemTransfer.C;
            }
            int b = delegate.read();
            if (b == XModemTransfer.C && handshakeReadAtNanos == 0L) {
                handshakeReadAtNanos = System.nanoTime();
            }
            return b;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            return delegate.readExact(length, timeoutMs);
        }

        @Override
        public void clearInputBuffer() throws IOException {
            strayCReadable = false;
            delegate.clearInputBuffer();
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
        }

        @Override
        public void write(byte[] data) throws IOException {
            delegate.write(data);
            if (data.length > 4) {
                dataPackets++;
            }
        }

        /** Makes the straggler readable once its delay after the handshake read has elapsed. */
        private void maybeDeliverStraggler() {
            if (!stragglerPending
                    || strayCDelivered
                    || handshakeReadAtNanos == 0L
                    || System.nanoTime() - handshakeReadAtNanos < stragglerAfterNanos) {
                return;
            }
            strayCDelivered = true;
            strayCReadable = true;
        }
    }
}
