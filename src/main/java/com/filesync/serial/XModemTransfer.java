package com.filesync.serial;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Implements XMODEM protocol for reliable file transfer over serial port. Uses 4096-byte blocks for
 * large payloads, 1024-byte blocks (STX) with CRC-16 checksum, and falls back to 128-byte (SOH) for
 * small data.
 */
public class XModemTransfer {

    // XMODEM control characters
    public static final byte SOH = 0x01; // Start of Header (128 byte block)
    public static final byte STX = 0x02; // Start of Header (1024 byte block) - XMODEM-1K
    public static final byte STX4K = 0x05; // Start of Header (4096 byte block) - XMODEM-4K (custom)
    public static final byte EOT = 0x04; // End of Transmission
    public static final byte ACK = 0x06; // Acknowledge
    public static final byte NAK = 0x15; // Negative Acknowledge
    public static final byte CAN = 0x18; // Cancel
    public static final byte C = 0x43; // 'C' for CRC mode

    /**
     * Receiver's windowed-mode offer ('W'), sent instead of 'C' when this end can accept a block
     * window. A sender that understands it echoes 'W' back and then streams up to {@link
     * #windowBlocks} blocks before reading their numbered acknowledgements; a sender that does not
     * understand it ignores the byte, and the receiver falls back to 'C' on its next offer cycle. A
     * windowed receiver answers every ACK/NAK with a second block-number byte, which is what lets
     * the sender keep its window aligned when one acknowledgement is lost.
     */
    public static final byte WINDOWED = 0x57;

    // Windowed-mode block headers. The mode is carried by every block instead of by the handshake
    // alone, so one corrupted offer or echo cannot leave the two ends disagreeing about how
    // acknowledgements are framed: the receiver switches its response framing per block, from the
    // header it actually read.
    public static final byte STX4K_WINDOWED = 0x07; // 4096-byte block, numbered ACK framing
    public static final byte STX_WINDOWED = 0x08; // 1024-byte block, numbered ACK framing
    public static final byte SOH_WINDOWED = 0x09; // 128-byte block, numbered ACK framing

    private static final int BLOCK_SIZE_1K = 1024; // XMODEM-1K block size
    private static final int BLOCK_SIZE_4K = 4096; // XMODEM-4K block size
    private static final int BLOCK_SIZE_128 = 128; // Standard XMODEM block size
    // Pipelined mode: up to this many blocks are written back to back before their acknowledgements
    // are read, which turns one round trip per block into one per window. Capped at 8 so one
    // window's unread lead stays near 32 KB; with the send-ahead below, at most two windows are
    // ever outstanding, so the whole in-flight lead stays under ~64 KB — well inside what the
    // receiver drains block by block while the transport applies its own backpressure.
    private static final int DEFAULT_WINDOW_BLOCKS = 4;
    private static final int MAX_WINDOW_BLOCKS = 8;

    /**
     * Windowed-mode answer to a control frame (EOT or an interleaved frame). Deliberately a single
     * byte of its own: block acknowledgements keep the ACK/NAK + block-number shape, so this can
     * never be mistaken for a cumulative block ACK that was already in flight when the frame went
     * out (the old ACK + filler pair was byte-identical to one).
     */
    public static final byte WINDOW_FRAME_ACK = 0x0A;

    /**
     * Windowed receive: how long the receiver waits for the next block header before answering what
     * it already owes. A sender mid-window streams continuously (the next header is the byte right
     * after the previous block), so only a finished window leaves a gap this long. Paid once per
     * window; without it a partial final window would never be acknowledged.
     */
    private static final int ACK_FLUSH_QUIET_MS = 5;

    /**
     * Windowed send: how many windows may be unacknowledged on the line at once. Two is the whole
     * send-ahead - while the oldest window waits for its answer, the next window's blocks stream
     * out, so the reverse-path latency of the acknowledgement is hidden behind forward traffic
     * instead of idling the sender. More windows would only deepen the go-back-N penalty when a
     * block really is lost: the receiver discards everything after a gap, so every extra window in
     * flight is more frames to resend.
     */
    private static final int INFLIGHT_WINDOWS = 2;

    /**
     * Windowed send: how long a round keeps listening once the receiver has started rejecting. The
     * receiver writes one NAK per block it dropped, back to back, so a gap this long means the
     * burst is over — and the round must end there, because the go-back-N resend already covers
     * every block the burst named and an unread tail would be mistaken for a fresh rejection.
     *
     * <p>Deliberately not used before the first NAK: while the receiver has said nothing, a gap
     * this long is the normal shape of a late answer, not a loss.
     */
    private static final int NAK_BURST_QUIET_MS = 5;

    private static final int MAX_RETRIES = 10;
    private static final int TIMEOUT_MS = 10000;
    private static final int HANDSHAKE_TIMEOUT_MS = 60000;
    private static final int MAX_INTERLEAVE_RETRIES = 3;
    // The interleave frame is short and the receiver answers as soon as it has consumed the
    // line, so it gets its own ACK timeout instead of the 10 s block timeout: three full block
    // timeouts would stall a single block boundary for 30 s on an unresponsive peer.
    private static final int INTERLEAVE_ACK_TIMEOUT_MS = 2000;
    // Sanity bound for a frame consumed at the block-header position; real frames stay far
    // below this (the sender only interleaves inline-budget text).
    private static final int MAX_INTERLEAVED_FRAME_BYTES = 2 * 1024 * 1024;
    private static final byte FRAME_START_BYTE = '[';
    private static final byte PADDING = 0x1A; // CTRL-Z for padding
    private static final int POLL_INTERVAL_MS = 1; // Reduced from 10ms for better throughput
    private static final int HANDSHAKE_RESEND_INTERVAL_MS = 200;
    // Pause before the post-handshake drain while the connection runs the conservative strategy:
    // an in-flight 'C' straggler arrives during it and is cleared here instead of being read at
    // the first block's ACK position. The strategy is adaptive per connection (see {@link
    // #fastDrainArmed}): the first session of every port session pays this pause; once a session
    // completes without any straggler, later sessions skip the pause, and any straggler observed
    // re-arms the pause for the rest of the connection. A straggler that outlasts the pause still
    // only costs one block re-send, which the receiver's duplicate-block ACK absorbs.
    private static final int HANDSHAKE_DRAIN_PAUSE_MS = 50;
    // How many stray 'C's a single response read may skip once the session's first block ACK has
    // arrived (see {@link #firstBlockAckSeen}). The bound only keeps a pathological 'C' flood from
    // burning a whole response timeout on skips; past it the 'C' is returned and the caller's
    // retry path — whose stale-char drain clears the backlog — takes over.
    private static final int MAX_HANDSHAKE_STRAGGLERS = 4;
    private static final long RECEIVE_HANDSHAKE_WINDOW_MS = (long) MAX_RETRIES * 1000;
    // A receiver aborting mid-block re-sends CAN a few times, spaced out, because one lost CAN
    // makes the sender keep streaming into a session that has already given up.
    private static final int CAN_RESEND_ATTEMPTS = 3;
    private static final int CAN_RESEND_INTERVAL_MS = 50;
    private static final int MAX_UNEXPECTED_CONTROL_FRAMES = 2;

    private final SerialPortManager serialPort;
    // Volatile: wired once by SyncProtocol/FileSyncManager before any transfer thread exists, but
    // read from whichever worker thread runs an XMODEM send or receive — safe by declaration, not
    // by wiring order.
    private volatile TransferProgressListener progressListener;
    private volatile BlockBoundaryHook blockBoundaryHook;
    private volatile ReceiveBoundaryHook receiveBoundaryHook;
    private volatile Consumer<String> interleavedFrameHandler;
    private volatile Function<String, InterleavedFrameOutcome> interleavedFrameClassifier;

    /**
     * One byte read past a lone '[' at the header position and pushed back for the next
     * header-position read (see the FRAME_START_BYTE branch of the receive loop). -1 = empty.
     */
    private int pushedBackByte = -1;

    /**
     * The port-session epoch ({@link SerialPortManager#currentEpoch()}) captured when the current
     * transfer started. Volatile because the port can be closed and reopened by another thread
     * mid-transfer. Loop heads compare it with the live epoch and abort the transfer when it moves,
     * so a thread from a torn-down session cannot keep reading from and writing to the port after
     * the user reconnects: those bytes belong to the new session.
     */
    private volatile long transferSessionEpoch;

    /**
     * Stores the last human-readable error message for diagnostics. Higher level code (e.g.
     * SyncProtocol) can use this to provide more detailed context when reporting failures.
     */
    private String lastErrorMessage;

    /**
     * Set when the last transfer failed because the peer sent a CAN signal. A peer cancel is an
     * expected outcome, not a communication failure; SyncProtocol consults this to surface the
     * failure as {@code TransferCancelledException} instead of a plain IOException.
     */
    private boolean cancelSignalled;

    private long transferStartTime;
    private long totalBytesTransferred;

