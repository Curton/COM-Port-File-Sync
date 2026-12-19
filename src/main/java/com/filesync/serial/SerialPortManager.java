package com.filesync.serial;

import com.fazecast.jSerialComm.SerialPort;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages serial port communication using jSerialComm library. Provides methods for listing,
 * opening, closing ports and reading/writing data.
 */
public class SerialPortManager {

    private static final int DEFAULT_BAUD_RATE = 115200;
    private static final int DEFAULT_DATA_BITS = 8;
    private static final int DEFAULT_STOP_BITS = SerialPort.ONE_STOP_BIT;
    private static final int DEFAULT_PARITY = SerialPort.NO_PARITY;
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int POLL_INTERVAL_MS = 1;

    private volatile SerialPort serialPort;
    private volatile InputStream inputStream;
    private volatile OutputStream outputStream;
    // Serializes concurrent write() calls (e.g. XMODEM blocks vs control-plane cancel/heartbeat)
    // so jSerialComm's non-thread-safe OutputStream never interleaves bytes or corrupts its
    // single-byte buffer. Kept separate from close() so port teardown can unblock a stuck write.
    private final Object writeLock = new Object();
    private int baudRate;
    private int dataBits;
    private int stopBits;
    private int parity;

    /**
     * Write timeout kept separate from the read timeout. {@link #setReadTimeout(int)} narrows the
     * native read timeout for a synchronous command wait; overwriting the write timeout with the
     * same slice would make a concurrent block write fail on a short poll window.
     */
    private int writeTimeoutMs = DEFAULT_TIMEOUT_MS;

    /**
     * Monotonic port-session epoch, bumped on every successful open and on every close. Loops that
     * live across a teardown (e.g. an XMODEM transfer between blocks) capture it and abort when it
     * changes, so a thread from a dead session cannot keep reading from and writing to a reopened
     * port: those streams belong to the new session.
     */
    private final AtomicLong sessionEpoch = new AtomicLong();

    public SerialPortManager() {
        this.baudRate = DEFAULT_BAUD_RATE;
        this.dataBits = DEFAULT_DATA_BITS;
        this.stopBits = DEFAULT_STOP_BITS;
        this.parity = DEFAULT_PARITY;
    }

    public SerialPortManager(int baudRate, int dataBits, int stopBits, int parity) {
        this.baudRate = baudRate;
        this.dataBits = dataBits;
        this.stopBits = stopBits;
        this.parity = parity;
    }

    /**
     * macOS virtual serial devices that are always present but cannot carry a link: the kernel
     * debug console and the Bluetooth incoming port, each exposed as a cu/tty pair. Hidden from the
     * port list so they neither clutter the drop-down nor trigger auto-connect.
     */
    private static final Set<String> IGNORED_PORT_NAMES =
            Set.of(
                    "cu.debug-console",
                    "tty.debug-console",
                    "cu.Bluetooth-Incoming-Port",
                    "tty.Bluetooth-Incoming-Port");

    /** Get list of available COM ports */
    public static List<String> getAvailablePorts() {
        List<String> portNames = new ArrayList<>();
        SerialPort[] ports = SerialPort.getCommPorts();
        for (SerialPort port : ports) {
            String portName = port.getSystemPortName();
            if (!isIgnoredPort(portName)) {
                portNames.add(portName);
            }
        }
        return portNames;
    }

    /** Whether the port is one of the macOS virtual devices that can never be a usable link. */
    static boolean isIgnoredPort(String portName) {
        return portName != null && IGNORED_PORT_NAMES.contains(portName);
    }

