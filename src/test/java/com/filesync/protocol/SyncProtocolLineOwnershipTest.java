package com.filesync.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The command stream and an XMODEM transfer share one wire, and two threads read it at the same
 * time: the listener loop waits for command frames while a transfer moves the payload.
 *
 * <p>The transfer owns the line while it runs. A command reader that takes a byte in that window
 * desynchronises the block parser - the header, the block number and the payload are consumed in
 * order - so one stolen byte turns the whole transfer into a run of "unexpected header" NAKs until
 * it aborts. This is the state a cancelled session leaves behind: the receiver answered the last
 * block of the cancelled transfer, that acknowledgement is still on the line, and the next session
 * starts on top of it.
 *
 * <p>The other side of the rule matters just as much: the thread that owns a synchronous exchange
 * still has to read its command frame while the XMODEM flag is set. The shared-text path does
 * exactly that - it announces its command and waits for the peer's acknowledgement in the window
 * that opens the transfer.
 *
 * <p>And the wire can change hands without any transfer involved: a synchronous exchange that
 * starts while the listener is already parked mid-frame must take the command stream over cleanly -
 * the listener stops consuming, the bytes it already took survive in the shared pending line, and
 * the exchange assembles the whole frame. Two readers that keep racing for bytes split the frame
 * between their buffers and lose it to both.
 */
class SyncProtocolLineOwnershipTest {

    @Test
    @Timeout(60)
    void aCommandReaderWaitingOnTheLineDoesNotStealTheTransferBytes() throws Exception {
        SharedLinePort port = new SharedLinePort();
        SyncProtocol protocol = new SyncProtocol(port);
        protocol.setTimeout(5_000);

        // A stale acknowledgement from a cancelled session. It never gets a newline, so the
        // command reader stays inside its line read - exactly where the listener loop sits when
        // the next session starts.
        port.feed(0x06);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<SyncProtocol.Message> commandReader =
                    pool.submit(() -> protocol.receiveCommand());
            // The command reader has taken the stale byte and is waiting for the rest of its line.
            assertTrue(awaitConsumed(port, 1), "the command reader never took the stale byte");

            byte[] payload = "the shared text payload".getBytes(StandardCharsets.UTF_8);
            Future<String> transfer =
                    pool.submit(() -> protocol.receiveSharedTextData(false, payload.length));

            // The transfer clears the line before it starts; the peer's answer and the block may
            // only arrive after that, or they would be cleared away again.
            assertTrue(
                    port.awaitCleared(10, TimeUnit.SECONDS), "the transfer never cleared the line");
            port.feed(XModemTransfer.WINDOWED);
            port.feed(windowedBlock(payload));

            assertEquals(
                    new String(payload, StandardCharsets.UTF_8),
                    transfer.get(30, TimeUnit.SECONDS),
                    "the transfer must receive every byte of its block");
            commandReader.cancel(true);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void aCommandReaderWaitingOnTheLineDoesNotStealTheTransferBytesOfALongerPayload()
            throws Exception {
        SharedLinePort port = new SharedLinePort();
        SyncProtocol protocol = new SyncProtocol(port);
        protocol.setTimeout(5_000);

        // A stale byte plus a newline-free tail: the reader is inside its line read and keeps
        // asking for more, which is where it used to swallow the whole block.
        port.feed(0x06, 0x08);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<SyncProtocol.Message> commandReader =
                    pool.submit(() -> protocol.receiveCommand());
            assertTrue(awaitConsumed(port, 2), "the command reader never took the stale bytes");

            // Long enough to span several blocks, so a reader that steals a byte in the middle
            // cannot recover by luck.
            byte[] payload = new byte[3_000];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) ('a' + (i % 26));
            }
            Future<String> transfer =
                    pool.submit(() -> protocol.receiveSharedTextData(false, payload.length));

            assertTrue(
                    port.awaitCleared(10, TimeUnit.SECONDS), "the transfer never cleared the line");
            port.feed(XModemTransfer.WINDOWED);
            port.feed(windowedBlocks(payload));

