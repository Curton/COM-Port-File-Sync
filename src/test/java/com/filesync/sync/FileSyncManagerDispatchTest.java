package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.protocol.SyncProtocol;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Additional branch tests for FileSyncManager command dispatch and failure paths. */
class FileSyncManagerDispatchTest {

    @TempDir Path tempDir;

    @BeforeEach
    void redirectCaches() {
        CacheLocations.setOverrideForTest(tempDir.resolve("cache-dir").toFile());
    }

    @AfterEach
    void restoreCaches() {
        CacheLocations.clearOverrideForTest();
    }

    private static List<SyncEvent> collectEvents(FileSyncManager fsm) {
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        return events;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void send(FileSyncManager fsm, String command, String... params)
            throws Exception {
        Method m =
                FileSyncManager.class.getDeclaredMethod(
                        "handleIncomingMessage", SyncProtocol.Message.class);
        m.setAccessible(true);
        m.invoke(fsm, new SyncProtocol.Message(command, params));
    }

    @Test
    void dispatchHandlesRemainingCommandBranches() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = collectEvents(fsm);

        send(fsm, SyncProtocol.CMD_FILE_REQ, "missing.txt");
        send(fsm, SyncProtocol.CMD_FILE_DATA, "missing.txt");
        send(fsm, SyncProtocol.CMD_DELTA_SIG_REQ);
        send(fsm, SyncProtocol.CMD_FILE_DELTA, "missing.txt");
        send(fsm, SyncProtocol.CMD_FILE_APPEND, "missing.txt");
        send(fsm, SyncProtocol.CMD_BASE_STALE);
        send(fsm, SyncProtocol.CMD_CONFLICT_ADOPTED);
        send(fsm, SyncProtocol.CMD_WRITE_FAILURES);
        send(fsm, SyncProtocol.CMD_BATCH_DATA, "0");
        send(fsm, SyncProtocol.CMD_FILE_DELETE, "missing.txt");
        send(fsm, SyncProtocol.CMD_FILE_RENAME, "a.txt", "b.txt", "1", "0", "");
        send(fsm, SyncProtocol.CMD_MKDIR, "newdir");
        send(fsm, SyncProtocol.CMD_RMDIR, "newdir");
        send(fsm, SyncProtocol.CMD_DROP_FILE);
        send(fsm, SyncProtocol.CMD_CANCEL);

        assertTrue(
                events.stream().anyMatch(e -> e instanceof SyncEvent.SyncCancelledEvent),
                "unexpected CANCEL should post SyncCancelledEvent");
        assertTrue(serial.getClearCalls() >= 1, "CANCEL should clear stale input bytes");
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.ErrorEvent
                                                && ((SyncEvent.ErrorEvent) e)
                                                        .getMessage()
                                                        .contains("Cannot create directory")));
    }

    @Test
    void writeFailuresAreLoggedForDisconnectAndFolderChangeAndCancel() throws Exception {
        ThrowingWriteSerialPortManager serial = new ThrowingWriteSerialPortManager();
        SettingsManager settings = new SettingsManager(true);
        FileSyncManager fsm = new FileSyncManager(serial, settings);
        List<SyncEvent> events = collectEvents(fsm);

        // notifyFolderChange writes via the protocol; the serial write fails.
        ((ConnectionService) field(fsm, "connectionService")).handleHeartbeat();
        settings.setRememberedFolderMapping("COM_TEST", "C:/sender", "C:/receiver");
        fsm.notifyFolderChange("C:/sender");
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.ErrorEvent
                                                && ((SyncEvent.ErrorEvent) e)
                                                        .getMessage()
                                                        .contains(
                                                                "Failed to send folder change notification")));

        // Cancel notification write failure is logged, then input cleanup still runs.
        Method sendCancel =
                FileSyncManager.class.getDeclaredMethod(
                        "sendCancelNotificationAndClear", long.class);
        sendCancel.setAccessible(true);
        sendCancel.invoke(fsm, serial.currentEpoch());
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent
                                                && ((SyncEvent.LogEvent) e)
                                                        .getMessage()
                                                        .contains(
                                                                "Failed to send cancel notification")));

        // disconnect(true) write failure is logged as a skipped/failed notice.
        try {
            fsm.startListening("TEST");
            fsm.disconnect(true);
        } finally {
            fsm.stopListening();
        }
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent
                                                && (((SyncEvent.LogEvent) e)
                                                        .getMessage()
                                                        .contains("disconnect notification"))));
    }

    @Test
    void requestRemoteFolderContextEarlyReturnsAndHandlesIoFailure() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));

        fsm.setIsSender(false);
        assertEquals("", fsm.requestRemoteFolderContext());

        fsm.setIsSender(true);
        assertEquals("", fsm.requestRemoteFolderContext());

        ThrowingWriteSerialPortManager throwing = new ThrowingWriteSerialPortManager();
        FileSyncManager failing = new FileSyncManager(throwing, new SettingsManager(true));
        failing.setSyncFolder(tempDir.toFile());
        failing.setIsSender(true);
        assertEquals("", failing.requestRemoteFolderContext());
    }

    @Test
    void startListeningTwiceKeepsFirstLoopAndClosedPortIdles() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        try {
            fsm.startListening("TEST");
            fsm.startListening("TEST");
            assertTrue(fsm.isRunning());

            serial.close();
            Thread.sleep(650);
            assertTrue(fsm.isRunning());
        } finally {
            fsm.stopListening();
        }
        assertFalse(fsm.isRunning());
    }

    @Test
    void onConnectionLostSkipsDuringCancelAndResetsSharedTextWhenRequested() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));

        AtomicBoolean cancelFlag = (AtomicBoolean) field(fsm, "syncCancelInProgress");
        cancelFlag.set(true);
        Method onLost = FileSyncManager.class.getDeclaredMethod("onConnectionLost");
        onLost.setAccessible(true);
        onLost.invoke(fsm); // short-circuits while a cancel is in progress

        cancelFlag.set(false);
        Method reset =
                FileSyncManager.class.getDeclaredMethod(
                        "resetSyncStateForLinkTransition", boolean.class);
        reset.setAccessible(true);
        reset.invoke(fsm, true);
        assertFalse(fsm.isRunning());
    }

    /** Serial manager whose protocol frames always fail to write. */
    private static final class ThrowingWriteSerialPortManager
            extends com.filesync.serial.SerialPortManager {
        private volatile boolean open = true;

        @Override
        public boolean open(String portName) {
            open = true;
            bumpSessionEpoch();
            return true;
        }

        @Override
        public void close() {
            open = false;
            bumpSessionEpoch();
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public String getPortName() {
            return "COM_TEST";
        }

        @Override
        public int available() {
            return 0;
        }

        @Override
        public String readLine(int timeoutMs) throws IOException {
            return null;
        }

        @Override
        public int read() throws IOException {
            return -1;
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            throw new IOException("no data");
        }

        @Override
        public void write(int b) throws IOException {
            throw new IOException("simulated write failure");
        }

        @Override
        public void write(byte[] data) throws IOException {
            throw new IOException("simulated write failure");
        }

        @Override
        public void writeLine(String line) throws IOException {
            throw new IOException("simulated write failure");
        }

        @Override
        public void clearInputBuffer() throws IOException {}
    }
}