    /**
     * Open the specified COM port.
     *
     * <p>Retries a few times: on Windows the OS may not release the COM port immediately after a
     * {@link #close()}, so the first {@code openPort()} can fail. This is exercised when a port is
     * closed and immediately reopened, e.g. a manual reconnect after a link loss.
     */
    public boolean open(String portName) {
        final int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                serialPort = SerialPort.getCommPort(portName);
                serialPort.setBaudRate(baudRate);
                serialPort.setNumDataBits(dataBits);
                serialPort.setNumStopBits(stopBits);
                serialPort.setParity(parity);
                serialPort.setComPortTimeouts(
                        SerialPort.TIMEOUT_READ_SEMI_BLOCKING, DEFAULT_TIMEOUT_MS, writeTimeoutMs);

                if (serialPort.openPort()) {
                    inputStream = serialPort.getInputStream();
                    outputStream = serialPort.getOutputStream();
                    // A new port session just began: bump the epoch so any loop still running
                    // from the previous session sees the change at its next iteration and stops
                    // touching the port (its streams are the new session's now).
                    bumpSessionEpoch();
                    // Drain any stale data that may be lingering in hardware/driver
                    // buffers from a previous session. On reconnect, the UART FIFO
                    // can hold residual bytes that clearInputBuffer alone won't
                    // catch because they haven't yet been delivered to the stream.
                    // A short settling delay lets all in-flight bytes arrive so
                    // they can be purged before any protocol communication begins.
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    clearInputBuffer();
                    return true;
                }
                // Not opened: release this instance before retrying with a fresh one.
                serialPort.closePort();
            } catch (Exception e) {
                e.printStackTrace();
            }
            serialPort = null;
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** Close the serial port */
    public void close() {
        SerialPort port = serialPort;
        InputStream in = inputStream;
        OutputStream out = outputStream;
        inputStream = null;
        outputStream = null;
        serialPort = null;
        try {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        } finally {
            try {
                if (port != null && port.isOpen()) {
                    port.closePort();
                }
            } finally {
                // Teardown is a session transition too: bump so loops from the closed session
                // observe it. A later open() bumps again; both directions of the transition must be
                // visible.
                bumpSessionEpoch();
            }
        }
    }

    /**
     * Current port-session epoch. Changes on every successful {@code open} and every {@code close};
     * long-lived transfer loops capture it when they start and abort once it moves, so they cannot
     * keep reading/writing a port that was closed and reopened underneath them.
     */
    public long currentEpoch() {
        return sessionEpoch.get();
    }

    /**
     * Marks a port-session transition. Subclasses that override {@link #open(String)} or {@link
     * #close()} without calling super must call this from their overrides, or epoch-fenced loops
     * ({@link #currentEpoch()}) never observe the session change.
     */
    protected void bumpSessionEpoch() {
        sessionEpoch.incrementAndGet();
    }

    /** Check if port is open */
    public boolean isOpen() {
        SerialPort port = serialPort;
        return port != null && port.isOpen();
    }

    /** Write data to the serial port */
    public void write(byte[] data) throws IOException {
        synchronized (writeLock) {
            OutputStream out = requireOutputStream();
            out.write(data);
            out.flush();
        }
    }

    /** Write a single byte to the serial port */
    public void write(int b) throws IOException {
        synchronized (writeLock) {
            OutputStream out = requireOutputStream();
            out.write(b);
            out.flush();
        }
    }

    /** Read data from the serial port */
    public int read(byte[] buffer) throws IOException {
        InputStream in = requireInputStream();
        return in.read(buffer);
    }

    /** Read a single byte from the serial port with timeout */
    public int read() throws IOException {
        InputStream in = requireInputStream();
        return in.read();
    }

