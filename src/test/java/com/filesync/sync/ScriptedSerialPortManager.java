package com.filesync.sync;

import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link SerialPortManager} that never touches real hardware: it serves scripted protocol frames
 * from a byte queue, captures outbound {@link #writeLine(String)} calls, and can be flipped into a
 * mode where a read throws to simulate a communication failure. {@link #available()} reflects
 * whether a byte is queued (or whether a failure is staged) so the manager's listen-loop {@code
 * hasData()} gating works.
 *
 * <p>The queue holds bytes, not lines: the command reader takes a frame apart byte by byte (it has
 * to be able to hand the wire back to a transfer between two bytes), so a scripted frame is queued
 * the way it goes over the wire - the frame text plus its newline. XMODEM blocks and command frames
 * share that one queue, exactly like on a real line.
 */
class ScriptedSerialPortManager extends SerialPortManager {
    private final AtomicBoolean open = new AtomicBoolean(true);
    private volatile String portName;
    private final ConcurrentLinkedQueue<Byte> inbox = new ConcurrentLinkedQueue<>();
    private final List<String> written = new CopyOnWriteArrayList<>();
    private final AtomicInteger clearCalls = new AtomicInteger();
    private volatile boolean readLineThrows;
    private volatile boolean readLineTimesOut;
    private volatile boolean byteReadThrows;

    void feedLine(String frame) {
        feedBytes((frame + "\n").getBytes(StandardCharsets.UTF_8));
    }

    void feedBytes(byte[] data) {
        for (byte b : data) {
            inbox.add(b);
        }
    }

    void causeReadLineFailure() {
        readLineThrows = true;
    }

    /**
     * Makes the read throw the same "Read timeout" IOException the real serial port throws when a
     * peer stops responding, so read-timeout recovery paths can be exercised.
     */
    void causeReadTimeout() {
        readLineTimesOut = true;
    }

    void failByteReads() {
        byteReadThrows = true;
    }

    List<String> getWrittenLines() {
        return written;
    }

    @Override
    public boolean open(String portName) {
        this.portName = portName;
        open.set(true);
        // Same transition the real open() records.
        bumpSessionEpoch();
        return true;
    }

    @Override
    public void close() {
        open.set(false);
        bumpSessionEpoch();
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    @Override
    public String getPortName() {
        return portName;
    }

    @Override
    public int available() {
        if (readLineThrows || readLineTimesOut || byteReadThrows) {
            return 1;
        }
        return inbox.isEmpty() ? 0 : 1;
    }

    @Override
    public String readLine(int timeoutMs) throws IOException {
        if (readLineThrows) {
            throw new IOException("simulated communication loss");
        }
        if (readLineTimesOut) {
            throw new IOException("Read timeout");
        }
        StringBuilder line = new StringBuilder();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Byte b = inbox.poll();
            if (b == null) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while reading scripted bytes", e);
                }
                continue;
            }
            if (b == '\n') {
                return line.toString();
            }
            if (b != '\r') {
                line.append((char) (int) b);
            }
        }
        throw new IOException("Read timeout");
    }

    @Override
    public int read() throws IOException {
        if (byteReadThrows) {
            throw new IOException("simulated byte-read failure");
        }
        if (readLineThrows) {
            throw new IOException("simulated communication loss");
        }
        if (readLineTimesOut) {
            throw new IOException("Read timeout");
        }
        Byte b = inbox.poll();
        return b == null ? -1 : (b & 0xFF);
    }

    @Override
    public byte[] readExact(int length, int timeoutMs) throws IOException {
        byte[] data = new byte[length];
        int bytesRead = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (bytesRead < length && System.currentTimeMillis() < deadline) {
            if (byteReadThrows) {
                throw new IOException("simulated byte-read failure");
            }
            Byte b = inbox.poll();
            if (b == null) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while reading scripted bytes", e);
                }
                continue;
            }
            data[bytesRead++] = (byte) (int) b;
        }
        if (bytesRead < length) {
            throw new IOException(
                    "Timed out reading " + length + " scripted bytes (got " + bytesRead + ")");
        }
        return data;
    }

    @Override
    public void write(int b) {
        // XMODEM handshake bytes ('C', ACK, NAK) are not needed by the scripted peer.
    }

    @Override
    public void write(byte[] data) {
        // Same as above: outbound XMODEM blocks are discarded by the scripted peer.
    }

    @Override
    public void writeLine(String line) {
        written.add(line);
    }

    @Override
    public void clearInputBuffer() {
        clearCalls.incrementAndGet();
        // No-op otherwise: no real input stream to drain.
    }

    /** Number of times the protocol stack purged the inbound buffer. */
    int getClearCalls() {
        return clearCalls.get();
    }

    /** Build a single-block XMODEM/CRC stream (SOH frame + EOT) carrying the given payload. */
    static byte[] buildSohFrame(byte[] payload) {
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
}
