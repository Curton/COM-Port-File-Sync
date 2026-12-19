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

    @Test
    void settledNegotiationTakesTheSameEpochOnBothEndsFromTheTwoRequests() throws Exception {
        // Local epoch 3 (kept from an earlier session), peer arrives with epoch 5: both ends
        // compute max(3, 5) + 1 = 6, so the settled role state is versioned identically.
        setField("roleEpoch", 3L);

        service.handleRoleNegotiate(0L, 0L, 5L);

        assertEquals(6L, service.getRoleEpoch());
        assertEquals(
                6L, protocol.sentRoleEpoch, "the ROLE_NEGOTIATE reply carries the settled epoch");
    }

    @Test
    void crossingSettlementRepliesProduceNoDirectionChangeEcho() throws Exception {
        setField("localPriority", 500L);
        setField("localTieBreaker", 200L);

        service.handleRoleNegotiate(400L, 100L, 0L); // peer request settles us: sender, epoch 1
        assertTrue(service.isSender());
        assertEquals(1L, service.getRoleEpoch());
        protocol.roleNegotiateSent = false;
        protocol.directionChangeSent = false;
        eventBus.clearEvents();

        // The peer settled from our request as well and its own ROLE_NEGOTIATE reply (same
        // identity, same epoch) crosses ours in flight. Nothing is owed to a settled peer.
        service.handleRoleNegotiate(400L, 100L, 1L);

        assertFalse(
                protocol.directionChangeSent,
                "the peer's settlement reply must not be answered with a DIRECTION_CHANGE echo");
        assertFalse(protocol.roleNegotiateSent, "no new negotiation frame either");
        assertTrue(service.isSender());
        assertEquals(1L, service.getRoleEpoch());
        assertFalse(eventBus.hasDirectionEvent(true));
    }

    @Test
    void duplicateRequestFromAPeerThatMissedOurReplyStillEchoesTheSettledRole() throws Exception {
        setField("localPriority", 500L);
        setField("localTieBreaker", 200L);
        service.handleRoleNegotiate(400L, 100L, 0L); // settled sender at epoch 1
        protocol.roleNegotiateSent = false;
        protocol.directionChangeSent = false;

        // The peer never saw our settlement reply and retries its request at its old epoch.
        service.handleRoleNegotiate(400L, 100L, 0L);

        assertTrue(protocol.directionChangeSent, "a stranded peer still gets the settled role");
        assertTrue(protocol.lastDirectionChangeValue);
        assertEquals(1L, protocol.lastDirectionChangeEpoch);
        assertFalse(protocol.roleNegotiateSent);
    }

    @Test
    void reconnectedPeerWithAFreshIdentityStillGetsTheSettledRoleEcho() throws Exception {
        setField("localPriority", 500L);
        setField("localTieBreaker", 200L);
        service.handleRoleNegotiate(400L, 100L, 0L); // settled sender at epoch 1
        protocol.directionChangeSent = false;

        // The peer reconnected: resetForReconnect keeps the epoch but refreshes priority and
        // tie-breaker, so its new request must not be mistaken for its old settlement reply.
        service.handleRoleNegotiate(4001L, 777L, 1L);

        assertTrue(protocol.directionChangeSent, "a reset peer must still be able to recover");
        assertTrue(protocol.lastDirectionChangeValue);
        assertEquals(1L, protocol.lastDirectionChangeEpoch);
    }

    @Test
    void localRoleChangesForgetTheSettledPeerIdentity() throws Exception {
        setField("localPriority", 500L);
        setField("localTieBreaker", 200L);
        service.handleRoleNegotiate(400L, 100L, 0L); // settled sender at epoch 1

        // A manual switch bumps the epoch, so an identical old-identity request cannot match.
        service.setSender(false);
        protocol.directionChangeSent = false;
        service.handleRoleNegotiate(400L, 100L, 1L);
        assertTrue(protocol.directionChangeSent, "echo path stays available after a manual switch");

        // Reset back and negotiate again, then adopt a remote announcement: the adopted role is
        // not a settlement, so the identity from the old exchange must not suppress the echo.
        service.resetForReconnect();
        setField("localPriority", 500L); // resetForReconnect refreshes both; pin them again
        setField("localTieBreaker", 200L);
        service.handleRoleNegotiate(600L, 100L, 0L); // local 500/200 loses: receiver at epoch 3
        assertFalse(service.isSender());
        assertEquals(3L, service.getRoleEpoch());
        service.handleDirectionChange(false, 6L); // peer says it is receiver: we become sender
        assertTrue(service.isSender());
        protocol.directionChangeSent = false;
        service.handleRoleNegotiate(600L, 100L, 6L);
        assertTrue(protocol.directionChangeSent, "identity is forgotten on direction adoption");
        assertEquals(6L, protocol.lastDirectionChangeEpoch);
    }

    @Test
    void twoEndsCrossingNegotiateFinishWithNoDirectionChangeTail() throws Exception {
        StubProtocol protocolA = new StubProtocol();
        StubProtocol protocolB = new StubProtocol();
        RecordingEventBus busA = new RecordingEventBus();
        RecordingEventBus busB = new RecordingEventBus();
        AtomicBoolean senderA = new AtomicBoolean(true);
        AtomicBoolean senderB = new AtomicBoolean(false);
        AtomicBoolean negotiatedA = new AtomicBoolean(false);
        AtomicBoolean negotiatedB = new AtomicBoolean(false);
        RoleNegotiationService a =
                new RoleNegotiationService(protocolA, busA, senderA, negotiatedA, () -> true);
        RoleNegotiationService b =
                new RoleNegotiationService(protocolB, busB, senderB, negotiatedB, () -> true);
        setField(a, "localPriority", 500L);
        setField(a, "localTieBreaker", 200L);
        setField(b, "localPriority", 400L);
        setField(b, "localTieBreaker", 100L);

        // Round one: both sides send their epoch-0 request and receive the other's.
        a.handleRoleNegotiate(400L, 100L, 0L);
        b.handleRoleNegotiate(500L, 200L, 0L);
        assertTrue(a.isRoleNegotiated() && b.isRoleNegotiated());
        assertTrue(a.isSender());
        assertFalse(b.isSender());
        assertEquals(1L, a.getRoleEpoch());
        assertEquals(a.getRoleEpoch(), b.getRoleEpoch());
        assertEquals(1L, protocolA.sentRoleEpoch);
        assertEquals(1L, protocolB.sentRoleEpoch);

        // Round two: each settlement reply (carrying its sender's own identity) arrives at the
        // other end. Neither side may add a DIRECTION_CHANGE leg to the handshake.
        a.handleRoleNegotiate(
                protocolB.getSentPriority(),
                protocolB.getSentTieBreaker(),
                protocolB.sentRoleEpoch);
        b.handleRoleNegotiate(
                protocolA.getSentPriority(),
                protocolA.getSentTieBreaker(),
                protocolA.sentRoleEpoch);

        assertFalse(protocolA.directionChangeSent, "sender side must not echo");
        assertFalse(protocolB.directionChangeSent, "receiver side must not echo");
        assertTrue(a.isSender());
        assertFalse(b.isSender());
        assertEquals(1L, a.getRoleEpoch());
        assertEquals(1L, b.getRoleEpoch());
    }

    @Test
    void settlementReplyIsSentBeforeTheSideReportsNegotiated() {
        AtomicBoolean negotiatedDuringSend = new AtomicBoolean(true);
        protocol.onSendRoleNegotiate = () -> negotiatedDuringSend.set(roleNegotiated.get());

        service.handleRoleNegotiate(1000L);

        assertFalse(
                negotiatedDuringSend.get(),
                "the reply frame must be on the wire before isRoleNegotiated flips to true");
        assertTrue(service.isRoleNegotiated());
        assertTrue(protocol.roleNegotiateSent);
    }

    @Test
    void staleDirectionChangeEchoDoesNotRevertAManualSwitch() throws IOException {
        // Fresh session: negotiation settles this side as sender at epoch 1. The peer echoes the
        // settled role back as a reply to the ROLE_NEGOTIATE that was still in flight.
        service.handleRoleNegotiate(0L, 0L, 0L);
        assertTrue(service.isSender());
        long settledEpoch = service.getRoleEpoch();
        assertEquals(1L, settledEpoch);

        // The user flips the direction right away: the new role state takes epoch 2.
        service.setSender(false);
        protocol.directionChangeSent = false;
        service.notifyDirectionChange();
        assertFalse(protocol.lastDirectionChangeValue);
        long switchedEpoch = protocol.lastDirectionChangeEpoch;
        assertTrue(switchedEpoch > settledEpoch, "a manual switch announces a newer epoch");

        eventBus.clearEvents();
        // The late handshake echo still says "the peer is receiver" (which used to flip us back
        // to sender), but it was produced for the superseded epoch 1.
        service.handleDirectionChange(false, settledEpoch);

        assertFalse(service.isSender(), "a stale echo must not revert the manual switch");
        assertEquals(switchedEpoch, service.getRoleEpoch());
        assertFalse(eventBus.hasDirectionEvent(true), "no role change event for a stale frame");
        assertTrue(
                eventBus.getEvents().stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent log
                                                && log.getMessage()
                                                        .contains("Ignoring stale direction")),
                "the stale frame should be logged as ignored");
    }

    @Test
    void directionChangeAtANewerEpochIsAdoptedAndSetsTheSharedEpoch() throws IOException {
        service.handleRoleNegotiate(0L, 0L, 0L); // sender at epoch 1
        assertTrue(service.isSender());
        eventBus.clearEvents();

        service.handleDirectionChange(false, 5L); // peer switched to receiver at epoch 5

        assertTrue(service.isSender());
        assertEquals(5L, service.getRoleEpoch());
        assertFalse(eventBus.hasDirectionEvent(true), "unchanged role is not re-announced");

        protocol.directionChangeSent = false;
        service.notifyDirectionChange();
        assertEquals(5L, protocol.lastDirectionChangeEpoch);
    }

    @Test
    void unversionedDirectionChangeIsStillAcceptedAndTakesAFreshEpoch() {
        service.handleRoleNegotiate(0L, 0L, 0L); // sender at epoch 1
        assertEquals(1L, service.getRoleEpoch());

        service.handleDirectionChange(false); // legacy frame, no epoch

        assertTrue(service.isSender());
        assertEquals(2L, service.getRoleEpoch(), "an unversioned frame advances the local epoch");

        // A later versioned announcement at the old epoch is now stale.
        service.handleDirectionChange(false, 1L);
        assertTrue(service.isSender());
        assertEquals(2L, service.getRoleEpoch());
    }

    @Test
    void localRoleOriginsBumpTheEpoch() {
        assertEquals(0L, service.getRoleEpoch());
        service.setSender(false);
        assertEquals(1L, service.getRoleEpoch());
        service.setSender(true);
        assertEquals(2L, service.getRoleEpoch());

        roleNegotiated.set(false);
        assertTrue(service.confirmCurrentRoleIfNeeded(false));
        assertEquals(3L, service.getRoleEpoch());
        assertFalse(service.confirmCurrentRoleIfNeeded(true));
        assertEquals(3L, service.getRoleEpoch(), "no bump when the role is already settled");
    }

    @Test
    void resetForReconnectKeepsTheEpochSoAFreshSettlementStaysAboveIt() throws IOException {
        service.handleRoleNegotiate(0L, 0L, 0L); // epoch 1
        service.setSender(false); // epoch 2

        service.resetForReconnect();

        assertEquals(2L, service.getRoleEpoch(), "the epoch survives a reconnect");
        service.handleRoleNegotiate(0L, 0L, 0L);
        assertEquals(3L, service.getRoleEpoch());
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
        setField(service, name, value);
    }

    private static void setField(RoleNegotiationService target, String name, long value)
            throws Exception {
        java.lang.reflect.Field f = RoleNegotiationService.class.getDeclaredField(name);
        f.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicLong) f.get(target)).set(value);
    }

    private static class StubProtocol extends SyncProtocol {
        boolean roleNegotiateSent = false;
        boolean directionChangeSent = false;
        boolean lastDirectionChangeValue = false;
        long lastDirectionChangeEpoch = Long.MIN_VALUE;
        long sentRoleEpoch = Long.MIN_VALUE;
        boolean shouldThrowIOException = false;
        Runnable onSendRoleNegotiate;
        private long sentPriority;
        private long sentTieBreaker;

        StubProtocol() {
            super(new StubSerialPortManager());
        }

        @Override
        public void sendRoleNegotiate(long priority, long tieBreaker, long roleEpoch)
                throws IOException {
            if (onSendRoleNegotiate != null) {
                onSendRoleNegotiate.run();
            }
            if (shouldThrowIOException) {
                throw new IOException("Simulated IO error");
            }
            roleNegotiateSent = true;
            sentPriority = priority;
            sentTieBreaker = tieBreaker;
            sentRoleEpoch = roleEpoch;
        }

        @Override
        public void sendDirectionChange(boolean isSender, long roleEpoch) throws IOException {
            if (shouldThrowIOException) {
                throw new IOException("Simulated IO error");
            }
            directionChangeSent = true;
            lastDirectionChangeValue = isSender;
            lastDirectionChangeEpoch = roleEpoch;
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
