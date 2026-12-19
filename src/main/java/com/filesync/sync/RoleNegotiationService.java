package com.filesync.sync;

import com.filesync.protocol.SyncProtocol;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Handles sender/receiver role negotiation and propagation.
 *
 * <p>Role state is versioned with a session-wide logical epoch so that announcements can be
 * ordered on the wire. Both ends start at epoch 0; a settled negotiation takes {@code max(local,
 * remote) + 1} from the two ROLE_NEGOTIATE frames, and every side that originates a role change
 * (manual switch, forced role, confirmation) bumps the epoch before announcing it. Each
 * DIRECTION_CHANGE carries the epoch of the role state it describes, and a receiver drops one
 * whose epoch is older than the state it already holds. Without this, the DIRECTION_CHANGE echo a
 * settled peer sends in reply to a ROLE_NEGOTIATE that was still in flight (or a duplicate
 * request) could arrive after the user flipped the direction and silently revert the newer role.
 */
public class RoleNegotiationService {

    /** Minimum spacing between role-negotiation retries while a session stays un-negotiated. */
    private static final long NEGOTIATION_RETRY_INTERVAL_MS = 3000;

    /**
     * Epoch marker for a frame that carries no role version (frames from older peers, hand-fed
     * test frames, and the link-lab role-forcing tamper rule). Such an announcement is accepted
     * unconditionally and advances the local epoch, so a later versioned announcement can still
     * supersede it.
     */
    public static final long UNVERSIONED_EPOCH = -1L;

    private final SyncProtocol protocol;
    private final SyncEventBus eventBus;
    private final AtomicBoolean isSender;
    private final AtomicBoolean roleNegotiated;
    private final AtomicLong localPriority;
    private final AtomicLong localTieBreaker;
    private final AtomicLong lastNegotiationSent = new AtomicLong(0);

    /** Version of the role state currently in force; see the class comment. */
    private final AtomicLong roleEpoch = new AtomicLong(0);

    private final Random random;
    private final BooleanSupplier connectionAliveSupplier;

    /** Runs on whatever thread completes negotiation; used to flush queued shared text. */
    private volatile Runnable onNegotiated;

    public RoleNegotiationService(
            SyncProtocol protocol,
            SyncEventBus eventBus,
            AtomicBoolean isSender,
            AtomicBoolean roleNegotiated,
            BooleanSupplier connectionAliveSupplier) {
        this.protocol = protocol;
        this.eventBus = eventBus;
        this.isSender = isSender;
        this.roleNegotiated = roleNegotiated;
        this.connectionAliveSupplier = connectionAliveSupplier;
        this.random = new Random();
        this.localPriority = new AtomicLong();
        this.localTieBreaker = new AtomicLong();
        refreshPriority();
        refreshTieBreaker();
    }

    /** Registers a callback invoked once each time this side completes role negotiation. */
    public void setOnNegotiated(Runnable onNegotiated) {
        this.onNegotiated = onNegotiated;
    }

    /** Test hook: shifts the retry rate-limit stamp so tests need not sleep for the interval. */
    void forceLastNegotiationSentForTest(long timestampMillis) {
        lastNegotiationSent.set(timestampMillis);
    }

    public boolean isSender() {
        return isSender.get();
    }

    /** Current version of the role state; exposed for tests and diagnostics. */
    public long getRoleEpoch() {
        return roleEpoch.get();
    }

    /**
     * Applies a locally originated role (user toggle, CLI startup role): the role becomes the new
     * truth at a fresh epoch, so any announcement still in flight from the previous role state
     * will be recognised as stale by the peer.
     */
    public synchronized void setSender(boolean sender) {
        isSender.set(sender);
        roleEpoch.incrementAndGet();
        roleNegotiated.set(true);
        eventBus.post(new SyncEvent.DirectionEvent(sender));
        notifyNegotiated();
    }

    public boolean isRoleNegotiated() {
        return roleNegotiated.get();
    }

    public synchronized boolean confirmCurrentRoleIfNeeded(boolean sender) {
        if (roleNegotiated.get()) {
            return false;
        }
        isSender.set(sender);
        roleEpoch.incrementAndGet();
        roleNegotiated.set(true);
        notifyNegotiated();
        return true;
    }

    public void resetForReconnect() {
        roleNegotiated.set(false);
        refreshPriority();
        refreshTieBreaker();
        // A stale pre-disconnect rate-limit stamp must not delay the post-reconnect retry by
        // up to NEGOTIATION_RETRY_INTERVAL_MS.
        lastNegotiationSent.set(0);
        // roleEpoch is deliberately kept: both ends carry the last agreed version across the
        // reconnect (a peer that stayed up keeps announcing it), and the next settlement bumps it
        // past anything that was in flight around the drop.
    }

