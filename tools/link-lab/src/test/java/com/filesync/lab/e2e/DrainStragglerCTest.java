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
import java.util.function.Consumer;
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
 * <p>The straggler is timed from the sender's own progress (see {@link TapPortManager}), not from a
 * receiver-side write: the mid-pause straggler (35ms) is anchored to the sender's handshake read —
 * the instant the 50ms drain pause starts — and the past-pause straggler (140ms) to the sender's
 * first data-block write. Anchoring the past-pause straggler to the write keeps it out of the
 * pre-write stale drain no matter how long a loaded CI runner stalls the sender thread between the
 * handshake read and the write (measured from the handshake read, a stall past 140ms let that drain
 * sweep the straggler and the re-send never happened). The link runs at 19200 baud, so the first
 * 4096-byte block occupies the wire for ~2.1s and a straggler past the pause lands deep inside a
 * live block-ACK wait.
 */
class DrainStragglerCTest {

    /** 5000 bytes cross as one 4096 block plus eight 128-byte blocks; EOT is not a data packet. */
    private static final int BASELINE_DATA_PACKETS = 9;

    private static final int PAYLOAD_SIZE = 5_000;
    private static final int BAUD = 19_200;

    /** Mid-band straggler: past the old 20ms quiet window, well inside the 50ms pause. */
    private static final int MID_PAUSE_STRAGGLER_MILLIS = 35;

    /**
     * Straggler released this long after the sender's first data-block write: far past the 50ms
     * pause, into the first block's ACK wait (the block occupies the wire for ~2.1s).
     */
    private static final int AFTER_FIRST_BLOCK_WRITE_STRAGGLER_MILLIS = 140;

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
        // 140ms after the sender's first block write: far past the pause and into a live block
        // ACK wait. The re-send is the duplicate block the receiver ACKs without saving - bounded,
        // never the session.
        Result result =
                runWithStragglerAfterFirstBlockWrite(AFTER_FIRST_BLOCK_WRITE_STRAGGLER_MILLIS);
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
        // arms the fast path; B pays the fast path's one-straggler price - with the pause skipped,
        // its straggler (released 35ms after the first block write) lands in block 1's ACK wait and
        // costs exactly one duplicate-block re-send while downgrading the connection; C runs
        // conservative again and absorbs the same 35ms straggler after the handshake read in the
        // pause. The fast path's exposure is thus bounded to a single straggler per connection.
        Trace trace = new Trace(false, (File) null);
        WireModel model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        DuplexLink link = new DuplexLink(trace, model);
        TapPortManager senderPort = new TapPortManager(link.sideA());
        ClassicOfferGate receiverPort = new ClassicOfferGate(link.sideB());
        try {
            XModemTransfer sender = new XModemTransfer(senderPort);
            XModemTransfer receiver = new XModemTransfer(receiverPort);
            // This class pins the classic drain-pause semantics (straggler inside the pause is
            // swept, past it costs exactly one duplicate-block re-send). Windowed mode answers a
            // straggler with nothing at all because responses are block-numbered, so the packet
            // count it produces is a different expectation, covered by XModemTransferTest.
            sender.setWindowBlocks(1);
            // Receiver offers classic 'C' only, and the gate forwards just one offer per session:
            // a loaded runner can stall the sender between accepting the offer and writing block 1,
            // and the receiver's periodic re-offers would otherwise queue up as unexpected response
            // bytes and each cost an extra block re-send.
            receiver.setWindowBlocks(1);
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

            senderPort.armStragglerAfterFirstBlockWrite(MID_PAUSE_STRAGGLER_MILLIS);
            Session b = runSession(sender, receiver, senderPort, 22);
            assertTrue(b.sent, "session B must complete: " + b);
            assertArrayEquals(b.payload, b.received, "session B's payload must arrive intact");
            assertEquals(
                    BASELINE_DATA_PACKETS + 1,
                    b.dataPackets,
                    "the fast session's straggler must cost exactly one duplicate-block re-send");

            senderPort.armStragglerAfterHandshakeRead(MID_PAUSE_STRAGGLER_MILLIS);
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
        return runWithStraggler(
                senderPort -> senderPort.armStragglerAfterHandshakeRead(stragglerAfterMillis));
    }

    private static Result runWithStragglerAfterFirstBlockWrite(int stragglerAfterMillis)
            throws Exception {
        return runWithStraggler(
                senderPort -> senderPort.armStragglerAfterFirstBlockWrite(stragglerAfterMillis));
    }