    /** How many blocks this end is willing to pipeline; 1 disables the offer entirely. */
    private int windowBlocks = defaultWindowBlocks();

    /**
     * Whether the current transfer negotiated windowed mode. Reset at the start of every transfer
     * and set by whichever handshake runs: a send session echoes the receiver's 'W', a receive
     * session reads that echo.
     */
    private boolean windowedMode;

    /**
     * Windowed receive only: the cumulative block number this side still owes the sender, or -1
     * when nothing is owed. Every accepted block updates it — the number is always the last block
     * contiguously stored, never a later one that arrived out of order.
     */
    private int owedAck = -1;

    /**
     * Windowed send: block responses consumed while waiting for an interleaved frame's answer. They
     * are kept in wire order as {control, blockNumber} pairs so the next response-collection round
     * can apply their cumulative coverage (or rejection) instead of losing the windows they
     * acknowledged.
     */
    private final Deque<int[]> deferredBlockResponses = new ArrayDeque<>();

    /**
     * Diagnostic: the block-header bytes this end rejected as garbage during the current receive.
     * Kept so the "too many errors" abort can name what was actually on the line - a bare retry
     * count says nothing about whether the noise was a stray handshake char, a leftover
     * acknowledgement from an aborted session, or a desynchronised block body.
     */
    private final List<Integer> rejectedHeaders = new ArrayList<>();

    /**
     * The rejected headers as a short hex list for the abort message, empty when nothing was
     * rejected.
     */
    private String rejectedHeaderDetail() {
        if (rejectedHeaders.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" (rejected headers:");
        for (Integer header : rejectedHeaders) {
            sb.append(' ').append(String.format("%02X", header));
        }
        return sb.append(')').toString();
    }

    private static int defaultWindowBlocks() {
        Integer configured = Integer.getInteger("filesync.xmodem.window");
        return configured == null ? DEFAULT_WINDOW_BLOCKS : clampWindowBlocks(configured);
    }

    private static int clampWindowBlocks(int blocks) {
        return Math.max(1, Math.min(MAX_WINDOW_BLOCKS, blocks));
    }

    /**
     * Overrides how many blocks a send session may pipeline before reading their acknowledgements.
     * 1 forces classic stop-and-wait. Only meaningful before the transfer starts.
     *
     * <p>A window pays off only when the path the acknowledgements travel is slower than the path
     * the data travels: there, classic mode blocks the pipe for one round trip per block. When the
     * data direction is itself the bottleneck the pipe stays back-pressured and the window changes
     * nothing — measured over the hidlink bridge, the direction whose ACKs share the slow HID OUT
     * pipe gained roughly 40%, while the direction that saturates that same pipe gained none.
     */
    public void setWindowBlocks(int blocks) {
        this.windowBlocks = clampWindowBlocks(blocks);
    }

    // --- Adaptive handshake-drain strategy, scoped to one port session (one connection) ---
    // Volatile: SyncProtocol serializes send() sessions, but successive sessions may run on
    // different worker threads; volatile carries the strategy state across them.
    /** Port-session epoch the strategy was last reset on; a change means a fresh connection. */
    private volatile long drainStrategyEpoch = -1;

    /**
     * Armed after one session completes without any straggler: later sessions skip the drain pause.
     * Any observed straggler disarms it for the rest of the connection, so the fast path is exposed
     * at most once per connection and the worst case matches the fixed pause.
     */
    private volatile boolean fastDrainArmed;

    /** Whether this send session has observed a straggler 'C' at any response position. */
    private volatile boolean sessionSawStraggler;

    /**
     * Set once this session's first block ACK arrives. Until then a 'C' at a response position is
     * ambiguous — it may be the receiver still polling in {@code initiateReceive()} (block 1 was
     * lost) and must trigger the immediate block re-send that recovers the session inside the
     * receiver's 10s handshake window. After the first ACK the receiver is provably out of its
     * handshake — only {@code initiateReceive()} ever writes 'C' — so a later 'C' is always a
     * straggler and is skipped instead of costing a re-send (see {@link
     * #MAX_HANDSHAKE_STRAGGLERS}).
     */
    private volatile boolean firstBlockAckSeen;

    public XModemTransfer(SerialPortManager serialPort) {
        this.serialPort = serialPort;
    }

    public void setProgressListener(TransferProgressListener listener) {
        this.progressListener = listener;
    }

    public void setBlockBoundaryHook(BlockBoundaryHook hook) {
        this.blockBoundaryHook = hook;
    }

    public void setReceiveBoundaryHook(ReceiveBoundaryHook hook) {
        this.receiveBoundaryHook = hook;
    }

    public void setInterleavedFrameHandler(Consumer<String> handler) {
        this.interleavedFrameHandler = handler;
    }

    public void setInterleavedFrameClassifier(
            Function<String, InterleavedFrameOutcome> classifier) {
        this.interleavedFrameClassifier = classifier;
    }

    /** Send data using XMODEM protocol (supports 4096/1024/128-byte blocks) */
    public boolean send(byte[] data) throws IOException {
        cancelSignalled = false;
        // A transfer aborted right after a lone-'[' pushback must not leak its pushed-back byte
        // into the next transfer: this instance is reused across reconnects.
        pushedBackByte = -1;
        deferredBlockResponses.clear();
        // The handshake decides the mode for this transfer; never inherit the previous session's.
        windowedMode = false;
        // Capture the port session this transfer runs on; loop heads abort when it changes.
        transferSessionEpoch = serialPort.currentEpoch();
        if (transferSessionEpoch != drainStrategyEpoch) {
            // Fresh connection (first send after connect, or a teardown/reconnect): the adaptive
            // drain starts conservative again — one clean session re-arms the fast path.
            drainStrategyEpoch = transferSessionEpoch;
            fastDrainArmed = false;
        }
        sessionSawStraggler = false;
        firstBlockAckSeen = false;

        // Wait for receiver to send 'C' to initiate CRC mode
        if (!waitForHandshake()) {
            reportError("Handshake failed: receiver not responding");
            return false;
        }

        // Clear any extra 'C' characters that may have been sent by receiver during handshake
        // This prevents reading stale 'C' when waiting for ACK after first block
        if (!drainExtraHandshakeChars()) {
            if (cancelSignalled) {
                reportCancelled("Transfer cancelled by receiver");
            }
            sendCancelIfSessionCurrent();
            return false;
        }

        // Initialize transfer tracking
        transferStartTime = System.currentTimeMillis();
        totalBytesTransferred = 0;

        if (windowedMode) {
            if (!sendInWindows(data)) {
                if (cancelSignalled) {
                    // The receiver aborted deliberately: an expected outcome, not a failure.
                    reportCancelled("Transfer cancelled by receiver");
                }
                sendCancelIfSessionCurrent();
                return false;
            }
        } else if (!sendClassic(data)) {
            if (cancelSignalled) {
                // The receiver aborted deliberately: an expected outcome, not a failure.
                reportCancelled("Transfer cancelled by receiver");
            }
            sendCancelIfSessionCurrent();
            return false;
        }

        // Send EOT and wait for ACK
        if (!sendEOT()) {
            if (cancelSignalled) {
                // The receiver aborted at the EOT position: an expected outcome, not a failure.
                reportCancelled("Transfer cancelled by receiver");
            } else {
                reportError("Failed to complete transfer: EOT not acknowledged");
            }
            return false;
        }

        // A session that completed without any straggler at a response position is evidence the
        // link settles quickly after the handshake: later sessions on this connection may skip
        // the drain pause. A session that did see one never arms (and disarms if already armed).
        if (!sessionSawStraggler && !fastDrainArmed) {
            fastDrainArmed = true;
        }

        return true;
    }

