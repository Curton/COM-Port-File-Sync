package com.filesync.serial;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class XModemTransferTest {

    @Test
    void receiveTrailingCtrlZHandlingDependsOnExpectedLength() throws IOException {
        byte[] payload = {'A', 0x1A};
        byte[] frame = buildSohFrame(payload);

        TestSerialPortManager serialPort = new TestSerialPortManager(frame);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        byte[] result = transfer.receive(payload.length);

        assertNotNull(result);
        assertArrayEquals(payload, result);

        serialPort = new TestSerialPortManager(frame);
        transfer = new XModemTransfer(serialPort);
        result = transfer.receive(-1);

        assertArrayEquals(new byte[] {'A'}, result);
    }

    @Test
    void receiveIntoCapsWritesAtExpectedLength() throws IOException {
        byte[] payload = new byte[300];
        Arrays.fill(payload, (byte) 'x');
        TestSerialPortManager serialPort = new TestSerialPortManager(buildMultiBlockFrame(payload));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(100, sink);

        assertEquals(100, written, "Trailing block padding must not reach the sink");
        assertArrayEquals(Arrays.copyOf(payload, 100), sink.toByteArray());
    }

    @Test
    void receiveIntoReturnsMinusOneWhenSenderCancels() throws IOException {
        TestSerialPortManager serialPort =
                new TestSerialPortManager(new byte[] {XModemTransfer.CAN});
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        assertEquals(-1, transfer.receiveInto(100, sink), "A sender cancel must report failure");
        assertEquals(0, sink.size());
    }

    @Test
    @Timeout(20)
    void receiveAbortsAfterRepeatedBlockNumberMismatches() throws IOException {
        // Minimal input that keeps the receive loop inside the block-number-mismatch branch: each
        // round is SOH + a block number + a complement that does not sum to 255, followed by
        // exactly the blockSize + 2 bytes that path drains, so the next round starts on a fresh
        // header byte. A peer resending a corrupt block at a fixed stride produces this shape, and
        // it is the one shape in which the mismatch path can be re-entered indefinitely.
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        for (int i = 0; i < 500; i++) {
            stream.write(XModemTransfer.SOH);
            stream.write(1);
            stream.write(0); // 1 + 0 != 255
            stream.write(new byte[130], 0, 130);
        }
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(stream.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(128, sink);

        assertEquals(-1, written, "Repeated block number mismatches must abort the transfer");
        assertEquals(0, sink.size(), "Nothing may be written for a rejected block");
        assertTrue(
                transfer.getLastErrorMessage().contains("block number"),
                "The mismatch path must be the one that gives up, got: "
                        + transfer.getLastErrorMessage());
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}) <= 20,
                "A handful of NAKs must be enough to abort, not one per resent block");
    }

    @Test
    @Timeout(20)
    void receiveFailureResendsCancelSoOneLostCanDoesNotOrphanTheSender() {
        // The block data read hitting end-of-stream escapes receiveInto as an IOException.
        // That exit must tell the sender to stop with several spaced-out abort signals: a
        // single lost CAN would leave the sender streaming into a session the command
        // listener has already taken back.
        byte[] partial = {XModemTransfer.SOH, 1, (byte) 254, 'a', 'b', 'c'};
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(partial);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        assertThrows(IOException.class, () -> transfer.receiveInto(128, sink));
        assertEquals(0, sink.size());

        assertEquals(
                6,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}),
                "sendCancel writes 2 CAN bytes per call; the finally must run it 3 times");
    }

    @Test
    @Timeout(20)
    void receiveCompletionSendsNoCancelSignal() throws IOException {
        // The cancel safety net in the finally must not fire after a clean EOT: extra CAN
        // bytes on a healthy session would appear as stray data to the command listener.
        byte[] payload = {'A'};
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(buildSohFrame(payload));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] result = transfer.receive(payload.length);

        assertArrayEquals(payload, result);
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}),
                "a clean EOT must not be followed by any CAN byte");
    }

    @Test
    void receiveReturnsNullWhenCleanTransferIsShorterThanExpected() throws IOException {
        byte[] payload = {'A'};
        TestSerialPortManager serialPort = new TestSerialPortManager(buildSohFrame(payload));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertNull(
                transfer.receive(200),
                "A clean-but-short transfer must fail the known-length contract");
    }

    @Test
    @Timeout(20)
    void sendSucceedsWhenHandshakeCharArrivesBeforeSendStarts() throws IOException {
        // The receiver ACKs the transfer command and sends its 'C' immediately; by the time the
        // sender enters the XMODEM phase the 'C' is usually already buffered. Purging the input
        // here discarded it and stalled the session for a full receiver re-send cycle.
        byte[] input = {
            XModemTransfer.C,
            XModemTransfer.ACK, // consumed by drainExtraHandshakeChars
            XModemTransfer.ACK, // consumed by sendBlock's stale-char drain
            XModemTransfer.ACK, // acknowledges the data block
            XModemTransfer.ACK // acknowledges the EOT
        };
        PurgingTestSerialPortManager serialPort = new PurgingTestSerialPortManager(input);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(new byte[10]), "an early 'C' must complete the handshake");
    }

    @Test
    @Timeout(20)
    void sendDrainsInFlightHandshakeCharWithoutResendingBlock() throws IOException {
        // A straggler 'C' that lands during the 50ms drain pause must be cleared there: the
        // first block is written exactly once.
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[] {XModemTransfer.C},
                        new byte[] {
                            XModemTransfer.C, // straggler handshake char, drained
                            XModemTransfer.ACK, // consumed by drainExtraHandshakeChars
                            XModemTransfer.ACK, // consumed by sendBlock's stale-char drain
                            XModemTransfer.ACK, // acknowledges the data block
                            XModemTransfer.ACK // acknowledges the EOT
                        },
                        StagedTestSerialPortManager.Release.AFTER_DRAIN_PAUSE);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(new byte[10]), "an in-flight straggler 'C' must be drained");

        assertEquals(1, countDataPackets(serialPort.getWrites()), "the block must not be re-sent");
    }

    @Test
    @Timeout(20)
    void sendRecoversViaBlockResendWhenHandshakeCharOutrunsDrainWindow() throws IOException {
        // A straggler 'C' that arrives only once the sender has written its first block is read
        // at the block's ACK position instead; that must cost exactly one block re-send, not the
        // session — the receiver ACKs duplicate blocks.
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[] {XModemTransfer.C},
                        new byte[] {
                            XModemTransfer.C, // straggler read at the ACK position, triggers retry
                            XModemTransfer.ACK, // consumed by the retry's stale-char drain
                            XModemTransfer.ACK, // acknowledges the re-sent block
                            XModemTransfer.ACK // acknowledges the EOT
                        },
                        StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(new byte[10]), "a late straggler 'C' must not fail the session");

        assertEquals(2, countDataPackets(serialPort.getWrites()), "the miss costs one re-send");
    }

    @Test
    @Timeout(20)
    void sendSkipsAStragglerAtTheEotAckPositionWithoutResendingEot() throws IOException {
        // Two blocks (4200 bytes), so the EOT is answered well after the session's first ACK: a
        // stray 'C' at the EOT response position is provably a handshake straggler and must be
        // skipped. Returning it instead would re-send the EOT, and the receiver — already back at
        // its command listener — would read that EOT as garbage.
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.writeBytes(buildInput(XModemTransfer.C, 5));
        script.write(XModemTransfer.C); // straggler at the EOT response position, skipped
        script.write(XModemTransfer.ACK); // acknowledges the EOT
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(new byte[4200]), "the session must complete past the straggler");

        assertEquals(2, countDataPackets(serialPort.getWrites()), "no block may be re-sent");
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.EOT}),
                "the EOT must not be re-sent");
    }

    @Test
    @Timeout(20)
    void sendSkipsAStragglerAtTheInterleaveAckPosition() throws IOException {
        // The interleaved frame is answered after block 1's ACK, so a stray 'C' racing the
        // frame's ACK is a straggler and must be skipped: the frame is written exactly once and
        // the session continues untouched.
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.writeBytes(buildInput(XModemTransfer.C, 3));
        script.write(XModemTransfer.C); // straggler at the interleave response position, skipped
        for (int i = 0; i < 4; i++) {
            script.write(XModemTransfer.ACK);
        }
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicBoolean frameAcked = new AtomicBoolean();
        transfer.setBlockBoundaryHook(
                () -> {
                    if (!frameAcked.get()) {
                        frameAcked.set(transfer.sendInterleavedFrame(INTERLEAVE_FRAME));
                        return frameAcked.get()
                                ? XModemTransfer.InterleaveResult.SENT
                                : XModemTransfer.InterleaveResult.FAILED;
                    }
                    return XModemTransfer.InterleaveResult.NOTHING_PENDING;
                });

        assertTrue(transfer.send(new byte[4200]), "the session must complete past the straggler");

        assertTrue(frameAcked.get(), "the interleaved frame must be acknowledged, not retried");
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), INTERLEAVE_FRAME),
                "the frame must be written exactly once");
        // countDataPackets also sees the 28-byte frame write, so subtract it back out.
        assertEquals(
                2,
                countDataPackets(serialPort.getWrites())
                        - countWrites(serialPort.getWrites(), INTERLEAVE_FRAME),
                "no block may be re-sent");
    }

    @Test
    @Timeout(20)
    void adaptiveDrainArmsAfterACleanSessionAndDowngradesOnTheFirstStraggler() throws IOException {
        // The drain pause is conservative on a connection's first session, skipped once a
        // session completes without any straggler, and re-armed by the first straggler a fast
        // session observes — bounding the fast path's exposure to one straggler per connection.
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[] {
                            XModemTransfer.C,
                            XModemTransfer.ACK, // consumed by drainExtraHandshakeChars
                            XModemTransfer.ACK, // consumed by sendBlock's stale-char drain
                            XModemTransfer.ACK, // acknowledges the data block
                            XModemTransfer.ACK // acknowledges the EOT
                        },
                        new byte[0],
                        StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        List<String> notices = new CopyOnWriteArrayList<>();
        transfer.setProgressListener(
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

        // Session 1 — the connection's first, so the drain waits out the pause. Clean, so the
        // fast path arms for the next session.
        assertTrue(transfer.send(new byte[10]), "session 1 must complete");
        assertEquals(1, countDataPackets(serialPort.getWrites()), "session 1 writes one block");

        // Session 2 — fast: no pause, so the straggler (released with the first packet write)
        // reaches block 1's ACK position and costs exactly one re-send (the receiver ACKs
        // duplicate blocks). The observation downgrades the connection back to conservative.
        int packetsAfterSession1 = countDataPackets(serialPort.getWrites());
        serialPort.restage(
                new byte[] {XModemTransfer.C},
                new byte[] {
                    XModemTransfer.C, // straggler read at block 1's ACK position
                    XModemTransfer.ACK, // consumed by the retry's stale-char drain
                    XModemTransfer.ACK, // acknowledges the re-sent block
                    XModemTransfer.ACK // acknowledges the EOT
                },
                StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        assertTrue(transfer.send(new byte[10]), "session 2 must complete");
        assertEquals(
                packetsAfterSession1 + 2,
                countDataPackets(serialPort.getWrites()),
                "the fast session's straggler must cost exactly one re-send");

        // Session 3 — conservative again: the pause is back, so the straggler that surfaces once
        // it ends is drained there; the block is written once.
        int packetsAfterSession2 = countDataPackets(serialPort.getWrites());
        serialPort.restage(
                new byte[] {XModemTransfer.C},
                new byte[] {
                    XModemTransfer.C, // straggler, drained by the conservative pause
                    XModemTransfer.ACK, // consumed by drainExtraHandshakeChars
                    XModemTransfer.ACK, // consumed by sendBlock's stale-char drain
                    XModemTransfer.ACK, // acknowledges the data block
                    XModemTransfer.ACK // acknowledges the EOT
                },
                StagedTestSerialPortManager.Release.AFTER_DRAIN_PAUSE);
        assertTrue(transfer.send(new byte[10]), "session 3 must complete");
        assertEquals(
                packetsAfterSession2 + 1,
                countDataPackets(serialPort.getWrites()),
                "the downgraded session must absorb the straggler in the pause");

        assertEquals(1, notices.size(), "exactly the session-2 downgrade may be reported");
        assertTrue(
                notices.get(0).contains("re-armed the conservative"),
                "the notice must report the downgrade: " + notices);
    }

    @Test
    @Timeout(20)
    void reconnectResetsTheAdaptiveDrainToConservative() throws IOException {
        // The strategy is scoped to the port session: a teardown/reconnect must start over, so
        // the new connection's first session waits out the pause even though the previous
        // connection had armed the fast path.
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[] {
                            XModemTransfer.C,
                            XModemTransfer.ACK,
                            XModemTransfer.ACK,
                            XModemTransfer.ACK,
                            XModemTransfer.ACK
                        },
                        new byte[0],
                        StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        // Two clean sessions: the first is conservative, the second fast — either way the fast
        // path is armed by the end.
        assertTrue(transfer.send(new byte[10]), "session 1 must complete");
        serialPort.restage(
                new byte[] {
                    XModemTransfer.C,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK,
                    XModemTransfer.ACK
                },
                new byte[0],
                StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        assertTrue(transfer.send(new byte[10]), "session 2 must complete");

        serialPort.simulateReconnect();
        int packetsBeforeReconnect = countDataPackets(serialPort.getWrites());
        serialPort.restage(
                new byte[] {XModemTransfer.C},
                new byte[] {
                    XModemTransfer.C, // straggler, must land in the reset conservative pause
                    XModemTransfer.ACK, // consumed by drainExtraHandshakeChars
                    XModemTransfer.ACK, // consumed by sendBlock's stale-char drain
                    XModemTransfer.ACK, // acknowledges the data block
                    XModemTransfer.ACK // acknowledges the EOT
                },
                StagedTestSerialPortManager.Release.AFTER_DRAIN_PAUSE);
        assertTrue(transfer.send(new byte[10]), "session 3 must complete");
        assertEquals(
                packetsBeforeReconnect + 1,
                countDataPackets(serialPort.getWrites()),
                "the first session after a reconnect must absorb the straggler in the pause");
    }

    @Test
    @Timeout(20)
    void sendSplitsShortTailInto128ByteBlocksInsteadOfOnePadded1KBlock() throws IOException {
        // 4300 bytes = one 4K block + a 204-byte tail. The tail used to ride in a single 1K
        // block padded with 820 CTRL-Z bytes; it must now walk out as two 128-byte blocks so
        // the padding overhead on the line is capped at 127 bytes.
        byte[] payload = new byte[4300];
        // ACK budget: drainExtraHandshakeChars, then per block a stale-char drain + a block
        // ACK (3 blocks), then the EOT ACK.
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(buildInput(XModemTransfer.C, 8));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Byte> dataHeaders = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) { // data packet: header + blockNum + complement + data + CRC
                dataHeaders.add(write[0]);
            }
        }
        assertEquals(
                List.of(XModemTransfer.STX4K, XModemTransfer.SOH, XModemTransfer.SOH),
                dataHeaders,
                "the 204-byte tail must split into two 128-byte blocks, not one padded 1K block");
    }

    @Test
    @Timeout(20)
    void receiveToleratesSenderThatAnswersAfterSeveralResendCycles() throws IOException {
        // The receiver re-sends 'C' every 200ms; a sender that only answers after ~450ms —
        // past one resend cycle — must still connect, because the receive window spans
        // many cycles.
        byte[] payload = {'A'};
        DelayedTestSerialPortManager serialPort =
                new DelayedTestSerialPortManager(buildSohFrame(payload), 450);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] result = transfer.receive(payload.length);

        assertNotNull(result);
        assertArrayEquals(payload, result);
    }

    // ========== between-blocks interleave (shared text) ==========

    private static final byte[] INTERLEAVE_FRAME =
            "[[SYNC:SHARED_TEXT:123:QUJD]]\n".getBytes(StandardCharsets.UTF_8);

    @Test
    @Timeout(20)
    void receiveIntoSavesADuplicateBlockOnlyOnceAndAcksIt() throws IOException {
        // A block delivered twice — its ACK was corrupted and the sender re-sent — must be ACKed
        // again but saved only once, so a re-send round extends neither the payload nor the
        // session. This is the path a handshake straggler's duplicate block lands on.
        byte[] block = new byte[128];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (i * 7);
        }
        int crc = XModemTransfer.calculateCRC16(block);
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        for (int copy = 0; copy < 2; copy++) {
            input.write(XModemTransfer.SOH);
            input.write(1);
            input.write(254);
            input.writeBytes(block);
            input.write((crc >> 8) & 0xFF);
            input.write(crc & 0xFF);
        }
        input.write(XModemTransfer.EOT);
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(input.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(block.length, sink);

        assertEquals(block.length, written, "the duplicate must not extend the payload");
        assertArrayEquals(block, sink.toByteArray());
        assertEquals(
                3,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}),
                "block, duplicate, and EOT each draw one ACK");
        assertEquals(0, countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}));
    }

    @Test
    @Timeout(20)
    void sendRunsBlockBoundaryHookAndDeliversFrameBetweenBlocks() throws IOException {
        // 4200 bytes = one 4K block + one 128-byte block, so the hook runs at two boundaries.
        // Scripted reads: 'C' handshake, ACK drained by drainExtraHandshakeChars, ACK drained
        // by block 1's stale-char drain, ACK for block 1, ACK for the interleave frame, ACK
        // drained by block 2's stale-char drain, ACK for block 2, ACK for the EOT.
        byte[] payload = new byte[4200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        byte[] input = buildInput(XModemTransfer.C, 7);
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(input);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicInteger hookCalls = new AtomicInteger();
        transfer.setBlockBoundaryHook(
                () -> {
                    if (hookCalls.incrementAndGet() == 1) {
                        return transfer.sendInterleavedFrame(INTERLEAVE_FRAME)
                                ? XModemTransfer.InterleaveResult.SENT
                                : XModemTransfer.InterleaveResult.FAILED;
                    }
                    return XModemTransfer.InterleaveResult.NOTHING_PENDING;
                });

        assertTrue(transfer.send(payload), "the session must complete after the interleave");

        assertEquals(2, hookCalls.get(), "hook runs at every block boundary");
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), INTERLEAVE_FRAME),
                "interleave frame written exactly once, between the two blocks");
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.EOT}),
                "EOT must still be sent after the interleaved frame");
    }

    @Test
    @Timeout(20)
    void sendKeepsAskingHookWhenNothingIsPending() throws IOException {
        byte[] payload = new byte[4200];
        byte[] input = buildInput(XModemTransfer.C, 6);
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(input);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicInteger hookCalls = new AtomicInteger();
        transfer.setBlockBoundaryHook(
                () -> {
                    hookCalls.incrementAndGet();
                    return XModemTransfer.InterleaveResult.NOTHING_PENDING;
                });

        assertTrue(transfer.send(payload));

        assertEquals(2, hookCalls.get(), "an empty boundary must not disable the hook");
    }

    @Test
    @Timeout(20)
    void sendLatchesHookOffAfterFailedInterleaveAttempt() throws IOException {
        // A FAILED result must not be re-tried at every remaining boundary, or an
        // unacknowledged interleave would stall each one for the ACK timeout.
        byte[] payload = new byte[4200];
        byte[] input = buildInput(XModemTransfer.C, 6);
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(input);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicInteger hookCalls = new AtomicInteger();
        transfer.setBlockBoundaryHook(
                () -> {
                    hookCalls.incrementAndGet();
                    return XModemTransfer.InterleaveResult.FAILED;
                });

        assertTrue(transfer.send(payload), "a failed interleave must not fail the session");

        assertEquals(1, hookCalls.get(), "FAILED result latches the hook off for the session");
    }

    @Test
    void sendInterleavedFrameResendsAfterNakUntilAcknowledged() throws IOException {
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(
                        new byte[] {XModemTransfer.NAK, XModemTransfer.ACK});
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.sendInterleavedFrame(INTERLEAVE_FRAME));
        assertEquals(2, countWrites(serialPort.getWrites(), INTERLEAVE_FRAME));
    }

    @Test
    void sendInterleavedFrameGivesUpAfterRepeatedUnacknowledgedAttempts() throws IOException {
        // The port always answers with an immediate garbage byte (EOF read masked to 0xFF),
        // so all three attempts fail without any real-time waiting.
        GarbageResponseTestSerialPortManager serialPort =
                new GarbageResponseTestSerialPortManager();
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertFalse(transfer.sendInterleavedFrame(INTERLEAVE_FRAME));
        assertEquals(
                3,
                countWrites(serialPort.getWrites(), INTERLEAVE_FRAME),
                "the frame is resent once per attempt, then the hook gives up");
    }

    @Test
    void sendInterleavedFrameAbortsSessionOnCancel() {
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(new byte[] {XModemTransfer.CAN});
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertThrows(IOException.class, () -> transfer.sendInterleavedFrame(INTERLEAVE_FRAME));
        assertTrue(transfer.wasCancelSignalled(), "a CAN during the interleave wait is a cancel");
    }

    @Test
    @Timeout(20)
    void receiveIntoRunsReceiveBoundaryHookAfterEachAcknowledgedBlock() throws IOException {
        // 4200 bytes = one 4K block + one 128-byte block: the receive-side hook must fire after
        // each good block's ACK, in the gap where the reverse direction is idle, and must not
        // fire again for the EOT.
        byte[] payload = new byte[4200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(buildMultiBlockFrame(payload));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicInteger hookCalls = new AtomicInteger();
        transfer.setReceiveBoundaryHook(hookCalls::incrementAndGet);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "the hook must not disturb the payload");
        assertArrayEquals(payload, sink.toByteArray());
        assertEquals(2, hookCalls.get(), "the hook runs after each good block, never for EOT");
    }

    @Test
    @Timeout(20)
    void sendConsumesReceiverOriginatedFrameAtTheHandshakeDrain() throws IOException {
        // A frame the peer's receive loop wrote races the sender's post-handshake drain; it must
        // be consumed whole and dispatched there, not nibbled byte by byte into the ACK budget.
        byte[] payload = new byte[4200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.write(XModemTransfer.C);
        input.writeBytes(INTERLEAVE_FRAME);
        for (int i = 0; i < 6; i++) {
            input.write(XModemTransfer.ACK);
        }
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(input.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        List<String> receivedLines = new ArrayList<>();
        transfer.setInterleavedFrameHandler(receivedLines::add);

        assertTrue(transfer.send(payload), "a peer frame must not fail the session");

        assertEquals(
                List.of("[[SYNC:SHARED_TEXT:123:QUJD]]"),
                receivedLines,
                "the peer's frame is dispatched exactly once");
        assertEquals(2, countDataPackets(serialPort.getWrites()), "no block may be re-sent");
    }

    @Test
    @Timeout(20)
    void sendConsumesReceiverOriginatedFrameAtTheBlockAckPosition() throws IOException {
        // The frame lands between the block write and its ACK; the response read must dispatch it
        // and keep waiting for the real ACK instead of counting the bracket as garbage.
        byte[] payload = new byte[4200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.write(XModemTransfer.C);
        input.write(XModemTransfer.ACK); // drainExtraHandshakeChars quiet drain
        input.write(XModemTransfer.ACK); // block 1 stale-char drain
        input.writeBytes(INTERLEAVE_FRAME); // races the block-1 ACK
        input.write(XModemTransfer.ACK); // acknowledges block 1
        input.write(XModemTransfer.ACK); // block 2 stale-char drain
        input.write(XModemTransfer.ACK); // acknowledges block 2
        input.write(XModemTransfer.ACK); // acknowledges the EOT
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(input.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        List<String> receivedLines = new ArrayList<>();
        transfer.setInterleavedFrameHandler(receivedLines::add);

        assertTrue(transfer.send(payload), "a peer frame must not fail the session");

        assertEquals(
                List.of("[[SYNC:SHARED_TEXT:123:QUJD]]"),
                receivedLines,
                "the peer's frame is dispatched exactly once");
        assertEquals(2, countDataPackets(serialPort.getWrites()), "no block may be re-sent");
    }

    @Test
    @Timeout(3)
    void sendAbortsBeforeFirstBlockWhenHandshakeDrainSeesCan() throws IOException {
        byte[] input = {XModemTransfer.C, XModemTransfer.CAN};
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(input);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertFalse(transfer.send(new byte[128]), "CAN during handshake drain must abort");
        assertTrue(transfer.wasCancelSignalled(), "CAN during handshake drain is a peer cancel");
        assertEquals(
                0,
                countDataPackets(serialPort.getWrites()),
                "must not transmit data blocks after CAN was drained");
    }

    @Test
    @Timeout(3)
    void sendAbortsBeforeFirstBlockWhenHandshakeDrainConsumesCancelFrame() throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.write(XModemTransfer.C);
        input.writeBytes("[[SYNC:CANCEL]]\n".getBytes(StandardCharsets.UTF_8));
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(input.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameClassifier(
                line ->
                        line.contains("CANCEL")
                                ? XModemTransfer.InterleavedFrameOutcome.CANCEL
                                : XModemTransfer.InterleavedFrameOutcome.HANDLED);

        assertFalse(
                transfer.send(new byte[128]),
                "interleaved CMD_CANCEL during handshake drain must abort");
        assertTrue(
                transfer.wasCancelSignalled(),
                "CMD_CANCEL during handshake drain must set cancelSignalled");
        assertEquals(
                0,
                countDataPackets(serialPort.getWrites()),
                "must not transmit data blocks after CMD_CANCEL was drained");
    }

    @Test
    @Timeout(3)
    void windowedSendAbortsBeforeWritingWindowWhenHandshakeDrainSeesCanOrCancelFrame()
            throws IOException {
        // Case 1: raw CAN right after 'W' handshake offer
        RecordingTestSerialPortManager canPort =
                new RecordingTestSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED, XModemTransfer.CAN});
        XModemTransfer canTransfer = new XModemTransfer(canPort);

        assertFalse(canTransfer.send(new byte[4096]), "CAN after 'W' must abort windowed send");
        assertTrue(canTransfer.wasCancelSignalled(), "CAN after 'W' is a peer cancel");
        assertEquals(
                0,
                countDataPackets(canPort.getWrites()),
                "windowed send must not write a window after CAN in handshake drain");

        // Case 2: interleaved CMD_CANCEL right after 'W' handshake offer
        ByteArrayOutputStream frameInput = new ByteArrayOutputStream();
        frameInput.write(XModemTransfer.WINDOWED);
        frameInput.writeBytes("[[SYNC:CANCEL]]\n".getBytes(StandardCharsets.UTF_8));
        RecordingTestSerialPortManager framePort =
                new RecordingTestSerialPortManager(frameInput.toByteArray());
        XModemTransfer frameTransfer = new XModemTransfer(framePort);
        frameTransfer.setInterleavedFrameClassifier(
                line ->
                        line.contains("CANCEL")
                                ? XModemTransfer.InterleavedFrameOutcome.CANCEL
                                : XModemTransfer.InterleavedFrameOutcome.HANDLED);

        assertFalse(
                frameTransfer.send(new byte[4096]),
                "CMD_CANCEL after 'W' must abort windowed send");
        assertTrue(frameTransfer.wasCancelSignalled(), "CMD_CANCEL after 'W' is a peer cancel");
        assertEquals(
                0,
                countDataPackets(framePort.getWrites()),
                "windowed send must not write a window after CMD_CANCEL in handshake drain");
    }

    @Test
    @Timeout(3)
    void classicSendAbortsBeforeNextBlockWhenPreSendDrainSeesCan() throws IOException {
        // 4200 bytes = 1x 4K block + 1x 128B block. After block 1 is written, receiver ACKs block 1
        // and immediately cancels with a single CAN that lands in block 2's pre-send drain.
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.C},
                        List.of(new Stage(1, new byte[] {XModemTransfer.ACK, XModemTransfer.CAN})));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertFalse(
                transfer.send(new byte[4200]), "CAN in sendBlock pre-send drain must abort send");
        assertTrue(transfer.wasCancelSignalled(), "CAN in sendBlock pre-send drain is a cancel");
        assertEquals(
                1,
                countDataPackets(serialPort.getWrites()),
                "block 2 must not be transmitted after CAN is seen in pre-send drain");
    }

    @Test
    @Timeout(3)
    void classicSendAbortsBeforeNextBlockWhenPreSendDrainConsumesCancelFrame() throws IOException {
        ByteArrayOutputStream afterBlock1 = new ByteArrayOutputStream();
        afterBlock1.write(XModemTransfer.ACK);
        afterBlock1.writeBytes("[[SYNC:CANCEL]]\n".getBytes(StandardCharsets.UTF_8));
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.C},
                        List.of(new Stage(1, afterBlock1.toByteArray())));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameClassifier(
                line ->
                        line.contains("CANCEL")
                                ? XModemTransfer.InterleavedFrameOutcome.CANCEL
                                : XModemTransfer.InterleavedFrameOutcome.HANDLED);

        assertFalse(
                transfer.send(new byte[4200]),
                "interleaved CMD_CANCEL in sendBlock pre-send drain must abort send");
        assertTrue(
                transfer.wasCancelSignalled(),
                "CMD_CANCEL in sendBlock pre-send drain must set cancelSignalled");
        assertEquals(
                1,
                countDataPackets(serialPort.getWrites()),
                "block 2 must not be transmitted after CMD_CANCEL is consumed in pre-send drain");
    }

    @Test
    void sendInterleavedFrameConsumesReceiverOriginatedFrameBeforeItsOwnAck() throws IOException {
        // Both ends interleave around the same boundary: the peer's fire-and-forget frame arrives
        // while this side waits for the bare ACK of its own interleaved frame.
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.writeBytes(INTERLEAVE_FRAME);
        input.write(XModemTransfer.ACK);
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(input.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        List<String> receivedLines = new ArrayList<>();
        transfer.setInterleavedFrameHandler(receivedLines::add);

        assertTrue(transfer.sendInterleavedFrame(INTERLEAVE_FRAME));

        assertEquals(
                List.of("[[SYNC:SHARED_TEXT:123:QUJD]]"),
                receivedLines,
                "the peer's frame is consumed and dispatched, not misread as the ACK");
    }

    @Test
    @Timeout(20)
    void receiveIntoConsumesInterleavedFrameBetweenBlocksAndKeepsSession() throws IOException {
        byte[] payload = new byte[4200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(
                        buildMultiBlockFrameWithInterleave(payload, INTERLEAVE_FRAME));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        List<String> receivedLines = new ArrayList<>();
        transfer.setInterleavedFrameHandler(receivedLines::add);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "the interleaved frame must not truncate payload");
        assertArrayEquals(payload, sink.toByteArray(), "block data must survive the interleave");
        assertEquals(
                List.of("[[SYNC:SHARED_TEXT:123:QUJD]]"),
                receivedLines,
                "the handler gets the complete framed line");
        assertEquals(
                4,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}),
                "ACKs: block 1, interleave frame, block 2, EOT");
    }

    @Test
    @Timeout(20)
    void receiveIntoAcksInterleavedFrameWithoutHandlerAndWhenHandlerThrows() throws IOException {
        byte[] payload = {'A'};
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.writeBytes(INTERLEAVE_FRAME);
        stream.writeBytes(buildSohFrame(payload));

        // No handler installed: the frame must not stall the session.
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(stream.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "no handler installed must not stall the session");
        assertArrayEquals(payload, sink.toByteArray());
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}) >= 2,
                "frame and blocks are acknowledged even with no handler");

        // A handler failure must not escape the receive loop: the frame is still ACKed so the
        // sender does not retry it, and the file session has to complete untouched.
        serialPort = new RecordingTestSerialPortManager(stream.toByteArray());
        transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameHandler(
                line -> {
                    throw new IllegalStateException("handler blew up");
                });
        sink = new ByteArrayOutputStream();

        written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "a throwing handler must not abort the session");
        assertArrayEquals(payload, sink.toByteArray());
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}) >= 2,
                "the frame is acknowledged even when the handler throws");
    }

    @Test
    @Timeout(20)
    void receiveAbortsAtOnceWhenTheFrameClassifierReportsACancel() throws IOException {
        // A cancel frame can land exactly at the receive loop's block-header position (the sender
        // writes it between blocks). Classified as a cancel, it must end the session right there as
        // a peer cancel: the field failure was this frame being ACKed as a normal interleave, which
        // left the receiver waiting for blocks that would never come while its XMODEM gate - and
        // the heartbeat liveness check that depends on it - stayed closed.
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(
                        "[[SYNC:CANCEL]]\n".getBytes(StandardCharsets.UTF_8));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameClassifier(
                line ->
                        line.contains("CANCEL")
                                ? XModemTransfer.InterleavedFrameOutcome.CANCEL
                                : XModemTransfer.InterleavedFrameOutcome.HANDLED);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long startedAt = System.currentTimeMillis();
        long written = transfer.receiveInto(1024, sink);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        assertEquals(-1, written, "a cancel frame must report the transfer as aborted");
        assertTrue(transfer.wasCancelSignalled(), "a cancel frame is a peer cancel, not an error");
        assertTrue(
                elapsedMs < 2_000,
                "the abort must be immediate, not a wait for the next block: " + elapsedMs + "ms");
        assertEquals(0, sink.size(), "nothing may be stored from an aborted transfer");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}),
                "the cancel frame must not be NAKed like a corrupt block header");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}),
                "a cancel frame must not be ACKed as a block-boundary interleave");
    }

    @Test
    @Timeout(20)
    void receiveDiscardsIdleControlFramesAndStillAcceptsTheNextBlock() throws IOException {
        // A heartbeat is an idle peer's frame. It carries no block, so it must neither be ACKed as
        // a block boundary (that ACK is read by the sender as a block acknowledgement) nor reset
        // the retry budget. One stray frame must cost nothing: the block behind it still lands.
        byte[] heartbeat = "[[SYNC:HEARTBEAT]]\n".getBytes(StandardCharsets.UTF_8);
        byte[] payload = "still delivered".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.writeBytes(heartbeat);
        stream.writeBytes(buildSohFrame(payload));
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(stream.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameClassifier(
                line ->
                        line.contains("HEARTBEAT")
                                ? XModemTransfer.InterleavedFrameOutcome.UNEXPECTED
                                : XModemTransfer.InterleavedFrameOutcome.HANDLED);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "the block behind the heartbeat must arrive");
        assertArrayEquals(payload, sink.toByteArray());
        assertEquals(
                2,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}),
                "only the block and the EOT are acknowledged, never the heartbeat");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}),
                "an idle peer's frame must not cost a retry");
        assertFalse(transfer.wasCancelSignalled(), "a heartbeat is not a cancel");
    }

    @Test
    @Timeout(20)
    void receiveAbortsWhenOnlyIdleControlFramesArrive() throws IOException {
        // The sender went idle (cancelled, or died) without ever finishing: nothing but heartbeats
        // is left to read. The receive must give up quickly instead of holding the transfer gate -
        // and with it the heartbeat liveness check - until the block timeout expires.
        byte[] heartbeat = "[[SYNC:HEARTBEAT]]\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.writeBytes(heartbeat);
        stream.writeBytes(heartbeat);
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(stream.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setInterleavedFrameClassifier(
                line -> XModemTransfer.InterleavedFrameOutcome.UNEXPECTED);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long startedAt = System.currentTimeMillis();
        long written = transfer.receiveInto(1024, sink);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        assertEquals(-1, written, "a stalled sender must fail the receive");
        assertTrue(
                elapsedMs < 5_000,
                "two idle frames must be enough to decide, took " + elapsedMs + "ms");
        assertNotNull(transfer.getLastErrorMessage());
        assertTrue(
                transfer.getLastErrorMessage().contains("no longer sending blocks"),
                "the abort must name the stalled sender: " + transfer.getLastErrorMessage());
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}),
                "an idle peer's frame must not be acknowledged as a block boundary");
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}) > 0,
                "the sender must still be told to stop");
    }

    @Test
    @Timeout(20)
    void sendStopsWithinOneBlockWhenTheWorkerIsInterrupted() {
        // The user's cancel interrupts the sender's worker. The send loop must notice at its next
        // block boundary and stop writing, instead of pushing the rest of the payload into a
        // receiver whose session is being cancelled - those orphaned blocks are what desynchronized
        // the field session and cost the link.
        byte[] payload = new byte[12 * 1024];
        Arrays.fill(payload, (byte) 0x5A);
        byte[] acks = new byte[257];
        acks[0] = (byte) XModemTransfer.C; // the receiver's CRC-mode handshake
        Arrays.fill(acks, 1, acks.length, (byte) XModemTransfer.ACK);
        InterruptingTestSerialPortManager serialPort = new InterruptingTestSerialPortManager(acks);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        long startedAt = System.currentTimeMillis();
        assertThrows(IOException.class, () -> transfer.send(payload));
        long elapsedMs = System.currentTimeMillis() - startedAt;
        boolean interrupted = Thread.interrupted(); // clear the flag the port raised

        assertTrue(interrupted, "the port must have interrupted the sending thread");
        assertTrue(
                elapsedMs < 2_000,
                "an interrupted send must abort at once, took " + elapsedMs + "ms");
        assertEquals(
                1, serialPort.dataPackets.get(), "no block may be written after the interruption");
    }

    @Test
    @Timeout(20)
    void receiveStopsWaitingForTheNextBlockWhenInterrupted() throws Exception {
        // A receive parked waiting for the next block must unwind on interrupt (link teardown or
        // executor shutdown), not sit out the block timeout.
        byte[] payload = "first block only".getBytes(StandardCharsets.UTF_8);
        // Truncate the fixture's trailing EOT: the sender delivers one block and then stalls.
        byte[] frame = buildSohFrame(payload);
        frame = Arrays.copyOf(frame, frame.length - 1);
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(frame);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        AtomicReference<IOException> failure = new AtomicReference<>();

        Thread receiver =
                new Thread(
                        () -> {
                            try {
                                transfer.receiveInto(4096, sink);
                            } catch (IOException e) {
                                failure.set(e);
                            }
                        },
                        "xmodem-receive-interrupt");
        receiver.start();
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline
                && countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}) < 1) {
            Thread.sleep(10);
        }
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK}) >= 1,
                "the first block must have been stored and acknowledged before the interrupt");

        receiver.interrupt();
        receiver.join(5_000);

        assertFalse(receiver.isAlive(), "the receive must abort, not hang");
        assertNotNull(failure.get(), "the abort must surface as an IOException");
        assertTrue(
                failure.get().getMessage().contains("interrupted"),
                "the failure must name the interrupt: " + failure.get().getMessage());
    }

    @Test
    @Timeout(20)
    void receiveIntoTreatsLoneBracketAtHeaderPositionAsGarbageAndPreservesTheNextByte()
            throws IOException {
        // One 0x5B data byte ahead of a (re-sent) block used to route the receive loop into the
        // interleaved-frame reader, which swallowed the whole block as a "truncated line" without
        // consuming a retry — the session wedged forever. A frame must be confirmed by a second
        // '['; otherwise the byte is just an unexpected header (bounded by the retry budget) and
        // the byte after it is pushed back so the block parser still sees it.
        byte[] payload = {'A'};
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write('['); // stray data byte at the header position
        stream.writeBytes(buildSohFrame(payload));

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(stream.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "the block behind the stray '[' must still arrive");
        assertArrayEquals(payload, sink.toByteArray());
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}),
                "the stray '[' must cost exactly one NAK");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}),
                "the recovery must not abort the session");
    }

    @Test
    @Timeout(30)
    void receiveIntoFailsTheBlockWhenTheCrcTrailerTimesOut() throws IOException {
        // The field shape: a block arrives intact except its last CRC byte, which the link
        // parks until the sender's next write (10 s later). The read must time out (-1) and
        // fail the block. The old code masked the timeout into a data byte, so the missing
        // low byte compared as 0xFF — and for the one block in 65536 whose real CRC is 0xFFFF
        // the fabricated byte "completed" a matching checksum and the receiver ACKed data
        // whose trailer it never saw. The delayed EOT stands in for the sender's next write.
        byte[] block = new byte[128];
        Arrays.fill(block, (byte) 'x');
        int foundHigh = -1;
        int foundLow = -1;
        findSuffix:
        for (int high = 0; high < 256 && foundHigh < 0; high++) {
            for (int low = 0; low < 256; low++) {
                block[126] = (byte) high;
                block[127] = (byte) low;
                if (XModemTransfer.calculateCRC16(block) == 0xFFFF) {
                    foundHigh = high;
                    foundLow = low;
                    break findSuffix;
                }
            }
        }
        assertEquals(0xFFFF, XModemTransfer.calculateCRC16(block), "a 0xFFFF-CRC block must exist");

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(XModemTransfer.SOH);
        stream.write(1);
        stream.write(254);
        stream.writeBytes(block);
        stream.write(0xFF); // the real CRC high byte; the low byte never arrives
        WithheldTrailerTestSerialPortManager serialPort =
                new WithheldTrailerTestSerialPortManager(
                        stream.toByteArray(), new byte[] {XModemTransfer.EOT}, 10_500);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        long written = transfer.receiveInto(128, sink);

        assertEquals(0, written, "a block without its CRC trailer must not be accepted");
        assertEquals(0, sink.size());
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK}),
                "the withheld trailer must NAK the block exactly once");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}),
                "the EOT must still end the session cleanly");
    }

    @Test
    @Timeout(20)
    void receiveAbortsPromptlyWhenThePortSessionChangesUnderneathIt() throws Exception {
        // No input is ever served: the receive parks in the handshake window, re-sending 'C'
        // every 200ms for up to the 10 s window. Closing the port bumps the session epoch, and
        // the next loop-head session check must abort — not ride out the rest of the window.
        RecordingTestSerialPortManager serialPort = new RecordingTestSerialPortManager(new byte[0]);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        AtomicReference<IOException> failure = new AtomicReference<>();

        Thread receiver =
                new Thread(
                        () -> {
                            try {
                                transfer.receiveInto(100, sink);
                            } catch (IOException e) {
                                failure.set(e);
                            }
                        },
                        "xmodem-epoch-abort");
        receiver.start();
        long handshakeDeadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < handshakeDeadline
                && countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.C}) < 1) {
            Thread.sleep(10);
        }
        assertTrue(
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.C}) >= 1,
                "the receive must first reach the handshake window (at least one 'C' sent)");

        long closedAt = System.currentTimeMillis();
        serialPort.close(); // bumps the port-session epoch, like a link teardown

        receiver.join(5_000);
        long elapsedMs = System.currentTimeMillis() - closedAt;

        assertFalse(receiver.isAlive(), "the receive thread must abort, not hang");
        assertNotNull(failure.get(), "the abort must surface as an IOException");
        assertTrue(
                failure.get().getMessage().contains("Serial session changed"),
                "the failure must name the session change: " + failure.get().getMessage());
        assertTrue(
                elapsedMs < 2_000,
                "the abort must be prompt ("
                        + elapsedMs
                        + " ms), far under the 10 s handshake"
                        + " window");
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.CAN}),
                "a torn-down session must not write CAN into a port the next session owns");
    }

    @Test
    void sendCancelSignalRejectsAStalePortSessionWithoutWriting() {
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[0],
                        new byte[0],
                        StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        serialPort.simulateReconnect(); // a teardown/reconnect moved the port to a new session

        assertThrows(
                IOException.class,
                () -> transfer.sendCancelSignal(),
                "a cancel from the old port session must be rejected");
        assertThrows(
                IOException.class,
                () -> transfer.sendCancelSignal(0),
                "an explicitly pinned stale epoch must be rejected too");
        assertTrue(
                serialPort.getWrites().isEmpty(),
                "no CAN may be written into the new port session: " + serialPort.getWrites());
    }

    @Test
    @Timeout(20)
    void sendEotAbortsWithoutWritingWhenThePortSessionChangesAfterTheLastBlock() throws Exception {
        // Script: handshake 'C', ACK drained by drainExtraHandshakeChars, ACK drained by
        // sendBlock's stale-char drain, ACK for the single data block. Reading that last ACK
        // bumps the port epoch, so sendEOT must abort instead of writing EOT into the new session.
        byte[] input = {
            XModemTransfer.C, XModemTransfer.ACK, XModemTransfer.ACK, XModemTransfer.ACK
        };
        RestageableTestSerialPortManager serialPort = new RestageableTestSerialPortManager();
        AtomicBoolean tornDown = new AtomicBoolean();
        serialPort.stage(
                input,
                () -> {
                    if (tornDown.compareAndSet(false, true)) {
                        serialPort.teardownSession();
                    }
                });
        XModemTransfer transfer = new XModemTransfer(serialPort);

        IOException failure = assertThrows(IOException.class, () -> transfer.send(new byte[10]));

        assertTrue(
                failure.getMessage().contains("Serial session changed"),
                "the EOT loop must abort on the session change: " + failure.getMessage());
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.EOT}),
                "EOT must not be written into the reopened port's session");
    }

    @Test
    void sendInterleavedFrameRejectsAStalePortSessionWithoutWriting() {
        StagedTestSerialPortManager serialPort =
                new StagedTestSerialPortManager(
                        new byte[0],
                        new byte[0],
                        StagedTestSerialPortManager.Release.AFTER_FIRST_WRITE);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        serialPort.simulateReconnect();

        assertThrows(
                IOException.class,
                () -> transfer.sendInterleavedFrame(INTERLEAVE_FRAME),
                "an interleaved frame must be fenced to the port session it started on");
        assertTrue(
                serialPort.getWrites().isEmpty(),
                "no frame may be written into the new port session: " + serialPort.getWrites());
    }

    @Test
    @Timeout(20)
    void receiveAfterAnAbortedLoneBracketPushbackStartsWithACleanByteState() throws Exception {
        // First receive: '[' followed by a non-'[' byte whose read coincides with the port
        // session being torn down. The lone-'[' branch stores the peeked byte in
        // pushedBackByte, then the loop-head session check aborts the receive — leaving the
        // stale byte in the (reused) transfer instance. A later receive on the same instance
        // must not see that byte: the entry-point reset clears it. The stale byte is
        // observable as a misread first header (a spurious NAK), so a zero-NAK clean receive
        // proves the leak is gone.
        RestageableTestSerialPortManager serialPort = new RestageableTestSerialPortManager();
        serialPort.stage(new byte[] {'[', 'A'}, serialPort::teardownSession);
        XModemTransfer transfer = new XModemTransfer(serialPort);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        IOException aborted = assertThrows(IOException.class, () -> transfer.receiveInto(10, sink));
        assertTrue(
                aborted.getMessage().contains("Serial session changed"),
                "the first receive must die on the session change: " + aborted.getMessage());

        byte[] payload = "clean payload".getBytes(StandardCharsets.UTF_8);
        serialPort.startFreshSession(buildSohFrame(payload));
        sink.reset();
        // The aborted receive legitimately NAKed the stray '[' before dying; only the follow-up
        // receive's writes count for the leak check.
        int writesBeforeFollowUp = serialPort.getWrites().size();

        long written = transfer.receiveInto(payload.length, sink);

        assertEquals(payload.length, written, "the follow-up receive must complete cleanly");
        assertArrayEquals(payload, sink.toByteArray());
        assertEquals(
                0,
                countWrites(
                        serialPort
                                .getWrites()
                                .subList(writesBeforeFollowUp, serialPort.getWrites().size()),
                        new byte[] {XModemTransfer.NAK}),
                "no stale pushed-back byte may leak into the follow-up receive");
    }

    // ========== windowed (pipelined) mode ==========

    @Test
    @Timeout(20)
    void windowedSendPipelinesAWholeWindowBeforeReadingAcks() throws IOException {
        // Five 4K blocks and a four-block window. The response script only becomes readable once
        // four data packets are on the line: a stop-and-wait sender would sit out the 10s block
        // timeout here, a pipelined one writes the window and then collects the ACKs.
        byte[] payload = new byte[5 * 4096];
        Arrays.fill(payload, (byte) 0x41);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(4, windowedAcks(1, 2, 3, 4)),
                                new Stage(5, windowedAcks(5)),
                                new Stage(5, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Byte> dataHeaders = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) {
                dataHeaders.add(write[0]);
            }
        }
        assertEquals(
                List.of(
                        XModemTransfer.STX4K_WINDOWED,
                        XModemTransfer.STX4K_WINDOWED,
                        XModemTransfer.STX4K_WINDOWED,
                        XModemTransfer.STX4K_WINDOWED,
                        XModemTransfer.STX4K_WINDOWED),
                dataHeaders);
    }

    @Test
    @Timeout(20)
    void windowedSendRetransmitsFromTheFirstUnackedBlockAfterNak() throws IOException {
        // Block 2 is rejected and block 3 is rejected behind it. The receiver's response burst
        // ends there, so the sender must go back to 2 immediately instead of waiting out the
        // block timeout, and it must resend 3 as well (the receiver discards out-of-order blocks).
        byte[] payload = new byte[3 * 4096];
        Arrays.fill(payload, (byte) 0x42);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        3,
                                        new byte[] {
                                            XModemTransfer.ACK,
                                            1,
                                            XModemTransfer.NAK,
                                            2,
                                            XModemTransfer.NAK,
                                            3
                                        }),
                                new Stage(5, windowedAcks(2, 3)),
                                new Stage(5, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Integer> numbers = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) {
                numbers.add(write[1] & 0xFF);
            }
        }
        assertEquals(
                List.of(1, 2, 3, 2, 3),
                numbers,
                "a NAK must retransmit the window from the first unacknowledged block");
    }

    @Test
    @Timeout(20)
    void windowedSendTakesOneCumulativeAckForTheWholeWindow() throws IOException {
        // The receiver answers once per window now: a single response naming block 4 clears blocks
        // 1..4, so nothing is resent and the turn is over on the first response.
        byte[] payload = new byte[5 * 4096];
        Arrays.fill(payload, (byte) 0x44);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(4, windowedAcks(4)),
                                new Stage(5, windowedAcks(5)),
                                new Stage(5, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        assertEquals(
                5,
                countDataPackets(serialPort.getWrites()),
                "one cumulative ACK must clear the whole window without a re-send");
    }

    @Test
    @Timeout(20)
    void windowedSendResendsOnlyTheBlocksACumulativeAckLeftOut() throws IOException {
        // The receiver stored up to block 2 and says so. Blocks 3 and 4 were rejected, so exactly
        // those two go back on the line — the cumulative number is a watermark, not a hint.
        byte[] payload = new byte[4 * 4096];
        Arrays.fill(payload, (byte) 0x45);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(4, windowedAcks(2)),
                                new Stage(6, windowedAcks(4)),
                                new Stage(6, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Integer> numbers = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) {
                numbers.add(write[1] & 0xFF);
            }
        }
        assertEquals(
                List.of(1, 2, 3, 4, 3, 4),
                numbers,
                "only the blocks the cumulative ACK did not cover may be resent");
    }

    @Test
    @Timeout(20)
    void windowedSendIgnoresARepeatedAckForAnAlreadyAckedBlock() throws IOException {
        // An extra ACK for block 1 (the shape a duplicated response produces on a noisy line) must
        // not undo block 1's acknowledgement or make the sender resend it.
        byte[] payload = new byte[3 * 4096];
        Arrays.fill(payload, (byte) 0x43);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        3,
                                        new byte[] {
                                            XModemTransfer.ACK,
                                            1,
                                            XModemTransfer.ACK,
                                            1,
                                            XModemTransfer.ACK,
                                            2
                                        }),
                                new Stage(4, windowedAcks(3)),
                                new Stage(4, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Integer> numbers = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) {
                numbers.add(write[1] & 0xFF);
            }
        }
        assertEquals(
                1,
                numbers.stream().filter(number -> number == 1).count(),
                "a duplicate ACK for block 1 must not resend it: " + numbers);
        assertEquals(List.of(1, 2, 3), numbers.subList(0, 3));
    }

    @Test
    @Timeout(20)
    void windowedSendAbortsWhenTheReceiverCancelsInsideTheWindow() throws IOException {
        byte[] payload = new byte[3 * 4096];
        Arrays.fill(payload, (byte) 0x44);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        3,
                                        new byte[] {XModemTransfer.ACK, 1, XModemTransfer.CAN})));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertFalse(transfer.send(payload));
        assertTrue(transfer.wasCancelSignalled(), "CAN inside a window is a peer cancel");
    }

    @Test
    @Timeout(20)
    void windowedSendKeepsTheShortTailInsideTheSameWindow() throws IOException {
        // 4300 bytes = one 4K block plus two 128-byte blocks. All three travel in one window, and
        // their differently sized packets still map to numbered ACKs.
        byte[] payload = new byte[4300];
        Arrays.fill(payload, (byte) 0x45);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(3, windowedAcks(1, 2, 3)),
                                new Stage(3, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        List<Byte> dataHeaders = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4) {
                dataHeaders.add(write[0]);
            }
        }
        assertEquals(
                List.of(
                        XModemTransfer.STX4K_WINDOWED,
                        XModemTransfer.SOH_WINDOWED,
                        XModemTransfer.SOH_WINDOWED),
                dataHeaders);
    }

    @Test
    @Timeout(20)
    void windowedSendWaitsOutALateAnswerInsteadOfResendingTheWindow() throws IOException {
        // The hidlink bridge answers a window in 111 ms on average and 390 ms in the tail. The old
        // 5 ms quiet rule judged every one of those answers "lost" and resent the window the
        // receiver had already stored: the duplicates saturated the forward path, the next answer
        // came back even later, and the transfer walked itself onto a plateau. An answer that
        // arrives after any quiet gap must simply be waited out.
        byte[] payload = new byte[4 * 4096];
        Arrays.fill(payload, (byte) 0x47);
        ByteArrayOutputStream late = new ByteArrayOutputStream();
        late.writeBytes(windowedAcks(4));
        late.writeBytes(windowedEotAck());
        GapSerialPortManager serialPort =
                new GapSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED}, late.toByteArray(), 300);

        XModemTransfer transfer = new XModemTransfer(serialPort);

        long started = System.currentTimeMillis();
        assertTrue(transfer.send(payload));
        assertTrue(
                System.currentTimeMillis() - started >= 300,
                "the late answer must be waited for, not answered with a resend");
        assertEquals(
                4,
                countDataPackets(serialPort.getWrites()),
                "a window whose answer is merely late must not be retransmitted: "
                        + blockNumbers(serialPort.getWrites()));
    }

    @Test
    @Timeout(20)
    void windowedSendStreamsTheSecondWindowBeforeTheFirstAnswerArrives() throws IOException {
        // The answer only becomes readable once eight packets are on the line, so a sender that
        // stops after every window can never get there: it would idle out the block timeout and
        // resend instead. One window of send-ahead is what carries the acknowledgement's round
        // trip — and it also means a single cumulative answer retires both windows at once.
        byte[] payload = new byte[8 * 4096];
        Arrays.fill(payload, (byte) 0x48);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(new Stage(8, windowedAcks(8)), new Stage(8, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        assertEquals(
                List.of(1, 2, 3, 4, 5, 6, 7, 8),
                blockNumbers(serialPort.getWrites()),
                "both windows go out before the first answer is read, and one answer covers them"
                        + " both without a resend");
    }

    @Test
    @Timeout(20)
    void windowedSendInterleavedFrameDoesNotSwallowTheInFlightWindowAck() throws IOException {
        // Eight 4K blocks fill two windows. The receiver answers window one (ACK 4) and, because
        // window two's blocks are already on the wire, its cumulative ACK (ACK 8) is the next
        // response — before the answer to the interleaved frame (ACK 0) that follows the frame.
        // A sender that reads ACK 8 as the frame's ACK and eats the trailing 8 as the framing
        // trailer swallows the block ACK: window two then waits out the 10 s block timeout and is
        // retransmitted, and the duplicate ACKs it draws leave bytes on the line.
        byte[] payload = new byte[8 * 4096];
        Arrays.fill(payload, (byte) 0x4C);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(8, windowedAcks(4)),
                                new Stage(
                                        8,
                                        join(
                                                windowedAcks(8),
                                                new byte[] {XModemTransfer.WINDOW_FRAME_ACK})),
                                new Stage(8, windowedEotAck()),
                                new Stage(13, join(windowedAcks(8, 8, 8, 8), windowedEotAck()))));
        XModemTransfer transfer = new XModemTransfer(serialPort);
        AtomicInteger hookCalls = new AtomicInteger();
        AtomicBoolean frameAcked = new AtomicBoolean();
        transfer.setBlockBoundaryHook(
                () -> {
                    if (hookCalls.incrementAndGet() == 1) {
                        frameAcked.set(transfer.sendInterleavedFrame(INTERLEAVE_FRAME));
                        return frameAcked.get()
                                ? XModemTransfer.InterleaveResult.SENT
                                : XModemTransfer.InterleaveResult.FAILED;
                    }
                    return XModemTransfer.InterleaveResult.NOTHING_PENDING;
                });

        long started = System.currentTimeMillis();
        boolean completed = transfer.send(payload);
        long elapsed = System.currentTimeMillis() - started;
        List<Integer> dataBlocks = new ArrayList<>();
        for (byte[] write : serialPort.getWrites()) {
            if (write.length > 4 && write[0] == XModemTransfer.STX4K_WINDOWED) {
                dataBlocks.add(write[1] & 0xFF);
            }
        }
        int leftover = serialPort.available();

        assertTrue(completed);
        assertAll(
                () -> assertTrue(frameAcked.get(), "the interleaved frame must be acknowledged"),
                () ->
                        assertEquals(
                                List.of(1, 2, 3, 4, 5, 6, 7, 8),
                                dataBlocks,
                                "window two must not be retransmitted after the interleaved frame"),
                () ->
                        assertEquals(
                                0,
                                leftover,
                                "no response bytes may be left on the line for the next phase"),
                () ->
                        assertTrue(
                                elapsed < 5000,
                                "window two must not wait out the 10 s block timeout, took "
                                        + elapsed
                                        + " ms"));
    }

    @Test
    @Timeout(20)
    void windowedSendSkipsStaleBlockAcksBeforeTheEotAnswer() throws IOException {
        // Duplicate acknowledgements from a resend can still sit in the stream when the last
        // window is retired. Each ACK + number pair must be consumed as a block response, not
        // mistaken for the EOT answer (which would leave bytes on the line for the next session).
        byte[] payload = new byte[4 * 4096];
        Arrays.fill(payload, (byte) 0x4D);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        4,
                                        new byte[] {
                                            XModemTransfer.ACK,
                                            4,
                                            XModemTransfer.ACK,
                                            4,
                                            XModemTransfer.ACK,
                                            4,
                                            XModemTransfer.WINDOW_FRAME_ACK
                                        })));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        assertEquals(
                4,
                blockNumbers(serialPort.getWrites()).size(),
                "stale block ACKs belong to the retired window and must not trigger a resend");
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.EOT}),
                "a stale block ACK must not be mistaken for the EOT answer");
        assertEquals(0, serialPort.available(), "no response bytes may be left on the line");
    }

    @Test
    @Timeout(20)
    void windowedSendIgnoresAStaleAnswerForAnAlreadyRetiredWindow() throws IOException {
        // A repeated answer naming block 4 arrives while window two is still in flight. Its number
        // is behind every block of that window, so it must cover nothing: treating it as coverage
        // would retire blocks the receiver has not stored yet.
        byte[] payload = new byte[8 * 4096];
        Arrays.fill(payload, (byte) 0x49);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        8,
                                        new byte[] {
                                            XModemTransfer.ACK,
                                            4,
                                            XModemTransfer.ACK,
                                            4,
                                            XModemTransfer.ACK,
                                            8
                                        }),
                                new Stage(8, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        assertEquals(
                List.of(1, 2, 3, 4, 5, 6, 7, 8),
                blockNumbers(serialPort.getWrites()),
                "an answer whose number is behind the in-flight window covers nothing");
    }

    @Test
    @Timeout(20)
    void windowedSendGoesBackToNAcrossEveryWindowInFlight() throws IOException {
        // The receiver stored block 1 and rejected everything behind it. The retransmission has to
        // span both in-flight windows, not just the one the loss was noticed in: the receiver
        // discards blocks that arrive after a gap, so window two's survivors are gone too.
        byte[] payload = new byte[8 * 4096];
        Arrays.fill(payload, (byte) 0x4A);
        ByteArrayOutputStream nakBurst = new ByteArrayOutputStream();
        nakBurst.write(XModemTransfer.ACK);
        nakBurst.write(1);
        for (int block = 2; block <= 8; block++) {
            nakBurst.write(XModemTransfer.NAK);
            nakBurst.write(block);
        }
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(8, nakBurst.toByteArray()),
                                new Stage(15, windowedAcks(8)),
                                new Stage(15, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));

        assertEquals(
                List.of(1, 2, 3, 4, 5, 6, 7, 8, 2, 3, 4, 5, 6, 7, 8),
                blockNumbers(serialPort.getWrites()),
                "go-back-N covers every unacknowledged block in flight, in either window");
    }

    @Test
    @Timeout(30)
    void windowedSendRetransmitsAfterTheBlockTimeoutWhenNoAnswerComes() throws IOException {
        // Nothing at all comes back: the first window's stage never unlocks. The block timeout is
        // the only thing left that can end the round, and it must end it with a retransmission
        // rather than a failure.
        byte[] payload = new byte[4 * 4096];
        Arrays.fill(payload, (byte) 0x4B);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(new Stage(8, windowedAcks(4)), new Stage(8, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        long started = System.currentTimeMillis();
        assertTrue(transfer.send(payload));

        assertTrue(
                System.currentTimeMillis() - started >= 9_500,
                "a window with no answer at all waits out the block timeout first");
        assertEquals(
                List.of(1, 2, 3, 4, 1, 2, 3, 4),
                blockNumbers(serialPort.getWrites()),
                "the timeout retransmits the whole window from its first block");
    }

    private static List<Integer> blockNumbers(List<byte[]> writes) {
        List<Integer> numbers = new ArrayList<>();
        for (byte[] write : writes) {
            if (write.length > 4) {
                numbers.add(write[1] & 0xFF);
            }
        }
        return numbers;
    }

    @Test
    @Timeout(20)
    void aSenderWithTheWindowSwitchedOffIgnoresTheOfferAndUsesClassicC() throws IOException {
        // The receiver first offers 'W' and then 'C'. A sender configured for stop-and-wait must
        // ignore the offer, never echo 'W', and complete on the classic single-byte protocol.
        byte[] payload = new byte[4096];
        Arrays.fill(payload, (byte) 0x46);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED, XModemTransfer.C},
                        List.of(
                                new Stage(1, new byte[] {XModemTransfer.ACK}),
                                new Stage(1, new byte[] {XModemTransfer.ACK})));

        XModemTransfer transfer = new XModemTransfer(serialPort);
        transfer.setWindowBlocks(1);

        assertTrue(transfer.send(payload));
        assertEquals(
                0,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.WINDOWED}),
                "a classic sender must not echo the window offer");
    }

    @Test
    @Timeout(20)
    void windowedReceiveFollowsTheBlockHeaderWhenTheEchoWasLost() throws IOException {
        // A noisy line ate the sender's 'W' echo: the receiver never saw it and starts in classic
        // framing. The numbered header on the first block must switch it over, or every response
        // would be framed differently from what the sender expects.
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        byte[] third = blockOf(3);
        byte[] fourth = blockOf(4);
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 3, third);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 4, fourth);
        script.write(XModemTransfer.EOT);

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(4 * 128);

        assertArrayEquals(join(first, second, third, fourth), payload);
        assertArrayEquals(
                new byte[] {XModemTransfer.ACK, 4},
                serialPort.getWrites().get(1),
                "the block header alone must select numbered acknowledgements");
    }

    @Test
    @Timeout(20)
    void windowedSendIgnoresAStragglerCWithoutResendingTheBlock() throws IOException {
        // The classic path pays one duplicate-block re-send for a stray 'C' at an ACK position.
        // A windowed sender maps responses by block number, so the same straggler costs nothing.
        byte[] payload = new byte[3 * 4096];
        Arrays.fill(payload, (byte) 0x47);
        StagedSerialPortManager serialPort =
                new StagedSerialPortManager(
                        new byte[] {XModemTransfer.WINDOWED},
                        List.of(
                                new Stage(
                                        3,
                                        new byte[] {
                                            XModemTransfer.C,
                                            XModemTransfer.ACK,
                                            1,
                                            XModemTransfer.ACK,
                                            2,
                                            XModemTransfer.ACK,
                                            3
                                        }),
                                new Stage(3, windowedEotAck())));

        XModemTransfer transfer = new XModemTransfer(serialPort);

        assertTrue(transfer.send(payload));
        assertEquals(
                3,
                countDataPackets(serialPort.getWrites()),
                "a straggler inside a window must not trigger a re-send");
    }

    @Test
    @Timeout(20)
    void windowedReceiveAnswersAWholeWindowWithOneCumulativeAck() throws IOException {
        // Four blocks fill one window, so the receiver owes exactly one answer and it names the
        // last block it stored. Per-block replies are what this deferral exists to avoid: every
        // extra response is forward throughput lost on a bridged link.
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        byte[] third = blockOf(3);
        byte[] fourth = blockOf(4);
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.write(XModemTransfer.WINDOWED); // the sender's echo of our offer
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 3, third);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 4, fourth);
        script.write(XModemTransfer.EOT);

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(4 * 128);

        assertArrayEquals(join(first, second, third, fourth), payload);
        List<byte[]> writes = serialPort.getWrites();
        assertEquals(3, writes.size(), "window offer, one cumulative ACK, and the EOT answer");
        assertArrayEquals(new byte[] {XModemTransfer.WINDOWED}, writes.get(0), "the window offer");
        assertArrayEquals(
                new byte[] {XModemTransfer.ACK, 4},
                writes.get(1),
                "one answer covers the window and names its last block");
        assertArrayEquals(
                new byte[] {XModemTransfer.WINDOW_FRAME_ACK},
                writes.get(2),
                "the EOT acknowledgement uses the distinct control-frame byte");
    }

    @Test
    @Timeout(20)
    void windowedReceiveAnswersInterleavedFrameAndEotWithTheControlFrameByte() throws IOException {
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        byte[] third = blockOf(3);
        byte[] fourth = blockOf(4);
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.write(XModemTransfer.WINDOWED); // the sender's echo of our offer
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 3, third);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 4, fourth);
        script.writeBytes(INTERLEAVE_FRAME);
        script.write(XModemTransfer.EOT);

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(4 * 128);

        assertArrayEquals(join(first, second, third, fourth), payload);
        List<byte[]> writes = serialPort.getWrites();
        assertEquals(4, writes.size(), "offer, window ACK, frame ACK, EOT ACK");
        assertArrayEquals(new byte[] {XModemTransfer.ACK, 4}, writes.get(1));
        assertArrayEquals(
                new byte[] {XModemTransfer.WINDOW_FRAME_ACK},
                writes.get(2),
                "an interleaved frame is answered with the control-frame byte");
        assertArrayEquals(
                new byte[] {XModemTransfer.WINDOW_FRAME_ACK},
                writes.get(3),
                "EOT is answered with the control-frame byte");
    }

    @Test
    @Timeout(20)
    void windowedReceiveFlushesTheOwedAckWhenTheLineGoesQuiet() throws IOException {
        // A partial final window: two blocks, then the sender stops because it is waiting for an
        // answer. Nothing completes a window here, so the quiet wait at the loop head is the only
        // thing that can release the transfer.
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        ByteArrayOutputStream before = new ByteArrayOutputStream();
        appendPacket(before, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(before, XModemTransfer.SOH_WINDOWED, 2, second);
        ByteArrayOutputStream after = new ByteArrayOutputStream();
        after.write(XModemTransfer.EOT);

        GapSerialPortManager serialPort =
                new GapSerialPortManager(before.toByteArray(), after.toByteArray(), 40);
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(2 * 128);

        assertArrayEquals(join(first, second), payload);
        List<byte[]> writes = serialPort.getWrites();
        assertArrayEquals(new byte[] {XModemTransfer.WINDOWED}, writes.get(0), "the window offer");
        assertArrayEquals(
                new byte[] {XModemTransfer.ACK, 2},
                writes.get(1),
                "a finished window is answered without waiting for the next block");
    }

    @Test
    @Timeout(20)
    void windowedReceiveAcceptsAResentOlderBlockWithoutSavingItTwice() throws IOException {
        // A go-back-N resend after a lost ACK: block 1 arrives again while 2 is already saved.
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        byte[] third = blockOf(3);
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.write(XModemTransfer.WINDOWED);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 3, third);
        script.write(XModemTransfer.EOT);

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(3 * 128);

        assertArrayEquals(join(first, second, third), payload);
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.ACK, 2}),
                "the resend is answered at once with the highest block stored, not with the"
                        + " duplicate's own number — that would make the sender resend block 2");
    }

    @Test
    @Timeout(20)
    void windowedReceiveNaksABlockAheadOfTheExpectedOne() throws IOException {
        byte[] first = blockOf(1);
        byte[] second = blockOf(2);
        ByteArrayOutputStream script = new ByteArrayOutputStream();
        script.write(XModemTransfer.WINDOWED);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second); // arrives before block 1
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 1, first);
        appendPacket(script, XModemTransfer.SOH_WINDOWED, 2, second);
        script.write(XModemTransfer.EOT);

        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(script.toByteArray());
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] payload = transfer.receive(2 * 128);

        assertArrayEquals(join(first, second), payload);
        assertEquals(
                1,
                countWrites(serialPort.getWrites(), new byte[] {XModemTransfer.NAK, 2}),
                "an out-of-order block is NAKed with its own number");
    }

    @Test
    @Timeout(20)
    void aClassicReceiveStillAnswersWithSingleBytes() throws IOException {
        // The sender ignores the window offer and starts a classic block stream. Every response
        // must stay a single byte, or an old sender would read the number as a control byte.
        byte[] payload = "classic".getBytes(StandardCharsets.UTF_8);
        RecordingTestSerialPortManager serialPort =
                new RecordingTestSerialPortManager(buildSohFrame(payload));
        XModemTransfer transfer = new XModemTransfer(serialPort);

        byte[] result = transfer.receive(payload.length);

        assertArrayEquals(payload, result);
        for (byte[] write : serialPort.getWrites()) {
            assertEquals(1, write.length, "classic responses are single bytes");
        }
    }

    /** Build an input of one leading byte followed by {@code ackCount} ACK bytes. */
    private static byte[] buildInput(byte first, int ackCount) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(first);
        for (int i = 0; i < ackCount; i++) {
            stream.write(XModemTransfer.ACK);
        }
        return stream.toByteArray();
    }

    private static int countWrites(List<byte[]> writes, byte[] expected) {
        int count = 0;
        for (byte[] write : writes) {
            if (Arrays.equals(write, expected)) {
                count++;
            }
        }
        return count;
    }

    private static byte[] windowedAcks(int... blockNumbers) {
        byte[] bytes = new byte[blockNumbers.length * 2];
        for (int i = 0; i < blockNumbers.length; i++) {
            bytes[i * 2] = XModemTransfer.ACK;
            bytes[i * 2 + 1] = (byte) (blockNumbers[i] & 0xFF);
        }
        return bytes;
    }

    private static byte[] windowedEotAck() {
        return new byte[] {XModemTransfer.WINDOW_FRAME_ACK};
    }

    private static byte[] blockOf(int seed) {
        byte[] block = new byte[128];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (seed * 31 + i);
        }
        return block;
    }

    private static void appendPacket(
            ByteArrayOutputStream out, byte header, int blockNumber, byte[] block) {
        int crc = XModemTransfer.calculateCRC16(block);
        out.write(header);
        out.write(blockNumber & 0xFF);
        out.write(255 - (blockNumber & 0xFF));
        out.writeBytes(block);
        out.write((crc >> 8) & 0xFF);
        out.write(crc & 0xFF);
    }

    private static byte[] join(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] joined = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, joined, offset, part.length);
            offset += part.length;
        }
        return joined;
    }

    /** Count block packet writes (header + blockNum + complement + data + CRC), i.e. re-sends. */
    private static int countDataPackets(List<byte[]> writes) {
        int count = 0;
        for (byte[] write : writes) {
            if (write.length > 4) {
                count++;
            }
        }
        return count;
    }

    /** Like {@link #buildMultiBlockFrame(byte[])} but inserts a raw frame after the first block. */
    private static byte[] buildMultiBlockFrameWithInterleave(byte[] payload, byte[] frame) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        int offset = 0;
        int blockNumber = 1;
        while (offset < payload.length) {
            int remaining = payload.length - offset;
            int blockSize;
            byte header;
            if (remaining >= 4096) {
                blockSize = 4096;
                header = XModemTransfer.STX4K;
            } else if (remaining >= 1024) {
                blockSize = 1024;
                header = XModemTransfer.STX;
            } else {
                blockSize = 128;
                header = XModemTransfer.SOH;
            }
            byte[] block = new byte[blockSize];
            int toCopy = Math.min(remaining, blockSize);
            System.arraycopy(payload, offset, block, 0, toCopy);
            Arrays.fill(block, toCopy, blockSize, (byte) 0x1A);

            int crc = XModemTransfer.calculateCRC16(block);
            stream.write(header);
            stream.write(blockNumber & 0xFF);
            stream.write(255 - (blockNumber & 0xFF));
            stream.writeBytes(block);
            stream.write((crc >> 8) & 0xFF);
            stream.write((crc & 0xFF));

            offset += toCopy;
            blockNumber++;
            if (blockNumber == 2) {
                stream.writeBytes(frame);
            }
        }
        stream.write(XModemTransfer.EOT);
        return stream.toByteArray();
    }

    /** Response script that becomes readable only after a number of data packets were written. */
    private record Stage(int afterPackets, byte[] bytes) {}

    /**
     * Port manager with a two-part script: handshake bytes are readable immediately, while the
     * response stages are revealed only once the sender has written the stated number of data
     * packets. That is what makes a pipelining assertion meaningful — a stop-and-wait sender blocks
     * on a silent port instead of producing the writes that would unlock the next stage.
     */
    private static final class StagedSerialPortManager extends SerialPortManager {
        private final byte[] handshake;
        private final List<Stage> stages;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();
        private int handshakePos;
        private int stageIndex;
        private int stagePos;
        private int packetsWritten;

        private StagedSerialPortManager(byte[] handshake, List<Stage> stages) {
            this.handshake = handshake;
            this.stages = stages;
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            if (handshakePos < handshake.length) {
                return handshake.length - handshakePos;
            }
            while (stageIndex < stages.size()) {
                Stage stage = stages.get(stageIndex);
                if (packetsWritten < stage.afterPackets()) {
                    return 0;
                }
                if (stagePos < stage.bytes().length) {
                    return stage.bytes().length - stagePos;
                }
                stageIndex++;
                stagePos = 0;
            }
            return 0;
        }

        @Override
        public int read() {
            if (available() <= 0) {
                return -1;
            }
            if (handshakePos < handshake.length) {
                return handshake[handshakePos++] & 0xFF;
            }
            Stage stage = stages.get(stageIndex);
            return stage.bytes()[stagePos++] & 0xFF;
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
            if (data.length > 4) {
                packetsWritten++;
            }
        }

        @Override
        public void clearInputBuffer() {
            // Intentionally ignored in test.
        }
    }

    /**
     * Port manager whose input pauses between two scripted halves. The gap is what a deferred
     * acknowledgement has to notice: the sender stopped mid-window and is waiting for an answer, so
     * the receiver only learns that by the line going quiet.
     */
    private static final class GapSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream before;
        private final ByteArrayInputStream after;
        private final long afterAvailableAt;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        private GapSerialPortManager(byte[] before, byte[] after, int gapMs) {
            this.before = new ByteArrayInputStream(before);
            this.after = new ByteArrayInputStream(after);
            this.afterAvailableAt = System.currentTimeMillis() + gapMs;
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            if (before.available() > 0) {
                return before.available();
            }
            return System.currentTimeMillis() >= afterAvailableAt ? after.available() : 0;
        }

        @Override
        public int read() throws IOException {
            if (before.available() > 0) {
                return before.read();
            }
            if (System.currentTimeMillis() >= afterAvailableAt) {
                return after.read();
            }
            return -1;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = read();
                if (read < 0) {
                    throw new IOException("gap before " + length + " bytes were available");
                }
                data[bytesRead++] = (byte) read;
            }
            return data;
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
            // Intentionally ignored in test.
        }
    }

    /**
     * Port manager that records every outbound write so frames and control bytes can be asserted.
     */
    private static final class RecordingTestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        private RecordingTestSerialPortManager(byte[] input) {
            this.inputStream = new ByteArrayInputStream(input);
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() throws IOException {
            return inputStream.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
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
            // Intentionally ignored in test.
        }
    }

    /**
     * Port manager that interrupts the sending thread as soon as the first data packet has been
     * written - what {@code worker.cancel(true)} does to a live transfer.
     */
    private static final class InterruptingTestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();
        final AtomicInteger dataPackets = new AtomicInteger();

        private InterruptingTestSerialPortManager(byte[] input) {
            this.inputStream = new ByteArrayInputStream(input);
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() {
            return inputStream.read();
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
            if (data.length > 4) { // a data packet, not a control frame
                dataPackets.incrementAndGet();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Port manager whose reads always yield an immediate garbage byte (available() reports data,
     * read() returns EOF which readByteWithTimeout masks to 0xFF), so ACK waits fail instantly
     * instead of after the full 10 s timeout.
     */
    private static final class GarbageResponseTestSerialPortManager extends SerialPortManager {
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return 1;
        }

        @Override
        public int read() {
            return -1;
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
        }
    }

    private static byte[] buildMultiBlockFrame(byte[] payload) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        int offset = 0;
        int blockNumber = 1;
        while (offset < payload.length) {
            int remaining = payload.length - offset;
            int blockSize;
            byte header;
            if (remaining >= 4096) {
                blockSize = 4096;
                header = XModemTransfer.STX4K;
            } else if (remaining >= 1024) {
                blockSize = 1024;
                header = XModemTransfer.STX;
            } else {
                blockSize = 128;
                header = XModemTransfer.SOH;
            }
            byte[] block = new byte[blockSize];
            int toCopy = Math.min(remaining, blockSize);
            System.arraycopy(payload, offset, block, 0, toCopy);
            Arrays.fill(block, toCopy, blockSize, (byte) 0x1A);

            int crc = XModemTransfer.calculateCRC16(block);
            stream.write(header);
            stream.write(blockNumber & 0xFF);
            stream.write(255 - (blockNumber & 0xFF));
            stream.writeBytes(block);
            stream.write((crc >> 8) & 0xFF);
            stream.write(crc & 0xFF);

            offset += toCopy;
            blockNumber++;
        }
        stream.write(XModemTransfer.EOT);
        return stream.toByteArray();
    }

    private static byte[] buildSohFrame(byte[] payload) {
        byte[] block = new byte[128];
        Arrays.fill(block, (byte) 0x1A);
        System.arraycopy(payload, 0, block, 0, payload.length);

        int crc = XModemTransfer.calculateCRC16(block);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(XModemTransfer.SOH);
        stream.write(1);
        stream.write(254);
        stream.writeBytes(block);
        stream.write((crc >> 8) & 0xFF);
        stream.write(crc & 0xFF);
        stream.write(XModemTransfer.EOT);
        return stream.toByteArray();
    }

    private static final class TestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;

        private TestSerialPortManager(byte[] input) {
            this.inputStream = new ByteArrayInputStream(input);
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() throws IOException {
            return inputStream.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
        }

        @Override
        public void write(int b) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void write(byte[] data) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void clearInputBuffer() throws IOException {
            // Intentionally ignored in test.
        }
    }

    /** Port manager whose clearInputBuffer purges buffered input, like the real serial driver. */
    private static final class PurgingTestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;

        private PurgingTestSerialPortManager(byte[] input) {
            this.inputStream = new ByteArrayInputStream(input);
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() throws IOException {
            return inputStream.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
        }

        @Override
        public void write(int b) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void write(byte[] data) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void clearInputBuffer() throws IOException {
            while (inputStream.available() > 0) {
                inputStream.read();
            }
        }
    }

    /** Port manager whose input only becomes visible after a delay, simulating a slow sender. */
    private static final class DelayedTestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;
        private final long deliverAtMillis;

        private DelayedTestSerialPortManager(byte[] input, long delayMillis) {
            this.inputStream = new ByteArrayInputStream(input);
            this.deliverAtMillis = System.currentTimeMillis() + delayMillis;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return System.currentTimeMillis() >= deliverAtMillis ? inputStream.available() : 0;
        }

        @Override
        public int read() throws IOException {
            return inputStream.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
        }

        @Override
        public void write(int b) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void write(byte[] data) throws IOException {
            // Intentionally ignored in test.
        }

        @Override
        public void clearInputBuffer() throws IOException {
            // Intentionally ignored in test.
        }
    }

    /**
     * Port manager that serves one byte run immediately and a second run only once the sender
     * reaches a scripted point in the session, so the straggler tests do not depend on wall-clock
     * timing that slides across the 50ms drain pause on loaded CI runners:
     *
     * <ul>
     *   <li>{@link Release#AFTER_DRAIN_PAUSE}: the second run becomes readable on the first {@code
     *       available()} call at least 20ms after the handshake byte was read (or on the first
     *       packet write, whichever comes first). With the conservative pause in place the sender
     *       wakes from its 50ms sleep, sees the straggler and drains it; without the pause the
     *       straggler only surfaces at the block's ACK position and costs a re-send.
     *   <li>{@link Release#AFTER_FIRST_WRITE}: the second run is released when the sender writes
     *       its first packet, so the straggler is read at the block's ACK position.
     * </ul>
     */
    private static final class StagedTestSerialPortManager extends SerialPortManager {
        /** Point in the session at which the staged second byte run becomes readable. */
        enum Release {
            AFTER_DRAIN_PAUSE,
            AFTER_FIRST_WRITE
        }

        private static final long PAUSE_PROBE_NANOS = 20_000_000L;

        private ByteArrayInputStream immediate;
        private ByteArrayInputStream delayed;
        private Release release;
        private volatile boolean released;
        private volatile long handshakeReadAtNanos;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        private StagedTestSerialPortManager(byte[] immediate, byte[] delayed, Release release) {
            restage(immediate, delayed, release);
        }

        /** Re-arms the staged delivery for the next session on the same manager. */
        void restage(byte[] immediate, byte[] delayed, Release release) {
            this.immediate = new ByteArrayInputStream(immediate);
            this.delayed = new ByteArrayInputStream(delayed);
            this.release = release;
            this.released = false;
            this.handshakeReadAtNanos = 0L;
        }

        /** Bumps the port-session epoch like a real close/open pair, keeping the streams. */
        void simulateReconnect() {
            bumpSessionEpoch();
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            if (release == Release.AFTER_DRAIN_PAUSE
                    && !released
                    && handshakeReadAtNanos != 0L
                    && System.nanoTime() - handshakeReadAtNanos >= PAUSE_PROBE_NANOS) {
                released = true;
            }
            int count = immediate.available();
            if (released) {
                count += delayed.available();
            }
            return count;
        }

        @Override
        public int read() {
            if (immediate.available() > 0) {
                int b = immediate.read();
                if (immediate.available() == 0 && handshakeReadAtNanos == 0L) {
                    handshakeReadAtNanos = System.nanoTime();
                }
                return b;
            }
            return delayed.read();
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
            releaseOnWrite();
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
            releaseOnWrite();
        }

        private void releaseOnWrite() {
            if (release == Release.AFTER_FIRST_WRITE
                    || (release == Release.AFTER_DRAIN_PAUSE && handshakeReadAtNanos != 0L)) {
                released = true;
            }
        }
    }

    /**
     * Port manager that serves one byte run immediately and a second run only after a wall-clock
     * delay, simulating a withheld XMODEM trailer (a byte the link parks until the sender's next
     * write). While the delay has not elapsed, {@code available()} reports nothing — a read then
     * times out exactly like a silent line, instead of hitting end-of-stream.
     */
    private static final class WithheldTrailerTestSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream immediate;
        private final ByteArrayInputStream delayed;
        private final long delayedAtMillis;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        private WithheldTrailerTestSerialPortManager(
                byte[] immediate, byte[] delayed, long delayMillis) {
            this.immediate = new ByteArrayInputStream(immediate);
            this.delayed = new ByteArrayInputStream(delayed);
            this.delayedAtMillis = System.currentTimeMillis() + delayMillis;
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return System.currentTimeMillis() >= delayedAtMillis
                    ? immediate.available() + delayed.available()
                    : immediate.available();
        }

        @Override
        public int read() {
            if (immediate.available() > 0) {
                return immediate.read();
            }
            return delayed.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int offset = 0;
            while (offset < length) {
                int b = read();
                if (b < 0) {
                    throw new IOException("Unexpected end of staged input");
                }
                data[offset++] = (byte) b;
            }
            return data;
        }

        @Override
        public void write(int b) {
            writes.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] data) {
            writes.add(data.clone());
        }
    }

    /**
     * Port manager whose scripted input can be swapped between receives, so one {@link
     * XModemTransfer} instance can be driven across a port-session teardown and reopen (the
     * instance is reused across reconnects in production). The optional {@code onLastByteRead}
     * callback fires while the final scripted byte is being read, letting a test land a session
     * teardown at an exact point inside the receive loop. {@code teardownSession} and {@code
     * startFreshSession} bump the epoch exactly like a real close/open pair.
     */
    private static final class RestageableTestSerialPortManager extends SerialPortManager {
        private volatile ByteArrayInputStream inputStream = new ByteArrayInputStream(new byte[0]);
        private volatile Runnable onLastByteRead;
        private final List<byte[]> writes = new CopyOnWriteArrayList<>();

        void stage(byte[] input, Runnable onLastByteRead) {
            this.inputStream = new ByteArrayInputStream(input);
            this.onLastByteRead = onLastByteRead;
        }

        void teardownSession() {
            bumpSessionEpoch();
        }

        void startFreshSession(byte[] input) {
            stage(input, null);
            bumpSessionEpoch();
        }

        List<byte[]> getWrites() {
            return writes;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() {
            int b = inputStream.read();
            if (b >= 0 && inputStream.available() == 0 && onLastByteRead != null) {
                Runnable callback = onLastByteRead;
                onLastByteRead = null;
                callback.run();
            }
            return b;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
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
            // Intentionally ignored in test.
        }
    }
}