            assertEquals(
                    new String(payload, StandardCharsets.UTF_8),
                    transfer.get(30, TimeUnit.SECONDS),
                    "the transfer must receive every byte of its blocks");
            commandReader.cancel(true);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(90)
    void theOwnerOfASynchronousExchangeReadsItsFrameWhileTheTransferFlagIsSet() throws Exception {
        SharedLinePort port = new SharedLinePort();
        SyncProtocol protocol = new SyncProtocol(port);
        protocol.setTimeout(5_000);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // The passive listener: it must stay off the wire while the transfer flag is set,
            // or it would answer the peer's acknowledgement instead of the sender.
            Future<String> listener =
                    pool.submit(
                            () -> {
                                try {
                                    SyncProtocol.Message msg = protocol.receiveCommand();
                                    return msg == null ? null : msg.getCommand();
                                } catch (IOException e) {
                                    return null;
                                }
                            });

            // The sender announces its text and waits for the peer's acknowledgement. The
            // transfer flag is already set at that point - the payload follows the
            // acknowledgement - so the owner of the exchange still has to be able to read.
            // The text has to exceed the inline limit, otherwise it never reaches the
            // transfer path at all.
            String text = "x".repeat(5_000);
            Future<Exception> sender =
                    pool.submit(
                            () -> {
                                try {
                                    protocol.sendSharedText(1_000L, text, false);
                                    return null;
                                } catch (Exception e) {
                                    return e;
                                }
                            });

            assertTrue(
                    port.awaitWritten("[[SYNC:SHARED_TEXT_DATA", 10, TimeUnit.SECONDS),
                    "the command frame never went out");
            port.feed("[[SYNC:ACK]]\n".getBytes(StandardCharsets.UTF_8));

            // The command timeout is five seconds. A sender that did not read its
            // acknowledgement would have given up by now with "Timeout waiting for command",
            // so a sender that is still running is a sender that read its frame - it is now
            // waiting for the peer to start the payload.
            Thread.sleep(9_000);
            if (sender.isDone()) {
                fail(
                        "the owner must read its acknowledgement, not time out on it: "
                                + failureOf(sender));
            }

            // Hand the wire back: the passive reader may look at the line again, and it must
            // not have seen the acknowledgement.
            sender.cancel(true);
            assertNull(
                    listener.get(30, TimeUnit.SECONDS),
                    "the passive reader must not have taken the acknowledgement");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void aSynchronousWaitTakesTheLineFromAReaderAlreadyMidFrame() throws Exception {
        SharedLinePort port = new SharedLinePort();
        SyncProtocol protocol = new SyncProtocol(port);
        protocol.setTimeout(5_000);

        // The head of a response frame, newline-free. The listener consumes it and parks inside
        // its line read - exactly where the listener loop sits when a sync worker starts a
        // synchronous exchange right after a cancelled transfer, which is what made the
        // cancelled-transfer e2e flake: the response that arrived next was split between the
        // parked listener and the exchange, and the newline landed in the buffer that could not
        // parse it.
        byte[] head = "[[SYNC:MANIFEST_DA".getBytes(StandardCharsets.UTF_8);
        port.feed(head);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<SyncProtocol.Message> listener = pool.submit(() -> protocol.receiveCommand());
            assertTrue(awaitConsumed(port, head.length), "the listener never took the frame head");

            // The sync worker's wait claims the command stream while the listener is mid-frame.
            Future<SyncProtocol.Message> owner =
                    pool.submit(() -> protocol.waitForCommand(SyncProtocol.CMD_MANIFEST_DATA));
            // Let the claim land before the rest of the frame arrives. Even if it had not, the
            // shared pending line keeps the head for whoever completes the frame.
            Thread.sleep(200);
            port.feed("TA:113]]\n".getBytes(StandardCharsets.UTF_8));

            SyncProtocol.Message msg = owner.get(30, TimeUnit.SECONDS);
            assertEquals(SyncProtocol.CMD_MANIFEST_DATA, msg.getCommand());
            assertEquals(
                    "113",
                    msg.getParam(0),
                    "the owner must assemble the whole frame, including the bytes the"
                            + " parked listener had already consumed");
            assertNull(
                    listener.get(30, TimeUnit.SECONDS),
                    "the parked reader must yield the command stream to the synchronous exchange");
        } finally {
            pool.shutdownNow();
        }
    }

    /** The failure a task ended with, for the assertion messages. */
    private static String failureOf(Future<?> task) {
        try {
            return String.valueOf(task.get());
        } catch (Exception e) {
            return String.valueOf(e);
        }
    }

