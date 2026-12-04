package com.filesync.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.serial.SerialPortManager;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A best-effort DISCONNECT must never wait behind a long-running wire operation. */
class SyncProtocolDisconnectTest {

    @Test
    @Timeout(10)
    void disconnectNotificationDoesNotWaitBehindALongTransfer() throws Exception {
        RecordingSerialPortManager serialPort = new RecordingSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serialPort);
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        Thread holder =
                new Thread(
                        () -> {
                            protocol.lockWire();
                            lockHeld.countDown();
                            try {
                                releaseLock.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                protocol.unlockWire();
                            }
                        },
                        "LongTransfer");
        holder.setDaemon(true);
        holder.start();
        assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "the transfer must hold the write lock");

        try {
            long startedAt = System.nanoTime();
            assertFalse(
                    protocol.trySendDisconnect(100),
                    "a busy wire must make the notification skip, not block");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertTrue(
                    elapsedMs < 1000,
                    "the notification must return near its deadline, took " + elapsedMs + " ms");
            assertTrue(serialPort.sentLines.isEmpty(), "no frame may be written mid-transfer");
        } finally {
            releaseLock.countDown();
            holder.join(5000);
        }

        assertTrue(protocol.trySendDisconnect(1000), "the frame goes out once the wire is free");
        assertEquals(1, serialPort.sentLines.size());
        assertTrue(serialPort.sentLines.get(0).contains(SyncProtocol.CMD_DISCONNECT));
    }

    private static final class RecordingSerialPortManager extends SerialPortManager {
        final List<String> sentLines = new CopyOnWriteArrayList<>();

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void writeLine(String line) {
            sentLines.add(line);
        }
    }
}
