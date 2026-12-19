package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.filesync.protocol.SyncProtocol;
import com.filesync.serial.SerialPortManager;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConnectionServiceTest {

    private StubProtocol protocol;
    private RecordingEventBus eventBus;
    private AtomicBoolean running;
    private AtomicBoolean connectionAlive;
    private ConnectionService service;
    private boolean connectionLostCalled;
    private boolean reconnectCalled;

    @BeforeEach
    void setUp() {
        protocol = new StubProtocol();
        eventBus = new RecordingEventBus();
        running = new AtomicBoolean(true);
        connectionAlive = new AtomicBoolean(false);
        connectionLostCalled = false;
        reconnectCalled = false;

        service =
                new ConnectionService(
                        new StubSerialPortManager(),
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        () -> false,
                        () -> false,
                        () -> connectionLostCalled = true,
                        () -> reconnectCalled = true);
    }

    @Test
    void handleHeartbeatMarksAlive() {
        assertFalse(service.isConnectionAlive());

        service.handleHeartbeat();

        assertTrue(service.isConnectionAlive());
        assertTrue(reconnectCalled);
        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(e -> e instanceof SyncEvent.ConnectionEvent));
        assertTrue(eventBus.getEvents().stream().anyMatch(e -> e instanceof SyncEvent.LogEvent));
    }

    @Test
    void handleHeartbeatAckMarksAlive() {
        assertFalse(service.isConnectionAlive());

        service.handleHeartbeatAck();

        assertTrue(service.isConnectionAlive());
        assertTrue(reconnectCalled);
    }

    @Test
    void handleHeartbeatDoesNotRepostIfAlreadyAlive() {
        service.handleHeartbeat();
        reconnectCalled = false;
        eventBus.clear();

        service.handleHeartbeat();

        assertFalse(reconnectCalled);
        assertTrue(
                eventBus.getEvents().stream()
                        .noneMatch(e -> e instanceof SyncEvent.ConnectionEvent));
    }

    @Test
    void recordMessageActivityUpdatesTimestamp() {
        service.recordMessageActivity();
    }

    @Test
    void reportCommunicationFailureMarksLost() {
        connectionAlive.set(true);

        service.reportCommunicationFailure("test failure");

        assertFalse(service.isConnectionAlive());
        assertTrue(connectionLostCalled);
        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(e -> e instanceof SyncEvent.ConnectionEvent));
        assertTrue(eventBus.getEvents().stream().anyMatch(e -> e instanceof SyncEvent.LogEvent));
    }

    @Test
    void reportCommunicationFailureDoesNotRepostIfAlreadyLost() {
        connectionAlive.set(false);

        service.reportCommunicationFailure("test failure");

        assertFalse(connectionLostCalled);
    }

    @Test
    void stopCancelsHeartbeatAndSetsNotAlive() {
        connectionAlive.set(true);

        service.stop();

        assertFalse(service.isConnectionAlive());
    }

    @Test
    void waitForConnectionTimesOut() {
        boolean result = service.waitForConnection(100);
        assertFalse(result);
    }

    @Test
    void waitForConnectionReturnsTrueWhenAlive() {
        connectionAlive.set(true);
        assertTrue(service.waitForConnection(100));
    }

    // ---- heartbeat scheduling and tick branches ----

    @Test
    void startWithoutExecutorAndStopAreSafe() {
        service.start(); // no executor configured: nothing is scheduled
        assertFalse(service.isConnectionAlive());
        service.stop();
        assertFalse(service.isConnectionAlive());
    }

    @Test
    void startSchedulesHeartbeatAndStopCancelsIt() {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        @SuppressWarnings("unchecked")
        ScheduledFuture<Object> future = mock(ScheduledFuture.class);
        when(executor.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> future);
        service.setExecutor(executor);

        service.start();
        service.stop();

        verify(executor)
                .scheduleAtFixedRate(
                        any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        verify(future).cancel(true);
    }

    @Test
    void heartbeatTickDoesNothingWhenNotRunningOrPortClosedOrTransferBusy() throws Exception {
        AtomicReference<Runnable> tick = captureHeartbeatTick(service, new StubSerialPortManager());
        running.set(false);
        tick.get().run();
        assertEquals(0, protocol.heartbeatCalls, "not running: no heartbeat sent");

        StubSerialPortManager closedPort = new StubSerialPortManager();
        closedPort.open = false;
        ConnectionService closedService =
                new ConnectionService(
                        closedPort,
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        () -> false,
                        () -> false,
                        () -> connectionLostCalled = true,
                        () -> reconnectCalled = true);
        running.set(true);
        AtomicReference<Runnable> closedTick = captureHeartbeatTick(closedService, closedPort);
        closedTick.get().run();
        assertEquals(0, protocol.heartbeatCalls, "closed port: no heartbeat sent");

        AtomicBoolean busy = new AtomicBoolean(true);
        StubSerialPortManager openPort = new StubSerialPortManager();
        ConnectionService busyService =
                new ConnectionService(
                        openPort,
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        () -> false,
                        busy::get,
                        () -> connectionLostCalled = true,
                        () -> reconnectCalled = true);
        AtomicReference<Runnable> busyTick = captureHeartbeatTick(busyService, openPort);
        busyTick.get().run();
        assertEquals(0, protocol.heartbeatCalls, "transfer busy: tick only refreshes receive time");
        long refreshed = (Long) field(busyService, "lastHeartbeatReceived", AtomicLong.class).get();
        assertTrue(refreshed > 0, "transfer activity counts as a heartbeat");
    }

    @Test
    void heartbeatTickDeclaresConnectionLostAfterTimeout() throws Exception {
        StubSerialPortManager port = new StubSerialPortManager();
        AtomicReference<Runnable> tick = captureHeartbeatTick(service, port);
        connectionAlive.set(true);
        field(service, "lastHeartbeatReceived", AtomicLong.class)
                .set(System.currentTimeMillis() - 60_000L);

        tick.get().run();

        assertFalse(connectionAlive.get(), "no heartbeat response past the timeout loses the link");
        assertTrue(connectionLostCalled);
        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent log
                                                && log.getMessage()
                                                        .contains("no heartbeat response")),
                "the loss reason must be logged");
        assertEquals(1, protocol.heartbeatCalls, "the tick still sends the periodic heartbeat");
    }

    @Test
    void heartbeatTickMarksLostWhenHeartbeatSendFails() throws Exception {
        protocol.throwOnHeartbeat = true;
        StubSerialPortManager port = new StubSerialPortManager();
        AtomicReference<Runnable> tick = captureHeartbeatTick(service, port);
        connectionAlive.set(true);
        field(service, "lastHeartbeatReceived", AtomicLong.class).set(System.currentTimeMillis());

        tick.get().run();

        assertFalse(connectionAlive.get());
        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent log
                                                && log.getMessage()
                                                        .contains("heartbeat send failed")));
    }

    @Test
    void heartbeatTickSkipsSendingAndHookWhileSyncingAndRunsHookOtherwise() throws Exception {
        StubSerialPortManager port = new StubSerialPortManager();
        AtomicBoolean syncing = new AtomicBoolean(true);
        AtomicBoolean hookCalled = new AtomicBoolean(false);
        ConnectionService syncingService =
                new ConnectionService(
                        port,
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        syncing::get,
                        () -> false,
                        () -> connectionLostCalled = true,
                        () -> reconnectCalled = true,
                        () -> hookCalled.set(true));
        AtomicReference<Runnable> tick = captureHeartbeatTick(syncingService, port);
        connectionAlive.set(true);
        field(syncingService, "lastHeartbeatReceived", AtomicLong.class)
                .set(System.currentTimeMillis() - 60_000L);

        tick.get().run();

        assertTrue(connectionAlive.get(), "syncing suppresses the timeout check");
        assertEquals(0, protocol.heartbeatCalls, "syncing suppresses heartbeat sends");
        assertFalse(hookCalled.get(), "syncing suppresses the periodic hook");

        syncing.set(false);
        tick.get().run();
        assertEquals(1, protocol.heartbeatCalls);
        assertTrue(hookCalled.get(), "hook runs on an idle tick");
    }

    @Test
    void periodicHookFailureIsSwallowed() throws Exception {
        StubSerialPortManager port = new StubSerialPortManager();
        ConnectionService throwingService =
                new ConnectionService(
                        port,
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        () -> false,
                        () -> false,
                        () -> connectionLostCalled = true,
                        () -> reconnectCalled = true,
                        () -> {
                            throw new RuntimeException("hook exploded");
                        });
        AtomicReference<Runnable> tick = captureHeartbeatTick(throwingService, port);

        tick.get().run(); // must not propagate

        assertEquals(1, protocol.heartbeatCalls);
    }

    @Test
    void waitForConnectionReturnsFalseWhenInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(service.waitForConnection(60_000L));
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag is restored");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void waitForConnectionReturnsTrueWhenConnectedAndLostDuringPollSleep() throws Exception {
        AtomicReference<Boolean> result = new AtomicReference<>();
        Thread waiter =
                new Thread(
                        () -> result.set(service.waitForConnection(60_000L)), "wait-race-test");
        waiter.start();
        Thread.sleep(150); // let the waiter enter its 500 ms poll sleep
        service.handleHeartbeat(); // peer connects, sync runs and completes
        service.reportCommunicationFailure("peer hung up"); // peer disconnects
        running.set(false);
        waiter.join(5_000L);

        assertFalse(waiter.isAlive());
        assertEquals(Boolean.TRUE, result.get());
    }

    @Test
    void waitForConnectionReturnsFalseWhenStoppedBeforeConnecting() {
        running.set(false);
        assertFalse(service.waitForConnection(100L));
    }

    @Test
    void waitForConnectionRetriesFailedHeartbeatQuietly() throws Exception {
        protocol.throwOnHeartbeat = true;
        long start = System.currentTimeMillis();

        boolean result = service.waitForConnection(600L);

        assertFalse(result);
        assertTrue(protocol.heartbeatCalls >= 2, "a failed heartbeat is retried on the next loop");
        assertTrue(System.currentTimeMillis() - start >= 500L);
    }

    @Test
    void nullCallbacksAreTolerated() {
        ConnectionService nullCallbacks =
                new ConnectionService(
                        new StubSerialPortManager(),
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        () -> false,
                        () -> false,
                        null,
                        null);

        nullCallbacks.handleHeartbeat(); // null onReconnect
        assertTrue(nullCallbacks.isConnectionAlive());

        nullCallbacks.reportCommunicationFailure("lost"); // null onConnectionLost
        assertFalse(nullCallbacks.isConnectionAlive());
    }

    private AtomicReference<Runnable> captureHeartbeatTick(
            ConnectionService target, SerialPortManager port) {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        @SuppressWarnings("unchecked")
        ScheduledFuture<Object> future = mock(ScheduledFuture.class);
        AtomicReference<Runnable> captured = new AtomicReference<>();
        when(executor.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any()))
                .thenAnswer(
                        invocation -> {
                            captured.set(invocation.getArgument(0));
                            return future;
                        });
        target.setExecutor(executor);
        target.start();
        return captured;
    }

    private static <T> T field(Object target, String name, Class<T> type) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return type.cast(f.get(target));
    }

    private static class StubProtocol extends SyncProtocol {
        boolean heartbeatAckSent = false;
        boolean throwOnHeartbeat = false;
        int heartbeatCalls = 0;

        StubProtocol() {
            super(new StubSerialPortManager());
        }

        @Override
        public void sendHeartbeatAck() {
            heartbeatAckSent = true;
        }

        @Override
        public void sendHeartbeat() throws IOException {
            heartbeatCalls++;
            if (throwOnHeartbeat) {
                throw new IOException("write failed");
            }
        }
    }

    private static class StubSerialPortManager extends SerialPortManager {
        boolean open = true;

        @Override
        public boolean isOpen() {
            return open;
        }
    }

    private static class RecordingEventBus implements SyncEventBus {
        private final List<SyncEvent> events = new ArrayList<>();

        @Override
        public void post(SyncEvent event) {
            events.add(event);
        }

        @Override
        public void register(SyncEventListener listener) {}

        @Override
        public void unregister(SyncEventListener listener) {}

        List<SyncEvent> getEvents() {
            return events;
        }

        void clear() {
            events.clear();
        }
    }
}