    /**
     * Sends a role-negotiation request if this side is connected but not yet negotiated. The
     * request is fire-and-forget over an unreliable serial line, so it is safe (and necessary) to
     * re-send it: a peer that is already settled ignores duplicates and answers with its current
     * role instead.
     */
    public synchronized void sendRoleNegotiation() {
        if (roleNegotiated.get() || !connectionAliveSupplier.getAsBoolean()) {
            return;
        }
        // Record the attempt before sending so a failed send cannot cause a tight retry loop.
        lastNegotiationSent.set(System.currentTimeMillis());
        try {
            protocol.sendRoleNegotiate(localPriority.get(), localTieBreaker.get(), roleEpoch.get());
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent("Failed to send role negotiation: " + e.getMessage()));
        }
    }

    /**
     * Periodic retry hook (called from the heartbeat tick). Re-sends the negotiation request at a
     * fixed interval while the session stays connected but un-negotiated, so a lost request frame
     * or a peer that was busy during the one-shot send cannot stall negotiation forever.
     */
    public void retryNegotiationIfNeeded() {
        if (roleNegotiated.get() || !connectionAliveSupplier.getAsBoolean()) {
            return;
        }
        long now = System.currentTimeMillis();
        long last = lastNegotiationSent.get();
        if (now - last < NEGOTIATION_RETRY_INTERVAL_MS) {
            return;
        }
        if (!lastNegotiationSent.compareAndSet(last, now)) {
            return;
        }
        sendRoleNegotiation();
    }

    public void handleRoleNegotiate(long remotePriority) {
        handleRoleNegotiate(remotePriority, 0L);
    }

    public void handleRoleNegotiate(long remotePriority, long remoteTieBreaker) {
        handleRoleNegotiate(remotePriority, remoteTieBreaker, UNVERSIONED_EPOCH);
    }

    public synchronized void handleRoleNegotiate(
            long remotePriority, long remoteTieBreaker, long remoteEpoch) {
        if (roleNegotiated.get()) {
            // This side is settled, but the peer is asking again: its own request (or our reply to
            // it) was lost, or it reset while we stayed up. Re-running the priority comparison
            // could contradict the role both sides already agreed on, so propagate the settled
            // role directly instead of ignoring the peer and leaving it un-negotiated forever.
            // The reply carries the settled epoch, so a peer that has meanwhile switched direction
            // on its own higher epoch discards this echo instead of obeying it.
            replyWithCurrentRole();
            return;
        }

        boolean shouldBeSender = shouldBeSenderForNegotiation(remotePriority, remoteTieBreaker);

        if (isSender.get() != shouldBeSender) {
            isSender.set(shouldBeSender);
        }

        // Both ends compute the same version from the same pair of ROLE_NEGOTIATE frames, even if
        // one of them still carried a higher epoch from an earlier session.
        roleEpoch.set(nextEpochAfter(remoteEpoch));
        roleNegotiated.set(true);
        notifyNegotiated();

        eventBus.post(new SyncEvent.DirectionEvent(isSender.get()));
        eventBus.post(
                new SyncEvent.LogEvent(
                        "Role negotiated: " + (isSender.get() ? "Sender" : "Receiver")));

        try {
            protocol.sendRoleNegotiate(localPriority.get(), localTieBreaker.get(), roleEpoch.get());
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Failed to respond to role negotiation: " + e.getMessage()));
        }
    }

    /** Applies an unversioned (legacy) direction announcement; always accepted. */
    public void handleDirectionChange(boolean remoteSender) {
        handleDirectionChange(remoteSender, UNVERSIONED_EPOCH);
    }

    /**
     * Applies a direction announcement from the peer. A versioned announcement older than the
     * role state this side already holds describes a superseded state (typically a late handshake
     * echo racing a manual switch) and is ignored; anything at or above the local epoch is
     * adopted, taking the peer's epoch as the new shared version.
     */
    public synchronized void handleDirectionChange(boolean remoteSender, long remoteEpoch) {
        if (remoteEpoch >= 0 && remoteEpoch < roleEpoch.get()) {
            eventBus.post(
                    new SyncEvent.LogEvent(
                            "Ignoring stale direction change (role epoch "
                                    + remoteEpoch
                                    + " < "
                                    + roleEpoch.get()
                                    + ")"));
            return;
        }
        boolean newIsSender = !remoteSender;
        boolean wasNegotiated = roleNegotiated.get();
        boolean roleChanged = isSender.get() != newIsSender;
        isSender.set(newIsSender);
        roleEpoch.set(remoteEpoch >= 0 ? remoteEpoch : roleEpoch.get() + 1);
        roleNegotiated.set(true);
        notifyNegotiated();
        // Suppress duplicate announcements: a settled peer echoes our own role back as the reply
        // to a retried negotiation request, and re-posting it would only spam the log.
        if (roleChanged || !wasNegotiated) {
            eventBus.post(new SyncEvent.DirectionEvent(newIsSender));
        }
    }

    public synchronized void notifyDirectionChange() {
        try {
            protocol.sendDirectionChange(isSender.get(), roleEpoch.get());
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Failed to notify direction change: " + e.getMessage()));
        }
    }

    /**
     * Tells the peer this side's settled role (at its epoch) via DIRECTION_CHANGE, so a peer that
     * reset (or whose negotiation frames were lost) can adopt the complementary role and complete
     * its own negotiation.
     */
    private void replyWithCurrentRole() {
        try {
            protocol.sendDirectionChange(isSender.get(), roleEpoch.get());
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Failed to reply to role negotiation: " + e.getMessage()));
        }
    }

    private long nextEpochAfter(long remoteEpoch) {
        return Math.max(roleEpoch.get(), remoteEpoch) + 1;
    }

    private void notifyNegotiated() {
        Runnable callback = onNegotiated;
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (RuntimeException ignored) {
            // Negotiation completion must stay robust even if the callback fails.
        }
    }

    private void refreshPriority() {
        localPriority.set(System.currentTimeMillis() * 1000 + random.nextInt(1000));
    }

    private void refreshTieBreaker() {
        long tieBreaker = random.nextLong(Long.MAX_VALUE);
        localTieBreaker.set(tieBreaker == 0L ? 1L : tieBreaker);
    }

    private boolean shouldBeSenderForNegotiation(long remotePriority, long remoteTieBreaker) {
        int priorityCompare = Long.compare(localPriority.get(), remotePriority);
        if (priorityCompare != 0) {
            return priorityCompare > 0;
        }

        int tieCompare = Long.compare(localTieBreaker.get(), remoteTieBreaker);
        if (tieCompare != 0) {
            return tieCompare > 0;
        }

        return true;
    }
}