package com.filesync.sync;

import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Handles shared text send/receive with back-pressure during transfers. */
public class SharedTextService implements SyncProtocol.InterleavableTextSource {

    private final SyncProtocol protocol;
    private final SyncEventBus eventBus;
    private final BooleanSupplier runningSupplier;
    private final BooleanSupplier connectionAliveSupplier;
    private final BooleanSupplier syncingSupplier;
    private final BooleanSupplier transferBusySupplier;
    private final BooleanSupplier roleNegotiatedSupplier;
    private final AtomicReference<SharedTextPayload> pendingSharedText = new AtomicReference<>();
    private final AtomicLong latestAcceptedTimestamp = new AtomicLong(0);

    public SharedTextService(
            SyncProtocol protocol,
            SyncEventBus eventBus,
            BooleanSupplier runningSupplier,
            BooleanSupplier connectionAliveSupplier,
            BooleanSupplier syncingSupplier,
            BooleanSupplier transferBusySupplier,
            BooleanSupplier roleNegotiatedSupplier) {
        this.protocol = protocol;
        this.eventBus = eventBus;
        this.runningSupplier = runningSupplier;
        this.connectionAliveSupplier = connectionAliveSupplier;
        this.syncingSupplier = syncingSupplier;
        this.transferBusySupplier = transferBusySupplier;
        this.roleNegotiatedSupplier = roleNegotiatedSupplier;
    }

    public void queueSharedText(String text) {
        queueSharedText(text, false);
    }

    public void queueSharedText(String text, boolean autoCopyToClipboard) {
        String normalizedText = normalizeText(text);
        SharedTextPayload payload =
                new SharedTextPayload(
                        System.currentTimeMillis(), normalizedText, autoCopyToClipboard);
        pendingSharedText.set(payload);
        flushIfIdle();
    }

    public void flushIfIdle() {
        flushIfIdle(false);
    }

    public void onSyncBoundary() {
        flushIfIdle(true);
    }