    /**
     * Classic stop-and-wait send loop: one block on the line at a time and one ACK read per block.
     * Used whenever the peer did not offer a window, or this end's window is configured to 1.
     */
    private boolean sendClassic(byte[] data) throws IOException {
        int dataOffset = 0;
        int blockNumber = 1;
        int totalBlocks = estimateTotalBlocks(data.length);
        boolean interleaveDisabled = false;

        while (dataOffset < data.length) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            int remaining = data.length - dataOffset;

            // Choose block size: prefer 4K, then 1K, fall back to 128-byte for tiny tails
            BlockFormat format = selectBlockFormat(remaining);
            int blockSize = format.size();
            byte headerByte = format.header();

            byte[] block = new byte[blockSize];
            int bytesToCopy = Math.min(remaining, blockSize);
            System.arraycopy(data, dataOffset, block, 0, bytesToCopy);

            // Pad the block if necessary
            for (int i = bytesToCopy; i < blockSize; i++) {
                block[i] = PADDING;
            }

            // Send block with retries
            if (!sendBlock(block, blockNumber, headerByte)) {
                if (cancelSignalled) {
                    // The receiver aborted deliberately: an expected outcome, not a failure.
                    reportCancelled("Transfer cancelled by receiver");
                } else {
                    reportError(
                            "Failed to send block "
                                    + blockNumber
                                    + " after "
                                    + MAX_RETRIES
                                    + " retries");
                }
                return false;
            }

            dataOffset += bytesToCopy;
            totalBytesTransferred += bytesToCopy;
            reportProgress(blockNumber, totalBlocks, totalBytesTransferred);
            blockNumber++;

            // Block boundary: the receiver has ACKed and is idle waiting for the next header,
            // so the line is free. Let higher-priority traffic (e.g. queued shared text)
            // interleave a short frame here. Once a hook attempt fails, stop trying for the
            // rest of the session so a rejected interleave cannot stall every remaining block.
            if (blockBoundaryHook != null && !interleaveDisabled) {
                if (blockBoundaryHook.sendBetweenBlocks() == InterleaveResult.FAILED) {
                    interleaveDisabled = true;
                }
            }
        }
        return true;
    }

    /**
     * Windowed send loop with bounded send-ahead: up to {@link #INFLIGHT_WINDOWS} windows may be
     * unacknowledged on the line at once, so the acknowledgement for the oldest window travels the
     * reverse path while the next window's blocks are still streaming out.
     *
     * <p>That overlap is the point. Measured over the hidlink bridge, one acknowledgement takes 111
     * ms on average and 390 ms in the tail — the host starves its IN tokens while OUT URBs hang, so
     * reverse frames squeeze through a 50 ms guaranteed hole or wait for a 300 ms watchdog kick. A
     * window's own blocks take about that long to stream, so a sender that stops to wait after
     * every window idles the forward path for the whole round trip; with one window of send-ahead
     * the wait disappears into the next window's streaming time and the forward leg runs at the
     * wire rate instead of at the acknowledgement's mercy.
     *
     * <p>The receiver answers cumulatively — one response covers the whole run it has stored — so
     * the reverse direction carries one short frame per window instead of one per block, and the
     * sender tracks coverage per block across the whole in-flight queue rather than per window.
     *
     * <p>The block-boundary hook runs once per retired window instead of once per block: the
     * receiver is provably at a block boundary only after a window's acknowledgements covered it.
     */
    private boolean sendInWindows(byte[] data) throws IOException {
        int dataOffset = 0;
        int blockNumber = 1;
        int totalBlocks = estimateTotalBlocks(data.length);
        boolean interleaveDisabled = false;
        Deque<SendWindow> inFlight = new ArrayDeque<>();

        while (dataOffset < data.length || !inFlight.isEmpty()) {
            assertSessionCurrent();
            assertTransferNotInterrupted();

            // Fill: stream new windows while the in-flight budget allows. The oldest window's
            // acknowledgement is still in flight while these blocks go out.
            while (dataOffset < data.length && inFlight.size() < INFLIGHT_WINDOWS) {
                List<byte[]> packets = new ArrayList<>(windowBlocks);
                int[] blockNumbers = new int[windowBlocks];
                int[] payloadBytes = new int[windowBlocks];
                int count = 0;

                while (count < windowBlocks && dataOffset < data.length) {
                    int remaining = data.length - dataOffset;
                    BlockFormat format = selectBlockFormat(remaining);
                    int bytesToCopy = Math.min(remaining, format.size());
                    byte[] block = new byte[format.size()];
                    System.arraycopy(data, dataOffset, block, 0, bytesToCopy);
                    Arrays.fill(block, bytesToCopy, block.length, PADDING);

                    packets.add(buildPacket(block, blockNumber, windowedHeader(format.header())));
                    blockNumbers[count] = blockNumber;
                    payloadBytes[count] = bytesToCopy;
                    dataOffset += bytesToCopy;
                    blockNumber++;
                    count++;
                }

                SendWindow window = new SendWindow(packets, blockNumbers, payloadBytes, count);
                for (byte[] packet : packets) {
                    assertTransferNotInterrupted();
                    serialPort.write(packet);
                }
                window.roundStartedAt = System.currentTimeMillis();
                inFlight.add(window);
            }

            // Drain: collect responses until the oldest window is covered, the peer cancels, or
            // that window's own block timeout asks for a retransmission.
            SendWindow head = inFlight.peek();
            if (!collectWindowResponses(inFlight)) {
                return false;
            }
            if (head.outstanding > 0) {
                // NAK, torn response or block timeout: go back to N. The receiver discards
                // blocks that arrive after a gap, so the retransmission spans the whole
                // in-flight queue, not just the window the loss was noticed in.
                if (!resendFromFirstUnacked(inFlight)) {
                    if (!cancelSignalled) {
                        int firstUnacked = 0;
                        while (head.acknowledged[firstUnacked]) {
                            firstUnacked++;
                        }
                        reportError(
                                "Failed to send block "
                                        + head.blockNumbers[firstUnacked]
                                        + " after "
                                        + MAX_RETRIES
                                        + " retries");
                    }
                    return false;
                }
                continue;
            }

            // The oldest window is covered: retire it and report progress block by block, so the
            // UI and the batch meter keep their per-block granularity even though the answers
            // arrived as a batch.
            SendWindow done = inFlight.poll();
            for (int i = 0; i < done.count; i++) {
                totalBytesTransferred += done.payloadBytes[i];
                reportProgress(done.blockNumbers[i], totalBlocks, totalBytesTransferred);
            }

            boolean moreToCome = dataOffset < data.length || !inFlight.isEmpty();
            if (blockBoundaryHook != null && !interleaveDisabled && moreToCome) {
                if (blockBoundaryHook.sendBetweenBlocks() == InterleaveResult.FAILED) {
                    interleaveDisabled = true;
                }
            }
        }
        return true;
    }

    /**
     * Collects responses for the oldest in-flight window until its acknowledgements cover it, a NAK
     * burst finishes, the peer cancels, or the window's own block timeout expires.
     *
     * <p>The round never ends on a short quiet gap while the receiver has said nothing yet. With a
     * cumulative answer, "the receiver stopped talking" while blocks are still outstanding means
     * the answer is still in flight, not that the packets were lost — and on a link whose reverse
     * path is starved by the host, that gap is the normal case rather than the exception. Ending
     * the round there retransmitted windows the receiver had already stored; the duplicate frames
     * saturated the forward path, the next answer arrived even later, and the transfer walked
     * itself onto a plateau. Before the first NAK, only full coverage, a torn response, a cancel or
     * the block timeout ends a round with blocks still outstanding.
     *
     * <p>Once a NAK has arrived the receiver is actively rejecting, and it writes its NAKs back to
     * back — one per block it dropped, not one per window. So from then on a short quiet gap does
     * mean the burst is over, and the round may end there: the go-back-N resend covers every block
     * the burst named, and leaving the tail of the burst unread would make the next round read it
     * as a fresh rejection and resend a second time.
     *
     * @return false when the peer cancelled the transfer
     */
    private boolean collectWindowResponses(Deque<SendWindow> inFlight) throws IOException {
        SendWindow head = inFlight.peek();
        long deadline = head.roundStartedAt + TIMEOUT_MS;
        boolean rejecting = false;
        // Block responses parsed while waiting for an interleaved frame's answer were ahead of
        // everything still unread on the line: apply them first, in their original order.
        while (head.outstanding > 0 && !deferredBlockResponses.isEmpty()) {
            int[] deferred = deferredBlockResponses.poll();
            if (deferred[0] == NAK) {
                rejecting = true;
            } else {
                applyBlockAck(inFlight, deferred[1]);
            }
        }
        while (head.outstanding > 0) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return true;
            }
            int wait = rejecting ? (int) Math.min(remaining, NAK_BURST_QUIET_MS) : (int) remaining;
            int control = readResponseByteConsumingFrames(wait);
            if (control < 0) {
                return true;
            }
            if (control == CAN) {
                cancelSignalled = true;
                return false;
            }
            if (control != ACK && control != NAK) {
                // A straggler handshake 'C' or line noise: harmless inside a window (the numbered
                // responses still map to their blocks), but worth recording — it is the same
                // evidence the classic path uses to keep the conservative drain.
                if (control == C) {
                    noteStraggler("a windowed response position (ignored)");
                }
                continue;
            }
            int number =
                    readByteWithTimeout((int) Math.max(1, deadline - System.currentTimeMillis()));
            if (number < 0) {
                return true;
            }
            if (control == NAK) {
                // The receiver is waiting for a resend right now. Do not go back to N on the
                // first one: the rest of its burst is already on the line and names blocks the
                // same resend covers, so keep reading until the burst falls quiet.
                rejecting = true;
                continue;
            }
            applyBlockAck(inFlight, number);
        }
        return true;
    }

    /**
     * Applies one cumulative block acknowledgement: the number is the last block the receiver has
     * contiguously stored, so every outstanding packet up to it — in any in-flight window — is
     * done. A number behind a packet (the modular distance turns "behind" into a value >= 128)
     * covers nothing, which is how a stale answer for an earlier window is ignored.
     */
    private void applyBlockAck(Deque<SendWindow> inFlight, int number) {
        for (SendWindow window : inFlight) {
            for (int i = 0; i < window.count; i++) {
                if (window.acknowledged[i]) {
                    continue;
                }
                if (((number - window.blockNumbers[i]) & 0xFF) < 128) {
                    window.acknowledged[i] = true;
                    window.outstanding--;
                    firstBlockAckSeen = true;
                }
            }
        }
    }

    /**
     * Go-back-N retransmission across the in-flight queue: every block from the first
     * unacknowledged one onward goes back on the line, because the receiver discards blocks that
     * arrive after a gap and would only NAK them again. Blocks the receiver already stored (the
     * lost-answer case) are answered with a duplicate acknowledgement and never written twice.
     *
     * <p>The head window carries the retry budget and the failure report; windows behind it that
     * resent as collateral get a fresh round deadline, since their own answers may still be in
     * flight when the gap was noticed.
     *
     * @return false when the head window exhausted its retries
     */
    private boolean resendFromFirstUnacked(Deque<SendWindow> inFlight) throws IOException {
        SendWindow head = inFlight.peek();
        head.attempts++;
        if (head.attempts > MAX_RETRIES) {
            return false;
        }
        for (SendWindow window : inFlight) {
            boolean resent = false;
            for (int i = 0; i < window.count; i++) {
                if (window.acknowledged[i]) {
                    continue;
                }
                assertTransferNotInterrupted();
                serialPort.write(window.packets.get(i));
                resent = true;
            }
            if (resent && window != head) {
                window.roundStartedAt = System.currentTimeMillis();
            }
        }
        head.roundStartedAt = System.currentTimeMillis();
        return true;
    }

    /**
     * One window of blocks travelling together, tracked from its first write until its
     * acknowledgements cover it. Windows overlap on the line — a new window is written while an
     * earlier one still waits for its answer — so coverage is tracked per block, and a cumulative
     * answer can retire blocks in several windows at once.
     */
    private static final class SendWindow {
        final List<byte[]> packets;
        final int[] blockNumbers;
        final int[] payloadBytes;
        final int count;
        final boolean[] acknowledged;
        int outstanding;
        long roundStartedAt;
        int attempts;

        SendWindow(List<byte[]> packets, int[] blockNumbers, int[] payloadBytes, int count) {
            this.packets = packets;
            this.blockNumbers = blockNumbers;
            this.payloadBytes = payloadBytes;
            this.count = count;
            this.acknowledged = new boolean[count];
            this.outstanding = count;
        }
    }

    /** Maps a block header to its windowed-mode twin, which also selects numbered ACK framing. */
    private static byte windowedHeader(byte header) {
        return switch (header) {
            case STX4K -> STX4K_WINDOWED;
            case STX -> STX_WINDOWED;
            case SOH -> SOH_WINDOWED;
            default -> header;
        };
    }

    private static byte[] buildPacket(byte[] block, int blockNumber, byte headerByte) {
        int blockSize = block.length;
        byte[] packet = new byte[3 + blockSize + 2]; // Header + blockNum + complement + data + CRC
        packet[0] = headerByte;
        packet[1] = (byte) (blockNumber & 0xFF);
        packet[2] = (byte) (255 - (blockNumber & 0xFF));
        System.arraycopy(block, 0, packet, 3, blockSize);

        int crc = calculateCRC16(block);
        packet[3 + blockSize] = (byte) ((crc >> 8) & 0xFF);
        packet[3 + blockSize + 1] = (byte) (crc & 0xFF);
        return packet;
    }

    /** Receive data using XMODEM protocol (supports 4096, 1024 and 128-byte blocks) */
    public byte[] receive() throws IOException {
        return receive(-1);
    }

    /**
     * Receive data using XMODEM protocol.
     *
     * @param expectedDataLength expected compressed payload length in bytes, or -1 if unknown
     * @return received bytes; when expectedDataLength is known the result is trimmed to that length
     *     (dropping final-block padding, or null if the data is shorter), otherwise trailing
     *     padding is removed
     */
    public byte[] receive(int expectedDataLength) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        long written = receiveInto(expectedDataLength, buffer);
        if (written < 0) {
            return null;
        }
        byte[] result = buffer.toByteArray();
        if (expectedDataLength > 0) {
            return enforceExpectedLength(result, expectedDataLength);
        }
        return removePadding(result);
    }

    /**
     * Receive data using XMODEM, streaming each verified block into {@code sink} as it arrives so
     * callers can stage large payloads on disk instead of buffering them in memory. When {@code
     * expectedDataLength} is known, at most that many bytes are written — trailing padding of the
     * final block is dropped — and a clean-but-short transfer is reported by returning fewer bytes
     * than expected rather than failing.
     *
     * @return the number of bytes written to the sink, or -1 if the transfer failed (handshake
     *     rejection, sender cancel, or retry exhaustion)
     */
    public long receiveInto(int expectedDataLength, OutputStream sink) throws IOException {
        cancelSignalled = false;
        // A transfer aborted right after a lone-'[' pushback must not leak its pushed-back byte
        // into the next transfer: this instance is reused across reconnects.
        pushedBackByte = -1;
        owedAck = -1;
        rejectedHeaders.clear();
        // Capture the port session this transfer runs on; loop heads abort when it changes.
        transferSessionEpoch = serialPort.currentEpoch();

        // Initiate transfer by sending 'C' for CRC mode
        if (!initiateReceive()) {
            // Try to collect a bit more context for diagnostics
            boolean portOpen = serialPort.isOpen();
            int availableBytes = 0;
            try {
                availableBytes = serialPort.available();
            } catch (IOException e) {
                // Ignore, we are already failing the transfer
            }

            String detailedMessage =
                    "Failed to initiate transfer: "
                            + "no response from sender within the "
                            + RECEIVE_HANDSHAKE_WINDOW_MS
                            + "ms handshake window"
                            + " (portOpen="
                            + portOpen
                            + ", bytesAvailable="
                            + availableBytes
                            + ")";
            reportError(detailedMessage);

            // Best-effort cancel to put the sender (if any) into a known state
            try {
                sendCancelIfSessionCurrent();
            } catch (IOException e) {
                // Ignore secondary failure during cancel
            }

            return -1;
        }

        // Initialize transfer tracking
        transferStartTime = System.currentTimeMillis();
        totalBytesTransferred = 0;
        int expectedTotalBlocks =
                expectedDataLength > 0 ? estimateTotalBlocks(expectedDataLength) : -1;

        int expectedBlockNumber = 1;
        int retryCount = 0;
        int unexpectedControlFrames = 0;
        long written = 0;
        boolean transferCompleted = false;
        long headerDeadline = System.currentTimeMillis() + TIMEOUT_MS;
        boolean keepHeaderDeadline = false;

        try {
            while (true) {
                assertSessionCurrent();
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Read interrupted");
                }
                if (!keepHeaderDeadline) {
                    headerDeadline = System.currentTimeMillis() + TIMEOUT_MS;
                }
                keepHeaderDeadline = false;
                // With an acknowledgement owed, the wait for the next header doubles as the
                // decision point: a sender that is still inside its window has the header on the
                // wire already, so a quiet beat here means the window ended. Answering immediately
                // would put one response back on the line per block — exactly the reverse traffic
                // this deferral exists to remove.
                int waitMs =
                        owedAck >= 0
                                ? ACK_FLUSH_QUIET_MS
                                : (int) Math.max(1, headerDeadline - System.currentTimeMillis());
                int header = readByteWithTimeout(waitMs);
                if (header < 0 && owedAck >= 0) {
                    flushOwedAck();
                    headerDeadline = System.currentTimeMillis() + TIMEOUT_MS;
                    header = readByteWithTimeout(TIMEOUT_MS);
                }

                if (header == EOT) {
                    // End of transmission
                    writeControlFrameAck();
                    transferCompleted = true;
                    break;
                }

                if (header == CAN) {
                    // The sender aborted deliberately: an expected outcome, not a link failure.
                    cancelSignalled = true;
                    reportCancelled("Transfer cancelled by sender");
                    return -1;
                }

                if (header == FRAME_START_BYTE) {
                    // A framed control line starts "[[SYNC:" — a lone '[' that is really block
                    // data must not trigger the frame path. Only when the next byte also is '['
                    // does the interleaved-frame read run; otherwise the '[' is treated as an
                    // unexpected header byte (bounded by the retry budget, like every other
                    // garbage byte) and the peeked byte is pushed back so the block parser
                    // still sees it. Without this, one 0x5B data byte at a block boundary sent
                    // the loop into the frame reader, which swallowed the resent block as a
                    // "truncated line" without consuming a retry — wedging the session forever.
                    int second = readByteWithTimeout(INTERLEAVE_ACK_TIMEOUT_MS);
                    if (second == FRAME_START_BYTE) {
                        InterleavedFrameOutcome outcome =
                                consumeInterleavedFrameAfterSecondBracket();
                        if (outcome == InterleavedFrameOutcome.CANCEL) {
                            cancelSignalled = true;
                            reportCancelled("Transfer cancelled by sender");
                            return -1;
                        }
                        if (outcome == InterleavedFrameOutcome.HANDLED) {
                            unexpectedControlFrames = 0;
                            writeControlFrameAck();
                        } else {
                            if (outcome == InterleavedFrameOutcome.UNEXPECTED
                                    && ++unexpectedControlFrames >= MAX_UNEXPECTED_CONTROL_FRAMES) {
                                reportError("Peer is no longer sending blocks, aborting transfer");
                                sendCancelIfSessionCurrent();
                                return -1;
                            }
                            retryCount++;
                            if (retryCount > MAX_RETRIES) {
                                reportError(
                                        "Too many errors, aborting transfer"
                                                + rejectedHeaderDetail());
                                sendCancelIfSessionCurrent();
                                return -1;
                            }
                            keepHeaderDeadline = true;
                        }
                        continue;
                    }
                    if (second >= 0) {
                        pushedBackByte = second;
                    }
                    // Fall through: the switch below NAKs the stray '[' and advances retryCount.
                }

                // Determine block size based on header
                int blockSize;
                switch (header) {
                    case STX4K, STX4K_WINDOWED -> blockSize = BLOCK_SIZE_4K;
                    case STX, STX_WINDOWED -> blockSize = BLOCK_SIZE_1K;
                    case SOH, SOH_WINDOWED -> blockSize = BLOCK_SIZE_128;
                    default -> {
                        retryCount++;
                        if (rejectedHeaders.size() < 16) {
                            rejectedHeaders.add(header);
                        }
                        if (retryCount > MAX_RETRIES) {
                            reportError(
                                    "Too many errors, aborting transfer" + rejectedHeaderDetail());
                            sendCancelIfSessionCurrent();
                            return -1;
                        }
                        writeResponse(NAK, expectedBlockNumber);
                        continue;
                    }
                }
                // Every block carries its own mode marker, so the response framing follows the
                // header that was actually read rather than a handshake byte that noise may have
                // eaten between the two ends.
                windowedMode =
                        header == STX4K_WINDOWED
                                || header == STX_WINDOWED
                                || header == SOH_WINDOWED;

                // Read block number and its complement. A read timeout returns -1; masking it
                // into a data byte (turning -1 into 0xFF) fabricates corruption that never
                // happened on the wire. Treat an incomplete header as a failed block instead,
                // failing fast so one silent-sender round costs a single timeout.
                int blockNum = readByteWithTimeout(TIMEOUT_MS);
                int blockNumComplement = blockNum < 0 ? -1 : readByteWithTimeout(TIMEOUT_MS);
                if (blockNum < 0 || blockNumComplement < 0) {
                    retryCount++;
                    if (retryCount > MAX_RETRIES) {
                        reportError("Timed out reading block number, aborting transfer");
                        sendCancelIfSessionCurrent();
                        return -1;
                    }
                    writeResponse(NAK, expectedBlockNumber);
                    continue;
                }

                // Verify block number
                if (blockNum + blockNumComplement != 255) {
                    // Drain stale data block + CRC from the current (failed) block so
                    // they are not misread as block headers on subsequent loop iterations.
                    // Each misread would consume retries and eventually abort the transfer.
                    try {
                        for (int i = 0; i < blockSize + 2 && serialPort.available() > 0; i++) {
                            serialPort.read();
                        }
                    } catch (IOException ignored) {
                    }
                    // The mismatch itself must consume a retry too: a sender whose resends stay
                    // aligned to a header byte re-enters this branch indefinitely otherwise, and
                    // the transfer would only end once the read timeouts exhaust another path's
                    // budget.
                    retryCount++;
                    if (retryCount > MAX_RETRIES) {
                        reportError("Too many block number errors, aborting transfer");
                        sendCancelIfSessionCurrent();
                        return -1;
                    }
                    writeResponse(NAK, expectedBlockNumber);
                    continue;
                }

                // Read data block
                byte[] block = serialPort.readExact(blockSize, TIMEOUT_MS);

                // Read CRC (2 bytes, high byte first). A timeout (-1) must fail the block
                // right there: it means the trailer never arrived, not that the CRC byte was
                // 0xFF. Failing immediately also keeps one silent-sender round at a single
                // timeout instead of two back-to-back ones.
                int crcHigh = readByteWithTimeout(TIMEOUT_MS);
                if (crcHigh < 0) {
                    retryCount++;
                    if (retryCount > MAX_RETRIES) {
                        reportError("Timed out reading block CRC, aborting transfer");
                        sendCancelIfSessionCurrent();
                        return -1;
                    }
                    writeResponse(NAK, expectedBlockNumber);
                    continue;
                }
                int crcLow = readByteWithTimeout(TIMEOUT_MS);
                if (crcLow < 0) {
                    retryCount++;
                    if (retryCount > MAX_RETRIES) {
                        reportError("Timed out reading block CRC, aborting transfer");
                        sendCancelIfSessionCurrent();
                        return -1;
                    }
                    writeResponse(NAK, expectedBlockNumber);
                    continue;
                }
                int receivedCrc = ((crcHigh & 0xFF) << 8) | (crcLow & 0xFF);

                // Verify CRC
                int calculatedCrc = calculateCRC16(block);
                if (receivedCrc != calculatedCrc) {
                    retryCount++;
                    if (retryCount > MAX_RETRIES) {
                        reportError("Too many CRC errors, aborting transfer");
                        sendCancelIfSessionCurrent();
                        return -1;
                    }
                    writeResponse(NAK, expectedBlockNumber);
                    continue;
                }

                // Check block number. A windowed sender resends from the first unacknowledged
                // block, so any block number behind the expected one is a resend this receiver
                // already saved — the sender never advances past an unacknowledged block. The
                // modular distance separates "behind" from "ahead" without a 256-entry history.
                int distance = (expectedBlockNumber - blockNum) & 0xFF;
                boolean duplicate = windowedMode ? distance > 0 && distance < 128 : distance == 1;
                if (distance == 0) {
                    int toWrite = blockSize;
                    if (expectedDataLength >= 0 && written + toWrite > expectedDataLength) {
                        toWrite = (int) (expectedDataLength - written);
                    }
                    if (toWrite > 0) {
                        sink.write(block, 0, toWrite);
                        written += toWrite;
                    }
                    expectedBlockNumber++;
                    retryCount = 0;
                    unexpectedControlFrames = 0;
                    boolean acked = acknowledgeBlock(blockNum);
                    totalBytesTransferred += blockSize;
                    reportProgress(
                            expectedBlockNumber - 1, expectedTotalBlocks, totalBytesTransferred);
                    // Block boundary on the receive side: with the acknowledgement actually on the
                    // line the sender will not write the next header until it has processed it, so
                    // the reverse direction is idle. A deferred acknowledgement leaves the sender
                    // streaming, and this is not a safe place for a queued shared text.
                    if (acked && receiveBoundaryHook != null) {
                        receiveBoundaryHook.sendBetweenReceivedBlocks();
                    }
                } else if (duplicate) {
                    // A resend means the sender did not see an acknowledgement, so answer at once
                    // with the highest block stored so far — never with the duplicate's own number,
                    // which would tell the sender to resend everything above it.
                    owedAck = expectedBlockNumber - 1;
                    flushOwedAck();
                } else {
                    // Out of sequence
                    writeResponse(NAK, blockNum);
                }
            }

            return written;
        } finally {
            // sessionStillCurrent(): a torn-down session must exit silently. After a reconnect
            // these streams belong to the NEW session, and a CAN written by the old session's
            // abort path would corrupt it.
            if (!transferCompleted && !cancelSignalled && sessionStillCurrent()) {
                // Every exit that is not a clean EOT must leave the sender told to stop. The
                // retry-exhaustion exits above already sent CAN on their way out and firing
                // again here is deliberate: CANs are idempotent, and a few spaced re-sends are
                // what keep a single lost CAN from being fatal anyway. The exit this finally
                // actually covers is an IOException escaping the block read (typically a read
                // timeout when the sender stalled mid-block), which otherwise sends nothing.
                // Without it the sender keeps streaming the rest of the file into a receiver
                // that has given up, and those orphaned bytes are later misread by the command
                // listener.
                sendCancelWithRetry();
            }
        }
    }

    /**
     * Re-send the CAN abort signal a few times, spaced out. A receiver that is about to hand the
     * line back to the command listener cannot afford a single lost CAN: if the sender misses it,
     * its remaining blocks become stray data on an otherwise idle session. Costs nothing on a
     * healthy link because the writer flushes immediately.
     *
     * <p>Stops early on interrupt (checked at the head of each round, not only when a sleep throws)
     * so a cancel-driven shutdown does not have to wait out the retries, and likewise on a
     * port-session change: the streams then belong to the new session, and a stale CAN would
     * corrupt it. Also skips the trailing pause so nothing is slept after the final attempt.
     */
    private void sendCancelWithRetry() {
        for (int attempt = 0; attempt < CAN_RESEND_ATTEMPTS; attempt++) {
            if (Thread.currentThread().isInterrupted() || !sessionStillCurrent()) {
                return;
            }
            try {
                sendCancel();
            } catch (IOException e) {
                // The port is already unusable; abandoning further sends loses nothing.
                return;
            }
            boolean lastAttempt = attempt == CAN_RESEND_ATTEMPTS - 1;
            if (lastAttempt) {
                break;
            }
            try {
                Thread.sleep(CAN_RESEND_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean waitForHandshake() throws IOException {
        long startTime = System.currentTimeMillis();
        // The receiver offers 'W' (windowed) or 'C' (classic). The first offer seen decides this
        // transfer's mode; a windowed offer is echoed so the receiver knows the window is
        // understood. A receiver that does not know 'W' only ever sends 'C', so an old peer simply
        // keeps both ends on the classic path.
        while (serialPort.available() > 0) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            if (acceptHandshakeByte(readBufferedByteConsumingFrames())) {
                return true;
            }
        }

        while (System.currentTimeMillis() - startTime < HANDSHAKE_TIMEOUT_MS) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            if (acceptHandshakeByte(readResponseByteConsumingFrames(1000))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Acts on one handshake byte: 'C' selects classic mode, 'W' selects windowed mode and is echoed
     * back (the receiver waits for that echo before it starts its receive loop). Anything else — a
     * NAK asking for checksum mode, or stray line noise — is ignored and the wait continues.
     */
    private boolean acceptHandshakeByte(int value) throws IOException {
        if (value == C) {
            windowedMode = false;
            return true;
        }
        if (value == WINDOWED && windowBlocks > 1) {
            windowedMode = true;
            serialPort.write(WINDOWED);
            return true;
        }
        // NAK means checksum mode, which this implementation does not support; anything else is
        // noise. Both are ignored: the receiver keeps offering 'C' (or 'W') until it is answered.
        return false;
    }

    /**
     * Drain any extra 'C' or NAK characters from the buffer after handshake. The receiver may have
     * sent multiple 'C' chars before the sender started listening, and these stale chars could
     * interfere with ACK detection during block sending.
     *
     * <p>Conservative connections (every connection's first session, and every session after a
     * straggler was observed) wait out the fixed pause first so an in-flight 'C' straggler arrives
     * and is cleared here. Fast connections — one session already completed without any straggler —
     * skip the pause: a straggler then lands at the first block's ACK position, where it costs one
     * re-send the receiver's duplicate-block ACK absorbs, and the observation re-arms the
     * conservative pause for the rest of the connection. The drain loop itself always runs: bytes
     * already buffered when the handshake completed are cleared either way.
     */
    private boolean drainExtraHandshakeChars() throws IOException {
        if (!fastDrainArmed) {
            // Small delay to let any in-flight 'C' chars arrive
            try {
                Thread.sleep(HANDSHAKE_DRAIN_PAUSE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Transfer interrupted");
            }
        }

        // Drain any 'C' or NAK chars that arrived during the pause. Receiver-originated
        // frames are consumed whole so their bracket prefix cannot poison the block ACK reads.
        while (serialPort.available() > 0) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            int b = readBufferedByteConsumingFrames();
            if (b == CAN || cancelSignalled) {
                cancelSignalled = true;
                return false;
            }
            if (b >= 0 && b != C && b != NAK) {
                // Unexpected byte, stop draining
                break;
            }
        }
        return !cancelSignalled;
    }

    private boolean initiateReceive() throws IOException {
        serialPort.clearInputBuffer();
        windowedMode = false;

        // Offer windowed mode when this end can take a window, alternating with the classic 'C' so
        // a sender that does not know 'W' still connects on the next cycle. Re-sending every
        // HANDSHAKE_RESEND_INTERVAL_MS keeps a lost offer from costing a full handshake second.
        boolean windowOffer = windowBlocks > 1;
        boolean offerWindow = windowOffer;

        long deadline = System.currentTimeMillis() + RECEIVE_HANDSHAKE_WINDOW_MS;
        while (System.currentTimeMillis() < deadline) {
            assertSessionCurrent();
            serialPort.write(offerWindow ? WINDOWED : C);
            offerWindow = windowOffer && !offerWindow;

            long waitStart = System.currentTimeMillis();
            while (System.currentTimeMillis() - waitStart < HANDSHAKE_RESEND_INTERVAL_MS) {
                assertSessionCurrent();
                if (serialPort.available() > 0) {
                    int first = serialPort.read() & 0xFF;
                    // The sender echoes 'W' when it understood the offer; that byte is consumed
                    // here because it is not a block header. Anything else is the stream's first
                    // real byte and is pushed back for the receive loop. Response framing is still
                    // switched per block from its header, so a lost echo cannot desync the ends;
                    // seeing the echo only settles the framing for a session with no blocks (EOT).
                    if (first == WINDOWED) {
                        windowedMode = true;
                    } else {
                        pushedBackByte = first;
                    }
                    return true;
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Write one flow-control response to a data block. Windowed mode appends the block number so
     * the sender can map every acknowledgement to its block even after one acknowledgement is lost.
     * Control-frame answers (EOT, interleaved frames) use {@link #writeControlFrameAck()} instead.
     */
    private void writeResponse(byte control, int blockNumber) throws IOException {
        if (!windowedMode) {
            serialPort.write(control);
            return;
        }
        serialPort.write(new byte[] {control, (byte) (blockNumber & 0xFF)});
    }

    /**
     * Write the answer to a control frame. Classic mode answers with the usual single ACK; windowed
     * mode answers with {@link #WINDOW_FRAME_ACK}, which is distinct from the ACK + block-number
     * framing of data-block acknowledgements and so cannot swallow one that was already in flight.
     */
    private void writeControlFrameAck() throws IOException {
        serialPort.write(windowedMode ? WINDOW_FRAME_ACK : ACK);
    }

    /**
     * Records that this block is stored and decides whether the sender may be told yet. In classic
     * mode the answer is always now — a single byte back is what the old sender is waiting for. In
     * windowed mode the acknowledgement is cumulative and deferred: it goes out when the block
     * completes a window, or from the quiet-wait at the loop head once the sender has stopped.
     *
     * @return true when a response actually went on the line, which is the only moment the reverse
     *     direction is free for an interleaved frame
     */
    private boolean acknowledgeBlock(int blockNumber) throws IOException {
        owedAck = blockNumber;
        if (!windowedMode || blockNumber % windowBlocks == 0) {
            flushOwedAck();
            return true;
        }
        return false;
    }

    /** Puts the owed cumulative acknowledgement on the line, if there is one. */
    private void flushOwedAck() throws IOException {
        if (owedAck < 0) {
            return;
        }
        writeResponse(ACK, owedAck);
        owedAck = -1;
    }

    private boolean sendBlock(byte[] block, int blockNumber, byte headerByte) throws IOException {
        byte[] packet = buildPacket(block, blockNumber, headerByte);

        for (int retry = 0; retry < MAX_RETRIES; retry++) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            // Clear any stale 'C' chars before sending (especially on retry). A queued
            // receiver-originated frame is consumed whole: nibbling only its first byte here
            // would leave a de-bracketed line that desynchronizes every later response read.
            while (serialPort.available() > 0) {
                int stale = readBufferedByteConsumingFrames();
                if (stale == CAN || cancelSignalled) {
                    cancelSignalled = true;
                    return false;
                }
                if (stale >= 0 && stale != C && stale != NAK) {
                    break; // Unexpected byte, stop draining
                }
            }

            serialPort.write(packet);

            int response = readResponseByteConsumingFrames(TIMEOUT_MS);
            if (response == ACK) {
                // The receiver has provably left its handshake, so from now on a 'C' read at any
                // response position can only be a straggler (see firstBlockAckSeen).
                firstBlockAckSeen = true;
                return true;
            }
            if (response == CAN) {
                cancelSignalled = true;
                return false;
            }
            if (response == C) {
                noteStraggler("block " + blockNumber + "'s ACK position");
            }
            // NAK, 'C' (stale handshake char past the skip bound, or a live handshake retry when
            // block 1 never arrived), or timeout - retry
        }
        return false;
    }

    private boolean sendEOT() throws IOException {
        for (int retry = 0; retry < MAX_RETRIES; retry++) {
            assertSessionCurrent();
            assertTransferNotInterrupted();
            serialPort.write(EOT);
            if (windowedMode) {
                // Duplicate block acknowledgements from an earlier resend may still be on the
                // line ahead of the EOT's answer: skip each ACK/NAK + number pair instead of
                // treating its ACK byte as the EOT acknowledgement.
                long deadline = System.currentTimeMillis() + TIMEOUT_MS;
                while (true) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        break;
                    }
                    int response = readResponseByteConsumingFrames((int) remaining);
                    if (response < 0) {
                        break;
                    }
                    if (response == WINDOW_FRAME_ACK) {
                        return true;
                    }
                    if (response == CAN) {
                        cancelSignalled = true;
                        return false;
                    }
                    if (response == ACK || response == NAK) {
                        int number =
                                readByteWithTimeout(
                                        (int) Math.max(1, deadline - System.currentTimeMillis()));
                        if (number < 0) {
                            break;
                        }
                        continue;
                    }
                    if (response == C) {
                        noteStraggler("the EOT ACK position");
                    }
                }
                continue;
            }
            int response = readResponseByteConsumingFrames(TIMEOUT_MS);
            if (response == ACK) {
                return true;
            }
            if (response == CAN) {
                cancelSignalled = true;
                return false;
            }
            if (response == C) {
                noteStraggler("the EOT ACK position");
            }
        }
        return false;
    }

    /**
     * Send one framed control line in the gap between two data blocks and wait for the receiver's
     * answer. The receiver consumes the frame at the block-header position of its receive loop and
     * acknowledges it after handling, so the file session continues untouched. In windowed mode the
     * answer is {@link #WINDOW_FRAME_ACK}, distinct from the ACK/NAK + block-number framing; any
     * block responses already on the line before it are deferred for the window collector instead
     * of being mistaken for the frame's answer. Retries resend the whole frame; duplicate delivery
     * is harmless because interleaved payloads carry their own dedupe key (e.g. the shared-text
     * timestamp). A CAN response aborts the send session the same way a cancel during a block wait
     * does.
     *
     * @return true if the frame was acknowledged, false after {@link #MAX_INTERLEAVE_RETRIES}
     *     unacknowledged attempts (the caller should let the file session continue)
     */
    public boolean sendInterleavedFrame(byte[] frame) throws IOException {
        for (int attempt = 0; attempt < MAX_INTERLEAVE_RETRIES; attempt++) {
            assertSessionCurrent();
            serialPort.write(frame);
            long deadline = System.currentTimeMillis() + INTERLEAVE_ACK_TIMEOUT_MS;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                int response = readResponseByteConsumingFrames((int) remaining);
                if (response < 0) {
                    break;
                }
                if (response == CAN) {
                    cancelSignalled = true;
                    throw new IOException("Transfer cancelled by receiver");
                }
                if (windowedMode) {
                    if (response == WINDOW_FRAME_ACK) {
                        return true;
                    }
                    if (response == ACK || response == NAK) {
                        int number =
                                readByteWithTimeout(
                                        (int) Math.max(1, deadline - System.currentTimeMillis()));
                        if (number < 0) {
                            break;
                        }
                        deferredBlockResponses.add(new int[] {response, number});
                        continue;
                    }
                    if (response == C) {
                        noteStraggler("the interleave ACK position");
                    }
                    // Line noise or a stale control byte: keep waiting for the frame's answer
                    // within this attempt's deadline.
                    continue;
                }
                if (response == ACK) {
                    return true;
                }
                if (response == C) {
                    noteStraggler("the interleave ACK position");
                }
                // Classic NAK/unknown: retry the whole frame on the next attempt.
                break;
            }
        }
        return false;
    }

    /**
     * Read the rest of an interleaved frame line — the leading {@code "[["} was already consumed at
     * the block-header position — and classify the complete line.
     *
     * <p>A classifier/handler failure is swallowed: this runs inside the receive loop, so letting
     * it escape would skip the frame's ACK (making the sender retry or abandon the interleave) and
     * abort the file session. A bad interleaved frame must only ever cost the frame itself.
     *
     * @return the classifier's verdict, or {@code null} when the line is truncated or implausibly
     *     long: the frame is then left unacknowledged so the sender resends or gives up
     */
    private InterleavedFrameOutcome consumeInterleavedFrameAfterSecondBracket() throws IOException {
        ByteArrayOutputStream lineBytes = new ByteArrayOutputStream();
        while (true) {
            int b = readByteWithTimeout(INTERLEAVE_ACK_TIMEOUT_MS);
            if (b == -1) {
                return null;
            }
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            lineBytes.write(b);
            if (lineBytes.size() > MAX_INTERLEAVED_FRAME_BYTES) {
                return null;
            }
        }
        String line = "[[" + lineBytes.toString(StandardCharsets.UTF_8.name());
        if (interleavedFrameClassifier != null) {
            try {
                return interleavedFrameClassifier.apply(line);
            } catch (RuntimeException e) {
                // Contained on purpose: the frame is still ACKed and the session continues.
                return InterleavedFrameOutcome.HANDLED;
            }
        }
        if (interleavedFrameHandler != null) {
            try {
                interleavedFrameHandler.accept(line);
            } catch (RuntimeException e) {
                // Contained on purpose: the frame is still ACKed and the session continues.
            }
        }
        return InterleavedFrameOutcome.HANDLED;
    }

    public void sendCancelSignal() throws IOException {
        assertSessionCurrent();
        sendCancel();
    }

    /**
     * Send the CAN abort signal on behalf of a caller that pinned the port session it started on. A
     * transfer-in-progress field cannot fence this write on its own (it belongs to whichever
     * transfer ran last on this reused instance), so the caller passes the epoch explicitly.
     */
    public void sendCancelSignal(long expectedSessionEpoch) throws IOException {
        if (serialPort.currentEpoch() != expectedSessionEpoch) {
            throw new IOException("Serial session changed since the transfer started");
        }
        sendCancel();
    }

    private void sendCancel() throws IOException {
        // Send CAN twice to ensure it's received
        serialPort.write(CAN);
        serialPort.write(CAN);
    }

    /**
     * Aborts the active send operation when the worker thread was interrupted (e.g. user cancel).
     */
    private static void assertTransferNotInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("Transfer interrupted");
        }
    }

    /** True while the port session this transfer started on is still the current one. */
    private boolean sessionStillCurrent() {
        return serialPort.currentEpoch() == transferSessionEpoch;
    }

    /**
     * Aborts the transfer when the port was closed/reopened underneath it (link teardown followed
     * by a user reconnect): continuing would read and write the NEW session's stream.
     */
    private void assertSessionCurrent() throws IOException {
        if (!sessionStillCurrent()) {
            throw new IOException("Serial session changed since the transfer started");
        }
    }

    /**
     * Sends the CAN abort for a failing transfer, but only while the port session the transfer
     * started on is still current. After a teardown followed by a reconnect the port's streams
     * belong to the new session, and a CAN written by an old-session abort path would corrupt it,
     * so an old-session failure must stay silent instead.
     */
    private void sendCancelIfSessionCurrent() throws IOException {
        if (sessionStillCurrent()) {
            sendCancel();
        }
    }

    private int readByteWithTimeout(int timeoutMs) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("Read interrupted");
        }
        if (pushedBackByte >= 0) {
            int value = pushedBackByte;
            pushedBackByte = -1;
            return value;
        }
        long startTime = System.currentTimeMillis();
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Read interrupted");
            }
            if (serialPort.available() > 0) {
                return serialPort.read() & 0xFF;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Read interrupted");
            }
        }
        return -1;
    }

    /**
     * Read one buffered byte, consuming a whole interleaved frame when the byte begins one ("[["
     * prefix). Returns the byte the caller should process, or -1 when the buffer ran dry (the frame
     * case loops internally until a non-frame byte or an empty buffer). A lone '[' is noise: when a
     * follower byte was already readable, the '[' is dropped and the follower returned so no real
     * handshake/response byte is lost to the bracket.
     */
    private int readBufferedByteConsumingFrames() throws IOException {
        while (serialPort.available() > 0) {
            assertSessionCurrent();
            int b = serialPort.read() & 0xFF;
            if (b != (FRAME_START_BYTE & 0xFF)) {
                return b;
            }
            if (serialPort.available() <= 0) {
                return b; // Nothing behind the '[' yet; report it as the drained byte
            }
            int second = serialPort.read() & 0xFF;
            if (second != (FRAME_START_BYTE & 0xFF)) {
                return second;
            }
            if (consumeInterleavedFrameAfterSecondBracket() == InterleavedFrameOutcome.CANCEL) {
                cancelSignalled = true;
                return CAN & 0xFF;
            }
        }
        return -1;
    }

    /**
     * Read the peer's next single-byte response (ACK/NAK/CAN/'C'), transparently consuming any
     * interleaved frame the peer's receive loop wrote between our data blocks. Receiver-originated
     * frames are fire-and-forget — consumed and dispatched via the interleaved-frame handler, never
     * acknowledged — so this keeps reading until a non-frame byte arrives and returns that. A lone
     * '[' (line noise, not a frame start) is returned as an unexpected response byte and its peeked
     * follower is pushed back, mirroring the receive loop's header-position handling.
     *
     * <p>Once the session's first block ACK has arrived, a 'C' read here is always a handshake
     * straggler — the receiver's receive loop only writes ACK/NAK and frames; only {@code
     * initiateReceive()} writes 'C', and it has provably exited — so it is skipped and the read
     * keeps waiting for the real response, bounded by {@link #MAX_HANDSHAKE_STRAGGLERS}. Before the
     * first ACK the 'C' is returned untouched: there it may be a live handshake retry (block 1
     * never arrived) whose re-send response is the only thing that recovers the session inside the
     * receiver's handshake window.
     */
    private int readResponseByteConsumingFrames(int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int stragglers = 0;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return -1;
            }
            int b = readByteWithTimeout((int) remaining);
            if (b != (FRAME_START_BYTE & 0xFF)) {
                if (b == C && firstBlockAckSeen && stragglers < MAX_HANDSHAKE_STRAGGLERS) {
                    stragglers++;
                    noteStraggler("a post-ACK response position (skipped)");
                    continue;
                }
                return b;
            }
            int second =
                    readByteWithTimeout((int) Math.max(1, deadline - System.currentTimeMillis()));
            if (second != (FRAME_START_BYTE & 0xFF)) {
                if (second >= 0) {
                    pushedBackByte = second;
                }
                return b;
            }
            if (consumeInterleavedFrameAfterSecondBracket() == InterleavedFrameOutcome.CANCEL) {
                cancelSignalled = true;
                return CAN & 0xFF;
            }
            // Frame consumed; keep waiting for the actual response byte.
        }
    }

    /** Calculate CRC-16-CCITT */
    public static int calculateCRC16(byte[] data) {
        int crc = 0;
        for (byte b : data) {
            crc = crc ^ ((b & 0xFF) << 8);
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc = crc << 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    private byte[] removePadding(byte[] data) {
        if (data == null || data.length == 0) {
            return data;
        }

        // Find the last non-padding byte
        int endIndex = data.length;
        while (endIndex > 0 && data[endIndex - 1] == PADDING) {
            endIndex--;
        }

        if (endIndex == data.length) {
            return data;
        }

        byte[] result = new byte[endIndex];
        System.arraycopy(data, 0, result, 0, endIndex);
        return result;
    }

    private byte[] enforceExpectedLength(byte[] data, int expectedDataLength) {
        if (data == null) {
            return null;
        }

        if (data.length < expectedDataLength) {
            reportError(
                    "Received data length "
                            + data.length
                            + " bytes is shorter than expected "
                            + expectedDataLength
                            + " bytes");
            return null;
        }

        if (data.length == expectedDataLength) {
            return data;
        }

        return Arrays.copyOf(data, expectedDataLength);
    }

    private void reportProgress(int currentBlock, int totalBlocks, long bytesTransferred) {
        if (progressListener != null) {
            double speedBytesPerSec = calculateSpeed(bytesTransferred);
            progressListener.onProgress(
                    currentBlock, totalBlocks, bytesTransferred, speedBytesPerSec);
        }
    }

    /** Calculate transfer speed in bytes per second */
    private double calculateSpeed(long bytesTransferred) {
        long elapsed = System.currentTimeMillis() - transferStartTime;
        if (elapsed <= 0) {
            return 0;
        }
        return (bytesTransferred * 1000.0) / elapsed;
    }

    private BlockFormat selectBlockFormat(int remainingBytes) {
        if (remainingBytes >= BLOCK_SIZE_4K) {
            return new BlockFormat(BLOCK_SIZE_4K, STX4K);
        }
        if (remainingBytes >= BLOCK_SIZE_1K) {
            return new BlockFormat(BLOCK_SIZE_1K, STX);
        }
        // Tails of 129..1023 bytes walk out as several 128-byte blocks: a single padded 1K
        // block would push up to ~900 bytes of CTRL-Z padding across the line for nothing.
        return new BlockFormat(BLOCK_SIZE_128, SOH);
    }

    private int estimateTotalBlocks(int dataLength) {
        int remaining = dataLength;
        int blocks = 0;
        while (remaining > 0) {
            BlockFormat format = selectBlockFormat(remaining);
            blocks++;
            remaining -= Math.min(remaining, format.size());
        }
        return blocks;
    }

    private void reportError(String message) {
        // Remember the last error so higher-level layers can include it
        // in their own exception / log messages.
        this.lastErrorMessage = message;
        if (progressListener != null) {
            progressListener.onError(message);
        }
    }

    /**
     * Report a deliberate peer cancel: remembered for diagnostics like an error, but surfaced
     * through {@link TransferProgressListener#onCancelled} so listeners log it as a normal event
     * instead of raising an ERROR.
     */
    private void reportCancelled(String message) {
        this.lastErrorMessage = message;
        if (progressListener != null) {
            progressListener.onCancelled(message);
        }
    }

    /** Surface a benign-but-notable protocol event as a log line, not an error. */
    private void reportNotice(String message) {
        if (progressListener != null) {
            progressListener.onNotice(message);
        }
    }

    /**
     * Records a handshake straggler 'C' observed at a response position. A straggler is evidence
     * the link does not settle immediately after the handshake, so it also retires the fast drain
     * for the rest of the connection: the next session (and every one after it) waits out the
     * conservative pause again. Benign by construction — the receiver absorbs the duplicate block a
     * straggler at a pre-ACK position triggers — but worth a log line: it is the field evidence for
     * whether stragglers happen at all, and in which band.
     */
    private void noteStraggler(String where) {
        sessionSawStraggler = true;
        if (fastDrainArmed) {
            fastDrainArmed = false;
            reportNotice(
                    "Stray handshake 'C' read at "
                            + where
                            + "; re-armed the conservative "
                            + HANDSHAKE_DRAIN_PAUSE_MS
                            + "ms drain for this connection");
        } else {
            reportNotice("Stray handshake 'C' read at " + where + " (conservative drain)");
        }
    }

    private record BlockFormat(int size, byte header) {}

    /**
     * Get the last error message reported by this transfer instance. May return null if no error
     * has occurred yet.
     */
    public String getLastErrorMessage() {
        return lastErrorMessage;
    }

    /**
     * Whether the last transfer failure was a peer cancel (CAN signal) rather than a genuine
     * communication problem. Reset at the start of every send/receive.
     */
    public boolean wasCancelSignalled() {
        return cancelSignalled;
    }

    /**
     * Forgets a peer cancel recorded by an earlier transfer. A caller that can fail before the
     * XMODEM phase (e.g. on a lost transfer ACK) resets it, so the cancel of a previous session is
     * not reported against a failure that never reached the wire.
     */
    public void clearCancelSignalled() {
        cancelSignalled = false;
    }

    /** Classification of a framed line encountered at an XMODEM block/response boundary. */
    public enum InterleavedFrameOutcome {
        /** Normal interleaved frame (e.g. SHARED_TEXT); ACK and keep waiting. */
        HANDLED,
        /** Peer sent a cancel frame; abort the XMODEM session as cancelled by peer. */
        CANCEL,
        /** Control-plane frame from an idle peer (e.g. HEARTBEAT); do not ACK or reset waits. */
        UNEXPECTED
    }

    /** Outcome of a between-blocks interleave attempt. */
    public enum InterleaveResult {
        /** No interleave-eligible payload was pending; later boundaries should keep asking. */
        NOTHING_PENDING,
        /** A frame was sent and acknowledged by the receiver. */
        SENT,
        /**
         * A pending payload existed but could not be delivered inline; the hook should not be asked
         * again until the next session, and the payload waits for the regular flush points.
         */
        FAILED
    }

    /**
     * Hook invoked between two data blocks of a send session, while the receiver is idle waiting
     * for the next block header. Lets higher layers interleave a short higher-priority frame (e.g.
     * a queued shared text) on the otherwise idle line.
     */
    public interface BlockBoundaryHook {
        InterleaveResult sendBetweenBlocks() throws IOException;
    }

    /**
     * Hook invoked between two data blocks of a receive session, right after this side ACKed a
     * block and before it waits for the next block header — the reverse direction is idle then.
     * Lets the receiving side interleave a short frame (e.g. a queued shared text) of its own.
     *
     * <p>Any frame the hook writes is fire-and-forget: the sender's response reads consume and
     * dispatch it without acknowledging, so the hook must not block waiting for a reply — the next
     * block header can arrive at any moment.
     */
    public interface ReceiveBoundaryHook {
        void sendBetweenReceivedBlocks() throws IOException;
    }

    /** Progress listener interface for transfer status updates */
    public interface TransferProgressListener {
        void onProgress(
                int currentBlock, int totalBlocks, long bytesTransferred, double speedBytesPerSec);

        void onError(String message);

        /** A deliberate cancel (CAN signal) ended the transfer; an expected, benign outcome. */
        default void onCancelled(String message) {}

        /**
         * A benign-but-notable protocol event (e.g. an observed handshake straggler 'C'), worth a
         * log line but not an error entry.
         */
        default void onNotice(String message) {}
    }
}