    /** Read exact number of bytes with timeout */
    public byte[] readExact(int length, int timeoutMs) throws IOException {
        InputStream in = requireInputStream();
        byte[] buffer = new byte[length];
        int bytesRead = 0;
        // Sliding/inactivity deadline: reset each time data arrives so a slow-but-progressing
        // transfer does not fail. Only a complete silence exceeding timeoutMs aborts the read.
        long deadline = System.currentTimeMillis() + timeoutMs;

        while (bytesRead < length) {
            if (System.currentTimeMillis() > deadline) {
                throw new IOException(
                        "Read timeout: expected " + length + " bytes, got " + bytesRead);
            }

            int available = in.available();
            if (available > 0) {
                int toRead = Math.min(available, length - bytesRead);
                try {
                    int read = in.read(buffer, bytesRead, toRead);
                    if (read > 0) {
                        bytesRead += read;
                        // Data is flowing — extend the deadline. This prevents a false timeout
                        // when bytes trickle in slowly (USB/UART flow control, sender stalls).
                        deadline = System.currentTimeMillis() + timeoutMs;
                    }
                } catch (IOException e) {
                    // The underlying serial port read may throw IOException on native timeout.
                    // Continue waiting if still within the overall timeout window.
                    if (!isOpen()) {
                        throw new IOException("Serial port closed during read", e);
                    }
                    if (System.currentTimeMillis() > deadline) {
                        throw new IOException(
                                "Read timeout: expected " + length + " bytes, got " + bytesRead);
                    }
                }
            } else {
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Read interrupted");
                }
            }
        }
        return buffer;
    }

    /** Read a line (until newline character) with UTF-8 encoding */
    public String readLine(int timeoutMs) throws IOException {
        InputStream in = requireInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long startTime = System.currentTimeMillis();

        while (true) {
            if (System.currentTimeMillis() - startTime > timeoutMs) {
                throw new IOException("Read timeout");
            }

            int b;
            try {
                b = in.read();
            } catch (IOException e) {
                // The underlying serial port read may throw IOException on native timeout
                // (e.g. Windows ERROR_TIMEOUT) rather than returning -1. Catch it and
                // continue waiting if still within the overall timeout window.
                if (!isOpen()) {
                    throw new IOException("Serial port closed during read", e);
                }
                if (System.currentTimeMillis() - startTime > timeoutMs) {
                    throw new IOException("Read timeout");
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Read interrupted");
                }
                continue;
            }

            if (b == -1) {
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Read interrupted");
                }
                continue;
            }

            if (b == '\n') {
                return baos.toString(StandardCharsets.UTF_8.name());
            }
            if (b != '\r') {
                baos.write(b);
            }
        }
    }

    /** Write a line (append newline) with UTF-8 encoding */
    public void writeLine(String line) throws IOException {
        write((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** Get the number of bytes available to read */
    public int available() throws IOException {
        InputStream in = inputStream;
        if (in == null) {
            if (!isOpen()) {
                return 0;
            }
            // The port claims to be open but has no stream: it can never carry a byte. Reporting
            // "nothing available" would make a reader wait out its whole timeout on a line that
            // is silent by construction - the port is broken, not busy.
            throw new IOException("Serial port input stream is not available");
        }
        return in.available();
    }

    /** Clear the input buffer */
    public void clearInputBuffer() throws IOException {
        InputStream in = inputStream;
        if (!isOpen() || in == null) {
            return;
        }
        while (in.available() > 0) {
            in.read();
        }
    }

    /** Set read timeout */
    public void setReadTimeout(int timeoutMs) {
        SerialPort port = serialPort;
        if (port != null) {
            // Read-only on purpose: the write timeout is a separate budget and must survive a
            // temporary command-read slice.
            port.setComPortTimeouts(
                    SerialPort.TIMEOUT_READ_SEMI_BLOCKING, timeoutMs, writeTimeoutMs);
        }
    }

    private InputStream requireInputStream() throws IOException {
        if (!isOpen()) {
            throw new IOException("Serial port is not open");
        }
        InputStream in = inputStream;
        if (in == null) {
            throw new IOException("Serial port input stream is not available");
        }
        return in;
    }

    private OutputStream requireOutputStream() throws IOException {
        if (!isOpen()) {
            throw new IOException("Serial port is not open");
        }
        OutputStream out = outputStream;
        if (out == null) {
            throw new IOException("Serial port output stream is not available");
        }
        return out;
    }

    public int getBaudRate() {
        return baudRate;
    }

    public void setBaudRate(int baudRate) {
        this.baudRate = baudRate;
        SerialPort port = serialPort;
        if (port != null) {
            port.setBaudRate(baudRate);
        }
    }

    public int getDataBits() {
        return dataBits;
    }

    public void setDataBits(int dataBits) {
        this.dataBits = dataBits;
        SerialPort port = serialPort;
        if (port != null) {
            port.setNumDataBits(dataBits);
        }
    }

    public int getStopBits() {
        return stopBits;
    }

    public void setStopBits(int stopBits) {
        this.stopBits = stopBits;
        SerialPort port = serialPort;
        if (port != null) {
            port.setNumStopBits(stopBits);
        }
    }

    public int getParity() {
        return parity;
    }

    public void setParity(int parity) {
        this.parity = parity;
        SerialPort port = serialPort;
        if (port != null) {
            port.setParity(parity);
        }
    }

    public String getPortName() {
        SerialPort port = serialPort;
        return port != null ? port.getSystemPortName() : null;
    }
}