    /** Runs one send/receive session with the sender-side straggler armed by {@code arm}. */
    private static Result runWithStraggler(Consumer<TapPortManager> arm) throws Exception {
        Trace trace = new Trace(false, (File) null);
        WireModel model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        DuplexLink link = new DuplexLink(trace, model);
        TapPortManager senderPort = new TapPortManager(link.sideA());
        arm.accept(senderPort);
        ClassicOfferGate receiverPort = new ClassicOfferGate(link.sideB());
        try {
            XModemTransfer sender = new XModemTransfer(senderPort);
            XModemTransfer receiver = new XModemTransfer(receiverPort);
            sender.setWindowBlocks(1); // classic stop-and-wait: this class pins its straggler cost
            receiver.setWindowBlocks(1); // classic 'C' offers only; the gate forwards one per session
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
     * Receiver-side gate that forwards only the first handshake offer of each session.
     *
     * <p>The receiver re-offers its handshake byte every 200ms until it reads the sender's first
     * block byte. On a loaded runner the sender thread can stall between accepting the offer and
     * writing block 1; the receiver's extra offers then sit in the sender's input buffer and are
     * read at the block response position as unexpected bytes, each costing a duplicate-block
     * re-send and shifting the packet count these tests pin. Forwarding one offer per session keeps
     * the sender-visible traffic limited to its own intentionally armed straggler. The gate re-arms
     * when the receiver reads, which is the moment the session's first block byte arrives.
     */
    private static final class ClassicOfferGate extends SerialPortManager {
        private final SerialPortManager delegate;
        private boolean offerForwarded;

        private ClassicOfferGate(SerialPortManager delegate) {
            super(9600, 8, 1, 0);
            this.delegate = delegate;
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
            return delegate.available();
        }

        @Override
        public int read() throws IOException {
            offerForwarded = false;
            return delegate.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            return delegate.readExact(length, timeoutMs);
        }

        @Override
        public void clearInputBuffer() throws IOException {
            delegate.clearInputBuffer();
        }

        @Override
        public void write(int b) throws IOException {
            if (b == XModemTransfer.C || b == XModemTransfer.WINDOWED) {
                if (offerForwarded) {
                    return;
                }
                offerForwarded = true;
            }
            delegate.write(b);
        }

        @Override
        public void write(byte[] data) throws IOException {
            delegate.write(data);
        }
    }

    /**
     * Delegating port manager. On the sender end it can arm a straggler handshake 'C' that becomes
     * readable a fixed delay after a chosen anchor:
     *
     * <ul>
     *   <li>after the sender read the real handshake 'C' — the straggler is present when the drain
     *       pause ends (inside the pause), or surfaces while the first block's ACK is awaited;
     *   <li>after the sender wrote its first data block — the straggler provably lands past the
     *       pre-write stale drain and surfaces at block 1's ACK position, however long the runner
     *       stalled the sender thread between the handshake read and the write.
     * </ul>
     *
     * <p>Timing from the sender's own progress — instead of scheduling a receiver-side write on a
     * wall clock — keeps the landing point independent of runner startup latency and thread-pool
     * scheduling. The sender end also counts data-packet writes; epoch and open state delegate so
     * the production session fencing keeps working through the wrapper.
     */
    private static final class TapPortManager extends SerialPortManager {
        private final SerialPortManager delegate;

        /** Nanoseconds after the anchor the straggler becomes readable; negative disables it. */
        private volatile long stragglerDelayNanos = -1;

        /** Whether the straggler delay is anchored to the first data-block write. */
        private volatile boolean stragglerAnchoredToFirstWrite;

        private volatile boolean stragglerPending;
        private volatile boolean strayCReadable;
        private volatile boolean strayCDelivered;
        private volatile long handshakeReadAtNanos;
        private volatile long firstBlockWriteAtNanos;
        private volatile int dataPackets;

        private TapPortManager(SerialPortManager delegate) {
            super(9600, 8, 1, 0);
            this.delegate = delegate;
            armForSession();
        }

        /** Arms a straggler 'C' readable {@code millis} after the sender's handshake read. */
        void armStragglerAfterHandshakeRead(int millis) {
            stragglerAnchoredToFirstWrite = false;
            stragglerDelayNanos = millis < 0 ? -1 : millis * 1_000_000L;
            armForSession();
        }

        /** Arms a straggler 'C' readable {@code millis} after the first data-block write. */
        void armStragglerAfterFirstBlockWrite(int millis) {
            stragglerAnchoredToFirstWrite = true;
            stragglerDelayNanos = millis < 0 ? -1 : millis * 1_000_000L;
            armForSession();
        }

        /** Re-arms the per-session probes before the next send/receive session starts. */
        void beginSession() {
            handshakeReadAtNanos = 0L;
            firstBlockWriteAtNanos = 0L;
            armForSession();
        }

        private void armForSession() {
            stragglerPending = stragglerDelayNanos >= 0;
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
                if (firstBlockWriteAtNanos == 0L) {
                    firstBlockWriteAtNanos = System.nanoTime();
                }
                dataPackets++;
            }
        }

        /** Makes the straggler readable once its delay after the session's anchor has elapsed. */
        private void maybeDeliverStraggler() {
            if (!stragglerPending || strayCDelivered) {
                return;
            }
            long anchor =
                    stragglerAnchoredToFirstWrite ? firstBlockWriteAtNanos : handshakeReadAtNanos;
            if (anchor == 0L || System.nanoTime() - anchor < stragglerDelayNanos) {
                return;
            }
            strayCDelivered = true;
            strayCReadable = true;
        }
    }
}
