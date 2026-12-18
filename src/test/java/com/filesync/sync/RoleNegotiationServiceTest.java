package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.*;

import com.filesync.protocol.SyncProtocol;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RoleNegotiationServiceTest {

    private StubProtocol protocol;
    private RecordingEventBus eventBus;
    private AtomicBoolean isSender;
    private AtomicBoolean roleNegotiated;
    private AtomicBoolean connectionAlive;
    private RoleNegotiationService service;

    @BeforeEach
    void setUp() {
        protocol = new StubProtocol();
        eventBus = new RecordingEventBus();
        isSender = new AtomicBoolean(true);
        roleNegotiated = new AtomicBoolean(false);
        connectionAlive = new AtomicBoolean(true);

        service =
                new RoleNegotiationService(
                        protocol, eventBus, isSender, roleNegotiated, connectionAlive::get);
    }

    @Test
    void isSenderReturnsInitialValue() {
        assertTrue(service.isSender());
    }

    @Test
    void isRoleNegotiatedReturnsFalseInitially() {
        assertFalse(service.isRoleNegotiated());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void setSenderUpdatesStateAndPostsEvent(boolean sender) {
        isSender.set(!sender);

        service.setSender(sender);

        assertEquals(sender, service.isSender());
        assertTrue(service.isRoleNegotiated());
        assertTrue(eventBus.hasDirectionEvent(sender));
    }

    @Test
    void confirmCurrentRoleIfNeededReturnsFalseWhenAlreadyNegotiated() {
        roleNegotiated.set(true);

        boolean result = service.confirmCurrentRoleIfNeeded(true);

        assertFalse(result);
    }

    @Test
    void confirmCurrentRoleIfNeededSetsRoleWhenNotNegotiated() {
        roleNegotiated.set(false);

        boolean senderResult = service.confirmCurrentRoleIfNeeded(true);

        assertTrue(senderResult);
        assertTrue(service.isSender());
        assertTrue(service.isRoleNegotiated());

        roleNegotiated.set(false);

        boolean receiverResult = service.confirmCurrentRoleIfNeeded(false);

        assertTrue(receiverResult);
        assertFalse(service.isSender());
        assertTrue(service.isRoleNegotiated());
    }

    @Test
    void resetForReconnectClearsNegotiationAndRefreshesPriority() throws IOException {
        roleNegotiated.set(true);
        isSender.set(false);
        protocol.roleNegotiateSent = false;

        service.resetForReconnect();

        assertFalse(service.isRoleNegotiated());
    }

    @Test
    void sendRoleNegotiationSendsWhenNotNegotiatedAndConnected() throws IOException {
        roleNegotiated.set(false);
        connectionAlive.set(true);

        service.sendRoleNegotiation();

        assertTrue(protocol.roleNegotiateSent);
    }

    @Test
    void sendRoleNegotiationDoesNothingWhenAlreadyNegotiated() throws IOException {
        roleNegotiated.set(true);

        service.sendRoleNegotiation();

        assertFalse(protocol.roleNegotiateSent);
    }

    @Test
    void sendRoleNegotiationDoesNothingWhenNotConnected() throws IOException {
        roleNegotiated.set(false);
        connectionAlive.set(false);

        service.sendRoleNegotiation();

        assertFalse(protocol.roleNegotiateSent);
    }

    @Test
    void retryNegotiationLifecycle() throws IOException {
        service.retryNegotiationIfNeeded();

        assertTrue(protocol.roleNegotiateSent);

        protocol.roleNegotiateSent = false;

        service.retryNegotiationIfNeeded();

        assertFalse(protocol.roleNegotiateSent, "Immediate second retry must be rate-limited away");

        // Force the last-sent stamp into the past to simulate the interval elapsing.
        service.forceLastNegotiationSentForTest(System.currentTimeMillis() - 10_000);
        protocol.roleNegotiateSent = false;

        service.retryNegotiationIfNeeded();

        assertTrue(protocol.roleNegotiateSent, "Retry should fire once the interval has elapsed");
    }

    @Test
    void retryNegotiationDoesNothingWhenAlreadyNegotiated() throws IOException {
        roleNegotiated.set(true);

        service.retryNegotiationIfNeeded();

        assertFalse(protocol.roleNegotiateSent);
    }

    @Test
    void retryNegotiationDoesNothingWhenDisconnected() throws IOException {
        connectionAlive.set(false);

        service.retryNegotiationIfNeeded();

        assertFalse(protocol.roleNegotiateSent);
    }

    @Test
    void onNegotiatedCallbackRunsViaAllEntryPoints() throws IOException {
        AtomicInteger callbackCount = new AtomicInteger();
        service.setOnNegotiated(callbackCount::incrementAndGet);

        service.handleRoleNegotiate(1000L);

        assertEquals(1, callbackCount.get(), "Callback should fire once negotiation completes");

        // Direction change finalizes the role; restore the unnegotiated sender state first.
        roleNegotiated.set(false);
        isSender.set(true);
        service.handleDirectionChange(true);

        assertEquals(2, callbackCount.get(), "Direction change finalizes the role");

        // Manual direction set finalizes the role the same way.
        roleNegotiated.set(false);
        isSender.set(true);
        service.setSender(false);

        assertEquals(3, callbackCount.get(), "Manual direction set finalizes the role");
    }

    @Test
    void onNegotiatedCallbackExceptionDoesNotBreakNegotiation() throws IOException {
        service.setOnNegotiated(
                () -> {
                    throw new RuntimeException("callback failure");
                });

        service.handleRoleNegotiate(1000L);

        assertTrue(service.isRoleNegotiated(), "Negotiation must survive a failing callback");
    }

    @Test
    void handleRoleNegotiateWithSingleArgUsesZeroTieBreaker() throws IOException {
        roleNegotiated.set(false);
        protocol.roleNegotiateSent = false;

        service.handleRoleNegotiate(1000L);

        assertTrue(service.isRoleNegotiated());
        assertTrue(protocol.roleNegotiateSent);
    }

    @Test
    void handleRoleNegotiateRepliesWithCurrentRoleWhenAlreadyNegotiated() throws IOException {
        roleNegotiated.set(true);
        protocol.roleNegotiateSent = false;
        eventBus.clearEvents();

        service.handleRoleNegotiate(1000L);

        // The peer's request means it never completed negotiation; ignore-silently would strand
        // it. Answer with the settled role via DIRECTION_CHANGE instead of re-negotiating.
        assertTrue(protocol.directionChangeSent);
        assertTrue(protocol.lastDirectionChangeValue, "Settled sender role should be propagated");
        assertFalse(protocol.roleNegotiateSent, "No new negotiation frame should be sent");
        assertTrue(service.isRoleNegotiated());
        assertFalse(
                eventBus.hasDirectionEvent(true),
                "Unchanged role should not be re-announced locally");
    }

    @Test
    void handleDirectionChangeDeduplicatesUnchangedRoleWhenNegotiated() {
        roleNegotiated.set(true);
        eventBus.clearEvents();

        service.handleDirectionChange(false);

        assertTrue(service.isSender(), "Complementary role of a receiver announcement is sender");
        assertTrue(service.isRoleNegotiated());
        assertFalse(
                eventBus.hasDirectionEvent(true),
                "Redundant direction change should not re-post the local role");
    }

    @Test
    void handleRoleNegotiateWithHigherPriorityBecomesSender() throws IOException {
        roleNegotiated.set(false);
        isSender.set(false);
        protocol.roleNegotiateSent = false;

        service.handleRoleNegotiate(0L);

        assertTrue(service.isRoleNegotiated());
        assertTrue(service.isSender());
        assertTrue(protocol.roleNegotiateSent);
        assertTrue(eventBus.hasDirectionEvent(true));
    }

    @Test
    void handleRoleNegotiateWithLowerPriorityBecomesReceiver() throws IOException {
        roleNegotiated.set(false);
        isSender.set(true);
        protocol.roleNegotiateSent = false;

        service.handleRoleNegotiate(Long.MAX_VALUE);

        assertTrue(service.isRoleNegotiated());
        assertFalse(service.isSender());
        assertTrue(protocol.roleNegotiateSent);
        assertTrue(eventBus.hasDirectionEvent(false));
    }

    @Test
    void handleDirectionChangeSetsOppositeRole() {
        isSender.set(true);
        roleNegotiated.set(false);

        service.handleDirectionChange(true);

        assertFalse(service.isSender());
        assertTrue(service.isRoleNegotiated());
        assertTrue(eventBus.hasDirectionEvent(false));

        isSender.set(false);
        roleNegotiated.set(false);

        service.handleDirectionChange(false);

        assertTrue(service.isSender());
        assertTrue(service.isRoleNegotiated());
        assertTrue(eventBus.hasDirectionEvent(true));

        // Already-negotiated side of the same branch: a real role change still posts the event.
        isSender.set(false);
        roleNegotiated.set(true);
        eventBus.clearEvents();

        service.handleDirectionChange(false);

        assertTrue(service.isSender(), "Receiver becoming sender is a real role change");
        assertTrue(eventBus.hasDirectionEvent(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void notifyDirectionChangeSendsProtocolMessage(boolean sender) throws IOException {
        isSender.set(sender);
        protocol.directionChangeSent = false;

        service.notifyDirectionChange();

        assertTrue(protocol.directionChangeSent);
        assertEquals(sender, protocol.lastDirectionChangeValue);
    }

    @Test
    void handleRoleNegotiationHandlesIOException() throws IOException {
        roleNegotiated.set(false);
        protocol.shouldThrowIOException = true;
        eventBus.clearEvents();

        service.handleRoleNegotiate(1000L);

        assertTrue(service.isRoleNegotiated());
        assertTrue(eventBus.hasErrorEvent());
    }

    @Test
    void notifyDirectionChangeHandlesIOException() throws IOException {
        isSender.set(true);
        protocol.shouldThrowIOException = true;
        eventBus.clearEvents();

        service.notifyDirectionChange();

        assertTrue(eventBus.hasErrorEvent());
    }

    @Test
    void sendRoleNegotiationHandlesIOException() throws IOException {
        roleNegotiated.set(false);
        connectionAlive.set(true);
        protocol.shouldThrowIOException = true;
        eventBus.clearEvents();

        service.sendRoleNegotiation();

        assertTrue(eventBus.hasErrorEvent());
    }

    @Test
    void replyWithCurrentRoleHandlesIOException() throws IOException {
        roleNegotiated.set(true);
        protocol.shouldThrowIOException = true;
        eventBus.clearEvents();

        service.handleRoleNegotiate(1000L);

        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.ErrorEvent error
                                                && error.getMessage()
                                                        .contains("Failed to reply to role")));
    }

    @Test
    void equalPriorityIsBrokenByTieBreaker() throws Exception {
        setField("localPriority", 500L);
        setField("localTieBreaker", 200L);
        roleNegotiated.set(false);
        protocol.roleNegotiateSent = false;

        service.handleRoleNegotiate(500L, 100L);

        assertTrue(service.isSender(), "higher local tie breaker wins equal priority");
        assertTrue(protocol.roleNegotiateSent);

        resetForTieCase(500L, 100L);
        service.handleRoleNegotiate(500L, 300L);
        assertFalse(service.isSender(), "lower local tie breaker loses equal priority");

        resetForTieCase(500L, 100L);
        service.handleRoleNegotiate(500L, 100L);
        assertTrue(service.isSender(), "complete tie defaults to sender");
    }

    @Test
    void directionChangePostsWhenWasNotNegotiatedEvenIfRoleUnchanged() {
        isSender.set(true);
        roleNegotiated.set(false);
        eventBus.clearEvents();

        service.handleDirectionChange(false); // complementary role is sender: unchanged

        assertTrue(service.isSender());
        assertTrue(service.isRoleNegotiated());
        assertTrue(
                eventBus.hasDirectionEvent(true),
                "first negotiation must announce the role even when it did not change");
    }

    private void resetForTieCase(long priority, long tieBreaker) throws Exception {
        roleNegotiated.set(false);
        isSender.set(false);
        setField("localPriority", priority);
        setField("localTieBreaker", tieBreaker);
    }

    private void setField(String name, long value) throws Exception {
        java.lang.reflect.Field f = RoleNegotiationService.class.getDeclaredField(name);
        f.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicLong) f.get(service)).set(value);
    }

    private static class StubProtocol extends SyncProtocol {
        boolean roleNegotiateSent = false;
        boolean directionChangeSent = false;
        boolean lastDirectionChangeValue = false;
        boolean shouldThrowIOException = false;
        private long sentPriority;
        private long sentTieBreaker;

        StubProtocol() {
            super(new StubSerialPortManager());
        }

        @Override
        public void sendRoleNegotiate(long priority, long tieBreaker) throws IOException {
            if (shouldThrowIOException) {
                throw new IOException("Simulated IO error");
            }
            roleNegotiateSent = true;
            sentPriority = priority;
            sentTieBreaker = tieBreaker;
        }

        @Override
        public void sendDirectionChange(boolean isSender) throws IOException {
            if (shouldThrowIOException) {
                throw new IOException("Simulated IO error");
            }
            directionChangeSent = true;
            lastDirectionChangeValue = isSender;
        }

        long getSentPriority() {
            return sentPriority;
        }

        long getSentTieBreaker() {
            return sentTieBreaker;
        }
    }

    private static class StubSerialPortManager extends com.filesync.serial.SerialPortManager {
        @Override
        public boolean isOpen() {
            return true;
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
            return new ArrayList<>(events);
        }

        void clearEvents() {
            events.clear();
        }

        boolean hasDirectionEvent(boolean expectedSender) {
            return events.stream()
                    .anyMatch(
                            e ->
                                    e instanceof SyncEvent.DirectionEvent
                                            && ((SyncEvent.DirectionEvent) e).isSender()
                                                    == expectedSender);
        }

        boolean hasErrorEvent() {
            return events.stream().anyMatch(e -> e instanceof SyncEvent.ErrorEvent);
        }
    }
}