    private void flushIfIdle(boolean allowWhileSyncing) {
        while (true) {
            SharedTextPayload textToSend = pendingSharedText.get();
            if (textToSend == null) {
                return;
            }
            if (!runningSupplier.getAsBoolean() || !connectionAliveSupplier.getAsBoolean()) {
                eventBus.post(new SyncEvent.ErrorEvent("Cannot send shared text - not connected"));
                return;
            }
            if (!roleNegotiatedSupplier.getAsBoolean()) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Shared text queued - waiting for role negotiation"));
                return;
            }
            if (!allowWhileSyncing && syncingSupplier.getAsBoolean()) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Shared text queued - will send when sync finishes"));
                return;
            }
            // The busy check and the wire write are one atomic step against a transfer claiming
            // the line: FileDropService takes this same lock around its transfer gate, so a frame
            // that passed the check is fully on the wire before a drop announce goes out, and a
            // frame checked after the claim sees the busy flag and queues instead. Without this,
            // a frame could land inside the peer's transfer handshake, where it is drained as
            // stale bytes and the text is silently lost.
            //
            // This lock spans a whole XMODEM send for oversized text, so teardown deliberately
            // does not wait for it: see SyncProtocol.trySendDisconnect.
            protocol.lockWire();
            try {
                if (transferBusySupplier.getAsBoolean()) {
                    eventBus.post(
                            new SyncEvent.LogEvent(
                                    "Shared text queued - will send in transfer gaps"));
                    return;
                }
                try {
                    protocol.sendSharedText(
                            textToSend.timestamp, textToSend.text, textToSend.autoCopyToClipboard);
                    eventBus.post(new SyncEvent.LogEvent("Shared text sent"));
                    if (pendingSharedText.compareAndSet(textToSend, null)) {
                        return;
                    }
                } catch (TransferCancelledException e) {
                    logPeerCancel(e);
                    return;
                } catch (IOException e) {
                    eventBus.post(
                            new SyncEvent.ErrorEvent(
                                    "Failed to send shared text: " + e.getMessage()));
                    return;
                } finally {
                    // Oversized payloads go out via XMODEM, whose progress events disable the
                    // sync controls; refresh once the send settles so the buttons do not stay
                    // gray.
                    eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                }
            } finally {
                protocol.unlockWire();
            }
        }
    }

    public void handleIncomingSharedText(String encodedPayload) {
        handleIncomingSharedText(System.currentTimeMillis(), encodedPayload, false);
    }

    public void handleIncomingSharedText(
            long remoteTimestamp, String encodedPayload, boolean autoCopyToClipboard) {
        try {
            SharedTextPayload incoming =
                    decodeSharedTextPayload(remoteTimestamp, encodedPayload, autoCopyToClipboard);
            if (incoming == null) {
                return;
            }
            if (!isNewerThanLatest(incoming.timestamp)) {
                return;
            }
            if (markTimestampIfNewer(incoming.timestamp)) {
                eventBus.post(
                        new SyncEvent.SharedTextReceivedEvent(
                                incoming.text, incoming.autoCopyToClipboard));
                eventBus.post(new SyncEvent.LogEvent("Shared text received"));
            }
        } catch (IllegalArgumentException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent("Failed to decode shared text: " + e.getMessage()));
        }
    }

    public void handleIncomingSharedTextData(
            long remoteTimestamp,
            boolean wasCompressed,
            int expectedSize,
            boolean autoCopyToClipboard) {
        try {
            String text = protocol.receiveSharedTextData(wasCompressed, expectedSize);
            SharedTextPayload incoming =
                    new SharedTextPayload(
                            remoteTimestamp, normalizeText(text), autoCopyToClipboard);
            if (!isNewerThanLatest(incoming.timestamp)) {
                return;
            }
            if (markTimestampIfNewer(incoming.timestamp)) {
                eventBus.post(
                        new SyncEvent.SharedTextReceivedEvent(
                                incoming.text, incoming.autoCopyToClipboard));
                eventBus.post(new SyncEvent.LogEvent("Shared text received"));
            }
        } catch (TransferCancelledException e) {
            logPeerCancel(e);
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent("Failed to receive shared text: " + e.getMessage()));
        } finally {
            // The payload arrived via XMODEM, whose progress events disable the sync controls;
            // neither success nor a peer cancel posts any other event the UI reacts to, so
            // refresh here or the buttons stay gray after "Shared text received".
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        }
    }

    /** A peer cancel is an expected outcome; log it benignly instead of raising an error. */
    private void logPeerCancel(TransferCancelledException e) {
        eventBus.post(new SyncEvent.LogEvent(e.getMessage()));
    }

    public void onSyncIdle() {
        flushIfIdle();
    }

    /**
     * Current pending text for the between-blocks interleave hook. Readiness checks mirror {@link
     * #flushIfIdle(boolean)} minus the sync/transfer gates: the hook only runs while this side is
     * inside a transfer, which implies connected and role-negotiated in practice, but the checks
     * keep the hook from sending into a half-torn-down session.
     */
    @Override
    public SyncProtocol.PendingText peek() {
        if (!runningSupplier.getAsBoolean() || !connectionAliveSupplier.getAsBoolean()) {
            return null;
        }
        if (!roleNegotiatedSupplier.getAsBoolean()) {
            return null;
        }
        return pendingSharedText.get();
    }

    @Override
    public boolean clearIfCurrent(SyncProtocol.PendingText expected) {
        // PendingText is a public interface: a foreign implementation can never be the instance
        // this service handed out, so it is rejected instead of blowing up on the cast.
        if (!(expected instanceof SharedTextPayload payload)) {
            return false;
        }
        // The CAS needs the exact instance handed out by peek(): a text queued while the
        // interleave frame was on the wire must stay pending for the next flush point.
        if (pendingSharedText.compareAndSet(payload, null)) {
            eventBus.post(new SyncEvent.LogEvent("Shared text sent (interleaved during transfer)"));
            return true;
        }
        return false;
    }

    public void clearPendingSharedText() {
        pendingSharedText.set(null);
        // Reset the high-water mark so a reconnected session does not silently reject
        // fresh texts whose timestamps compare poorly against stale state (e.g. clock
        // skew between the two machines).
        latestAcceptedTimestamp.set(0);
    }

    private SharedTextPayload decodeSharedTextPayload(
            long remoteTimestamp, String encodedPayload, boolean autoCopyToClipboard) {
        try {
            String text = protocol.decodeSharedText(encodedPayload);
            return new SharedTextPayload(remoteTimestamp, normalizeText(text), autoCopyToClipboard);
        } catch (IllegalArgumentException e) {
            throw e;
        }
    }

    private boolean isNewerThanLatest(long remoteTimestamp) {
        return remoteTimestamp > latestAcceptedTimestamp.get();
    }

    private boolean markTimestampIfNewer(long remoteTimestamp) {
        while (true) {
            long current = latestAcceptedTimestamp.get();
            if (remoteTimestamp <= current) {
                return false;
            }
            if (latestAcceptedTimestamp.compareAndSet(current, remoteTimestamp)) {
                return true;
            }
        }
    }

    private String normalizeText(String text) {
        return Objects.requireNonNullElse(text, "");
    }

    private record SharedTextPayload(long timestamp, String text, boolean autoCopyToClipboard)
            implements SyncProtocol.PendingText {}
}