    /** Waits until the given number of bytes has been taken off the line. */
    private static boolean awaitConsumed(SharedLinePort port, int count)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (port.consumed() >= count) {
                return true;
            }
            Thread.sleep(1);
        }
        return false;
    }

    /** One windowed block carrying the whole payload, followed by the end marker. */
    private static byte[] windowedBlock(byte[] payload) {
        byte[] block = new byte[128];
        Arrays.fill(block, (byte) 0x1A);
        System.arraycopy(payload, 0, block, 0, Math.min(payload.length, block.length));

        int crc = XModemTransfer.calculateCRC16(block);
        byte[] packet = new byte[3 + block.length + 3];
        packet[0] = XModemTransfer.SOH_WINDOWED;
        packet[1] = (byte) 1;
        packet[2] = (byte) 254;
        System.arraycopy(block, 0, packet, 3, block.length);
        packet[3 + block.length] = (byte) ((crc >> 8) & 0xFF);
        packet[3 + block.length + 1] = (byte) (crc & 0xFF);
        // The end marker: without it the receiver keeps waiting for another block instead of
        // finishing the transfer.
        packet[3 + block.length + 2] = XModemTransfer.EOT;
        return packet;
    }

    /** Windowed blocks carrying the whole payload, numbered from one. */
    private static byte[] windowedBlocks(byte[] payload) {
        java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
        int blockSize = 128;
        int offset = 0;
        int blockNumber = 1;
        while (offset < payload.length) {
            byte[] block = new byte[blockSize];
            Arrays.fill(block, (byte) 0x1A);
            int toCopy = Math.min(payload.length - offset, blockSize);
            System.arraycopy(payload, offset, block, 0, toCopy);

            int crc = XModemTransfer.calculateCRC16(block);
            stream.write(XModemTransfer.SOH_WINDOWED);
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

    /**
     * A port whose inbound bytes are shared by every reader, like a real serial line. Reads never
     * block: a byte that is not there yet is reported as "nothing yet", so a reader can poll and
     * notice that the line changed hands.
     */
    private static final class SharedLinePort extends SerialPortManager {
        private final Queue<Integer> inbound = new ConcurrentLinkedQueue<>();
        private final AtomicInteger consumed = new AtomicInteger();
        private final CountDownLatch cleared = new CountDownLatch(1);
        private final ByteArrayOutputStream written = new ByteArrayOutputStream();

        void feed(int... bytes) {
            for (int b : bytes) {
                inbound.add(b & 0xFF);
            }
        }

        void feed(byte[] bytes) {
            for (byte b : bytes) {
                inbound.add(b & 0xFF);
            }
        }

        int consumed() {
            return consumed.get();
        }

        boolean awaitCleared(long timeout, TimeUnit unit) throws InterruptedException {
            return cleared.await(timeout, unit);
        }

        /** Waits until the written bytes contain the given text. */
        boolean awaitWritten(String needle, long timeout, TimeUnit unit)
                throws InterruptedException {
            long deadline = System.currentTimeMillis() + unit.toMillis(timeout);
            while (System.currentTimeMillis() < deadline) {
                if (written.toString(StandardCharsets.UTF_8).contains(needle)) {
                    return true;
                }
                Thread.sleep(1);
            }
            return false;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        /**
         * A low baud rate keeps the inline limit of the shared-text path small, so the test text is
         * large enough to reach the XMODEM path instead of riding inside a command frame.
         */
        @Override
        public int getBaudRate() {
            return 9_600;
        }

        @Override
        public int available() {
            return inbound.size();
        }

        @Override
        public int read() {
            Integer b = inbound.poll();
            if (b == null) {
                return -1;
            }
            consumed.incrementAndGet();
            return b;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int read = 0;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (read < length) {
                Integer b = inbound.poll();
                if (b == null) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new IOException(
                                "Read timeout: expected " + length + " bytes, got " + read);
                    }
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Read interrupted", e);
                    }
                    continue;
                }
                consumed.incrementAndGet();
                data[read++] = (byte) (int) b;
            }
            return data;
        }

        /**
         * The line read a real driver performs: it takes everything up to the next newline, which
         * is how a reader that is already inside a line swallows whatever follows.
         */
        @Override
        public String readLine(int timeoutMs) throws IOException {
            StringBuilder sb = new StringBuilder();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                Integer b = inbound.poll();
                if (b == null) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Read interrupted", e);
                    }
                    continue;
                }
                consumed.incrementAndGet();
                if (b == '\n') {
                    return sb.toString();
                }
                if (b != '\r') {
                    sb.append((char) (int) b);
                }
            }
            throw new IOException("Read timeout");
        }

        @Override
        public void write(int b) {
            written.write(b);
        }

        @Override
        public void write(byte[] data) {
            written.writeBytes(data);
        }

        @Override
        public void clearInputBuffer() {
            inbound.clear();
            cleared.countDown();
        }
    }
}
