package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.port.DuplexLink;
import com.filesync.serial.XModemTransfer;
import java.io.File;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Reproduction probe for the high-speed transfer stall: the wire tap withholds a trailing partial
 * frame marker ({@code "[[") until the next write. An XMODEM packet's last two bytes are its CRC, so
 * a packet whose CRC is {@code 0x5B5B} ends in exactly that marker. When that packet is the last one
 * a window writes, the sender immediately waits for the window acknowledgement while the receiver
 * waits for the two held CRC bytes - neither side writes again, so the transfer sits in a full block
 * timeout before recovering.
 *
 * <p>The payload is crafted rather than random: the tail 128-byte block is brute-forced (two free
 * bytes, 65536 candidates) so its CRC is {@code 0x5B5B}, which makes the final packet of the second
 * in-flight window end in {@code "[["} deterministically. On a healthy 10 Mbps loopback the whole
 * transfer takes tens of milliseconds; the probe fails when it takes a block timeout instead.
 */
class TrailingBracketStallTest {

    private static final int BLOCK_4K = 4096;
    private static final int TAIL_BLOCK = 128;
    private static final long STALL_BOUND_MS = 5_000;

    @Test
    @Timeout(120)
    void aWindowWhoseLastPacketEndsInDoubleBracketMustNotStall() throws Exception {
        byte[] payload = payloadEndingInDoubleBracketCrc();
        Trace trace = new Trace(false, (File) null);
        WireModel model = new WireModel().baud(10_000_000).latencyMillis(0);
        DuplexLink link = new DuplexLink(trace, model);
        try {
            XModemTransfer sender = new XModemTransfer(link.sideA());
            XModemTransfer receiver = new XModemTransfer(link.sideB());
            Throwable[] failure = new Throwable[1];
            byte[][] received = new byte[1][];
            Thread reader =
                    new Thread(
                            () -> {
                                try {
                                    received[0] = receiver.receive(payload.length);
                                } catch (Throwable e) {
                                    failure[0] = e;
                                }
                            },
                            "trailing-bracket-receiver");
            reader.start();

            long started = System.nanoTime();
            boolean sent = sender.send(payload);
            reader.join(90_000);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            System.out.println(
                    "[probe] sent=" + sent + " elapsed=" + elapsedMs + "ms failure=" + failure[0]);
            System.out.println(
                    "[probe] A outbound " + link.sideA().outboundChannel().stats().summary());
            System.out.println(
                    "[probe] B inbound  " + link.sideB().inboundChannel().stats().summary());

            assertNull(failure[0], "receiver failed: " + failure[0]);
            assertTrue(sent, "sender reported failure");
            assertArrayEquals(payload, received[0]);
            assertTrue(
                    elapsedMs < STALL_BOUND_MS,
                    "the transfer took "
                            + elapsedMs
                            + " ms; a packet ending in \"[[\" stalled the window for a block"
                            + " timeout instead of completing at wire speed");
        } finally {
            link.close();
        }
    }

    /** Tail block brute-forced so the final XMODEM packet ends in the tap's held {@code "[["}. */
    private static byte[] payloadEndingInDoubleBracketCrc() {
        byte[] payload = new byte[4 * BLOCK_4K + TAIL_BLOCK];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ('a' + (i % 26));
        }
        byte[] tail = Arrays.copyOfRange(payload, 4 * BLOCK_4K, payload.length);
        boolean found = false;
        search:
        for (int first = 0; first < 256; first++) {
            for (int second = 0; second < 256; second++) {
                tail[0] = (byte) first;
                tail[1] = (byte) second;
                if (XModemTransfer.calculateCRC16(tail) == 0x5B5B) {
                    found = true;
                    break search;
                }
            }
        }
        assertTrue(found, "no two-byte tail produced a 0x5B5B CRC");
        System.arraycopy(tail, 0, payload, 4 * BLOCK_4K, TAIL_BLOCK);
        return payload;
    }
}
