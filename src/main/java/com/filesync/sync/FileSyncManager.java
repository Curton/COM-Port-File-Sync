package com.filesync.sync;

import com.filesync.config.SettingsManager;
import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Orchestrates file synchronization operations between two machines. Delegates to dedicated
 * services for connection, negotiation, shared text, and sync coordination.
 */
public class FileSyncManager {

    private static final long INITIAL_CONNECT_TIMEOUT_MS =
            60000; // 60 seconds timeout for initial connection

    /**
     * Deadline for the best-effort DISCONNECT frame. A shared-text XMODEM send holds the protocol's
     * write lock for its whole duration; waiting for it here would delay the port close that ends
     * that session, and leave the UI stuck in "Disconnecting..." meanwhile.
     */
    private static final long DISCONNECT_NOTICE_TIMEOUT_MS = 1000;

    /**
     * Wire payloads above this size use XMODEM instead of inline Base64 for content requests (the
     * comparison is made on the compressed payload that actually travels) and for log responses
     * (compared on the raw UTF-8 length, since logs are sent uncompressed).
     */
    private static final long XMODEM_CONTENT_THRESHOLD = 64 * 1024;

    private final SerialPortManager serialPort;
    private final SyncProtocol protocol;
    private final SettingsManager settings;

    private volatile File syncFolder;
    private volatile boolean strictSyncMode = false;

    /**
     * When a cancelled transfer was just aborted via the CAN signal, the peer's redundant
     * control-plane CMD_CANCEL (sent in the same burst) must not reset the connection: the stream
     * was already resynced. This records when such an abort happened; a CMD_CANCEL arriving within
     * {@link #CANCEL_RESET_SUPPRESS_WINDOW_MS} is acknowledged benignly instead.
     */
    private static final long CANCEL_RESET_SUPPRESS_WINDOW_MS = 2000;

    private volatile long lastTransferCancelAtMillis;
    private volatile boolean respectGitignoreMode = false;
    private volatile boolean fastMode = false;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean syncing = new AtomicBoolean(false);
    private final AtomicBoolean senderBlockingProtocolExchange = new AtomicBoolean(false);

    /**
     * Mutually excludes the sender's blocking request/response exchanges (file content, remote
     * folder context, remote log). The wire carries one exchange at a time: frames name no request
     * they answer, so two overlapping exchanges consume each other's responses and the content ends
     * up attributed to the wrong file. The {@code senderBlockingProtocolExchange} flag only parks
     * the listener loop — it does not serialize callers, and the conflict dialog starts one fetch
     * per card view on SwingWorker's shared pool.
     */
    private final Object senderBlockingExchangeLock = new Object();

    /**
     * Percent sink of the file-content fetch currently running on a caller's behalf (a preview
     * row's Pre button), or null when no caller asked for progress. Installed for the duration of
     * one fetch only; fetches are serialized by {@link #senderBlockingExchangeLock}, so the restore
     * in {@link #fetchRemoteFileContent(String, IntConsumer)} cannot orphan a caller's sink.
     */
    private final AtomicReference<IntConsumer> fetchProgressSink = new AtomicReference<>();

    private final AtomicBoolean connectionAlive = new AtomicBoolean(false);
    private final AtomicBoolean roleNegotiated = new AtomicBoolean(false);
    private final AtomicBoolean isSender = new AtomicBoolean(true);
    private final AtomicBoolean wasManuallyDisconnected = new AtomicBoolean(false);
    private final AtomicBoolean syncCancelInProgress = new AtomicBoolean(false);

    private final AtomicLong threadIdGenerator =
            new AtomicLong(0); // names FileSync-N threads in executor

    /** Provides this device's log text when the remote peer requests it. */
    private volatile Supplier<String> logTextProvider;

    /**
     * Synchronous log-marker writer (wired to {@code LogController#logMarker} by the UI layer). The
     * remote peer asks this device to log a TIME-SYNC marker via the serial listener thread, which
     * must not wait on the EDT; the sink appends to the thread-safe log mirror directly.
     */
    private volatile Consumer<String> logMarkerSink;

    private final SyncEventBus eventBus;
    private final ConnectionService connectionService;
    private final RoleNegotiationService roleNegotiationService;
    private final SharedTextService sharedTextService;
    private final PendingFileWriteService pendingFileWriteService;
    private final SyncCoordinator syncCoordinator;
    private final FileDropService fileDropService;

    private ScheduledExecutorService executor;
    private Future<?> listenerFuture;

    public FileSyncManager(SerialPortManager serialPort, SettingsManager settings) {
        this.serialPort = serialPort;
        this.protocol = new SyncProtocol(serialPort);
        this.settings = settings;
        this.eventBus = new SimpleSyncEventBus();

        this.roleNegotiationService =
                new RoleNegotiationService(
                        protocol, eventBus, isSender, roleNegotiated, connectionAlive::get);

        this.connectionService =
                new ConnectionService(
                        serialPort,
                        protocol,
                        eventBus,
                        running,
                        connectionAlive,
                        syncing::get,
                        this::isProtocolExchangeBusy,
                        this::onConnectionLost,
                        this::onConnectionRestored,
                        roleNegotiationService::retryNegotiationIfNeeded);

        this.sharedTextService =
                new SharedTextService(
                        protocol,
                        eventBus,
                        running::get,
                        connectionAlive::get,
                        syncing::get,
                        this::isSharedTextTransferBusy,
                        roleNegotiationService::isRoleNegotiated);
        // Queued shared text can only be sent once negotiation completes; flush it at that point
        // (negotiation completion runs on the listener thread, which already sends on the serial
        // line for ACKs and the CMD_DIRECTION_CHANGE path, so this is safe here).
        roleNegotiationService.setOnNegotiated(sharedTextService::flushIfIdle);
        // Between two XMODEM data blocks the sender's line is idle; let a queued shared text
        // jump the queue there instead of waiting for the whole transfer to finish.
        protocol.setInterleavableTextSource(sharedTextService);
        protocol.setInterleavedFrameHandler(this::handleInterleavedFrameMessage);

        this.pendingFileWriteService = new PendingFileWriteService(eventBus);

        this.fileDropService =
                new FileDropService(
                        protocol,
                        eventBus,
                        running::get,
                        connectionAlive::get,
                        syncing::get,
                        this::isProtocolExchangeBusy,
                        sharedTextService::flushIfIdle);

        this.syncCoordinator =
                new SyncCoordinator(
                        protocol,
                        eventBus,
                        this::getSyncFolder,
                        this::isStrictSyncMode,
                        this::isRespectGitignoreMode,
                        this::isFastMode,
                        connectionAlive::get,
                        roleNegotiationService::isSender,
                        roleNegotiationService::isRoleNegotiated,
                        pendingFileWriteService,
                        syncing,
                        sharedTextService::onSyncIdle,
                        sharedTextService::onSyncBoundary,
                        connectionService::recordMessageActivity);
        // The coordinator opens/closes the exchange gate around the actual manifest round-trip so
        // heartbeats keep flowing during the local-only manifest scan; read timeouts it reports
        // tear the link down immediately instead of idling until the next heartbeat check.
        syncCoordinator.setProtocolExchangeGate(
                this::tryAcquireProtocolExchangeGate, this::releaseProtocolExchangeGate);
        syncCoordinator.setCommunicationFailureReporter(
                connectionService::reportCommunicationFailure);
        // The manifest round-trip and the folder-context preflight both swap the command timeout
        // for their own duration; sharing the exchange lock keeps a late preflight from restoring
        // a temporary value on top of the session default (see SyncCoordinator.exchangeWindowLock).
        syncCoordinator.setExchangeWindowLock(senderBlockingExchangeLock);

        protocol.setMessageActivityCallback(connectionService::recordMessageActivity);
        protocol.setBaseStaleHandler(syncCoordinator::handleIncomingBaseStale);
        // Confirmed-state bookkeeping: a verified, written transfer advances the local base, and a
        // failed one is reported to the sender once at the end of the session.
        protocol.setTransferConfirmedHandler(syncCoordinator::confirmReceiverState);
        protocol.setWriteFailedHandler(syncCoordinator::noteReceiverWriteFailure);

        protocol.setProgressListener(
                new XModemTransfer.TransferProgressListener() {
                    @Override
                    public void onProgress(
                            int currentBlock,
                            int totalBlocks,
                            long bytesTransferred,
                            double speedBytesPerSec) {
                        if (isTransferBusy()) {
                            connectionService.recordMessageActivity();
                            eventBus.post(
                                    new SyncEvent.TransferProgressEvent(
                                            currentBlock,
                                            totalBlocks,
                                            bytesTransferred,
                                            speedBytesPerSec));
                            IntConsumer progress = fetchProgressSink.get();
                            int percent = transferPercent(currentBlock, totalBlocks);
                            if (progress != null && percent >= 0) {
                                progress.accept(percent);
                            }
                        }
                    }

                    @Override
                    public void onError(String message) {
                        if (isTransferBusy()) {
                            eventBus.post(new SyncEvent.ErrorEvent(message));
                        }
                    }

                    @Override
                    public void onCancelled(String message) {
                        if (isTransferBusy()) {
                            eventBus.post(new SyncEvent.LogEvent(message));
                        }
                    }

                    @Override
                    public void onNotice(String message) {
                        if (isTransferBusy()) {
                            eventBus.post(new SyncEvent.LogEvent(message));
                        }
                    }
                });
    }

    public SyncEventBus getEventBus() {
        return eventBus;
    }

    public void setSyncFolder(File folder) {
        this.syncFolder = folder;
    }

    public File getSyncFolder() {
        return syncFolder;
    }

    /**
     * Registers a provider for this device's log text. The provider is invoked on the listener
     * thread when the remote peer requests the log (save combined log), so it must be safe to call
     * from any thread.
     */
    public void setLogTextProvider(Supplier<String> logTextProvider) {
        this.logTextProvider = logTextProvider;
    }

    /**
     * Sets the synchronous log-marker writer used when the remote peer asks this device to log a
     * TIME-SYNC marker (see {@link SyncProtocol#CMD_LOG_MARKER_REQ}). When no sink is set, the
     * marker is posted as a regular log event instead.
     */
    public void setLogMarkerSink(Consumer<String> logMarkerSink) {
        this.logMarkerSink = logMarkerSink;
    }

    public void setIsSender(boolean isSender) {
        roleNegotiationService.setSender(isSender);
    }

    public boolean isSender() {
        return roleNegotiationService.isSender();
    }

    public void setStrictSyncMode(boolean strictSyncMode) {
        this.strictSyncMode = strictSyncMode;
    }

    public boolean isStrictSyncMode() {
        return strictSyncMode;
    }

    public void setRespectGitignoreMode(boolean respectGitignoreMode) {
        this.respectGitignoreMode = respectGitignoreMode;
    }

    public boolean isRespectGitignoreMode() {
        return respectGitignoreMode;
    }

    public void setFastMode(boolean fastMode) {
        this.fastMode = fastMode;
    }

    public boolean isFastMode() {
        return fastMode;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isSyncing() {
        return syncCoordinator.isSyncing();
    }

    /**
     * Returns true when sync, XMODEM transfer, drop transfer, or a sender-side blocking protocol
     * exchange (preflight, preview manifest round-trip, remote fetch) is in progress. Direction
     * change and concurrent transfers are not allowed during this time.
     */
    public boolean isTransferBusy() {
        return syncCoordinator.isSyncing()
                || protocol.isXmodemInProgress()
                || fileDropService.isTransferInProgress()
                || senderBlockingProtocolExchange.get();
    }

    /** Package-private for tests that need to wait specifically for XMODEM to start. */
    boolean isXmodemTransferInProgress() {
        return protocol.isXmodemInProgress();
    }

    /**
     * True while the serial line is owned by a transfer or a blocking protocol exchange: raw XMODEM
     * block exchange, a drop transfer's pre-block window (file read, compression, announce, ACK
     * wait), or a sender-side blocking protocol exchange (preflight, preview manifest round-trip,
     * remote fetch). Shared text must queue behind this gate — the between-block hooks on both ends
     * deliver it in the gaps and protocol exchanges flush on release — instead of writing a frame
     * that can land inside the peer's transfer handshake or steal the command line. Deliberately
     * excludes {@code syncing}: the coordinator's between-operation boundaries are safe flush
     * points for queued text.
     */
    private boolean isSharedTextTransferBusy() {
        return protocol.isXmodemInProgress()
                || fileDropService.isTransferInProgress()
                || senderBlockingProtocolExchange.get();
    }

    public boolean isConnectionAlive() {
        return connectionService.isConnectionAlive();
    }

    public boolean isRoleNegotiated() {
        return roleNegotiationService.isRoleNegotiated();
    }

    /** Current version of the role state; see {@link RoleNegotiationService#getRoleEpoch()}. */
    public long getRoleEpoch() {
        return roleNegotiationService.getRoleEpoch();
    }

    public boolean wasManuallyDisconnected() {
        return wasManuallyDisconnected.get();
    }

    public boolean confirmCurrentRoleIfNeeded(boolean isSender) {
        return roleNegotiationService.confirmCurrentRoleIfNeeded(isSender);
    }

    /**
     * Start listening for incoming sync requests.
     *
     * @param portName the serial port name (e.g. "COM3") of the opened port
     */
    public void startListening(String portName) {
        startListeningInternal(portName, true);
    }

    private void startListeningInternal(String portName, boolean isFreshConnect) {
        if (running.get()) {
            return;
        }

        if (isFreshConnect) {
            wasManuallyDisconnected.set(false);
        }
        running.set(true);
        connectionAlive.set(false);
        roleNegotiated.set(false);
        syncing.set(false);
        // Defense in depth: by reconnect time any lingering worker from the previous session
        // has unwound, so this reset always lands after the orphans are gone; sitting below the
        // running early-exit above keeps it scoped to fresh starts only.
        resetSessionScopedState();

        ensureExecutor();
        connectionService.setExecutor(executor);
        syncCoordinator.setExecutor(executor);
        connectionService.start();

        listenerFuture = executor.submit(this::listenLoop);
    }

    /**
     * Wait for initial connection with the other side (waits for heartbeat response).
     *
     * @param timeoutMs timeout in milliseconds
     * @return true if connected, false if timeout
     */
    public boolean waitForConnection(long timeoutMs) {
        return connectionService.waitForConnection(timeoutMs);
    }

    /**
     * Force-clears every session-scoped flag that the teardown threads clear only in their finally
     * blocks. A worker blocked in an uninterruptible native serial read can outlive the teardown
     * (and the user's reconnect) for seconds; until it unwinds, a stuck-true
     * xmodemInProgress/awaitingCommand/drop-transfer gate makes isTransferBusy() refuse every
     * operation, parks the listener loop and freezes heartbeat liveness detection for the fresh
     * session. Clearing is idempotent and race-safe — the late worker's own finally merely
     * re-clears the same flags.
     */
    private void resetSessionScopedState() {
        protocol.resetSessionState();
        senderBlockingProtocolExchange.set(false);
        fileDropService.resetTransferInProgress();
        syncCoordinator.resetForLinkLoss();
        lastTransferCancelAtMillis = 0;
    }

    /** Stop listening and tear down background tasks. */
    public void stopListening() {
        running.set(false);
        connectionAlive.set(false);
        roleNegotiated.set(false);
        syncing.set(false);
        connectionService.stop();
        sharedTextService.clearPendingSharedText();
        if (pendingFileWriteService.getPendingCount() > 0) {
            eventBus.post(
                    new SyncEvent.LogEvent(
                            pendingFileWriteService.getPendingCount()
                                    + " file(s) still locked by another program;"
                                    + " they will be re-synced on the next sync: "
                                    + String.join(
                                            ", ", pendingFileWriteService.getPendingPaths())));
        }
        // Must land before the close: the close bumps the port epoch that ends this session, and
        // the fresh session has to start from clean flags, not leftovers of the dying one.
        resetSessionScopedState();
        serialPort.close();

        if (listenerFuture != null) {
            listenerFuture.cancel(true);
            listenerFuture = null;
        }

        shutdownExecutor();
    }

    /**
     * Disconnect from the connected peer and stop local sync services.
     *
     * @param notifyRemote when true, send a best-effort disconnect notification before teardown
     */
    public void disconnect(boolean notifyRemote) {
        wasManuallyDisconnected.set(true);
        if (notifyRemote && running.get() && serialPort.isOpen()) {
            try {
                if (!protocol.trySendDisconnect(DISCONNECT_NOTICE_TIMEOUT_MS)) {
                    eventBus.post(
                            new SyncEvent.LogEvent("Skipped disconnect notification - link busy"));
                }
            } catch (IOException e) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Failed to send disconnect notification: " + e.getMessage()));
            }
        }
        stopListening();
    }

    /** Send shared text to remote. */
    public void sendSharedText(String text, boolean autoCopyToClipboard) {
        sharedTextService.queueSharedText(text, autoCopyToClipboard);
    }

    /**
     * Handle a framed command the peer interleaved between the data blocks of a file session we are
     * receiving. Only inline SHARED_TEXT is dispatched: it is processed entirely from the frame
     * (decode + timestamp dedupe + UI event, no serial access), while anything else mid-session
     * would either re-enter the serial stream (e.g. SHARED_TEXT_DATA) or have no meaning there.
     * Runs on the listener thread, which is parked inside the XMODEM receive.
     */
    private void handleInterleavedFrameMessage(SyncProtocol.Message msg) {
        if (!SyncProtocol.CMD_SHARED_TEXT.equals(msg.getCommand()) || msg.getParams().length < 2) {
            return;
        }
        try {
            sharedTextService.handleIncomingSharedText(
                    msg.getParamAsLong(0), msg.getParam(1), msg.getParamAsBoolean(2));
        } catch (IllegalArgumentException e) {
            // Malformed interleaved frame (e.g. bad timestamp): drop it, the file session
            // is unaffected and the regular listener loop keeps handling well-formed traffic.
        }
    }

    public void sendDropFile(File file) {
        fileDropService.sendDropFile(file);
    }

    /** Sends a multi-item drop selection (files and/or folders) as one packed archive transfer. */
    public void sendDropFiles(List<File> items) {
        fileDropService.sendDropFiles(items);
    }

    /** Retry writing the given pending files (user chose "Retry" in the pending-write dialog). */
    public void retryPendingWrites(List<String> relativePaths) {
        pendingFileWriteService.retry(relativePaths);
    }

    /** Skip writing the given pending files (user chose "Skip"). */
    public void skipPendingWrites(List<String> relativePaths) {
        pendingFileWriteService.skip(relativePaths);
    }

    /** Skip all pending files (user chose "Skip All"). */
    public void skipAllPendingWrites() {
        pendingFileWriteService.skipAll();
    }

    /** Initiate synchronization as sender. */
    public void initiateSync() {
        syncCoordinator.startSync();
    }

    public void initiateSync(SyncPreviewPlan plan) {
        syncCoordinator.startSync(plan);
    }

    public void cancelSync() {
        long portEpoch = serialPort.currentEpoch();
        syncCoordinator.cancelOngoingSync();
        syncCancelInProgress.set(true);
        try {
            // Interrupt the active sync worker first so it stops writing blocks at once and
            // unwinds cleanly — avoiding concurrent serial writes and mid-packet CANs. When a
            // sender worker is active, its own unwind (runHandshakeRetry / performSync) delivers
            // the cancel signal and clears stale input once the port is quiet.
            syncCoordinator.interruptOngoingSync();
            if (!syncCoordinator.hasActiveSyncWorker()) {
                ScheduledExecutorService exec = executor;
                if (exec != null && !exec.isShutdown()) {
                    try {
                        exec.submit(() -> sendCancelNotificationAndClear(portEpoch));
                    } catch (RejectedExecutionException ignored) {
                        // Teardown already shut down the executor.
                    }
                } else {
                    sendCancelNotificationAndClear(portEpoch);
                }
            }
        } finally {
            syncCancelInProgress.set(false);
        }
    }

    private void sendCancelNotificationAndClear(long expectedPortEpoch) {
        // The cancel was requested on one port session: if the link was torn down and reopened
        // before this task ran, the wire now belongs to the new session and must stay untouched.
        if (serialPort.currentEpoch() != expectedPortEpoch) {
            return;
        }
        // Notify the remote peer so it aborts any blocking xmodem.receive() through the CAN
        // signal. Without this, the peer's connection-loss detection stays suppressed while
        // transferBusy is true, so it could only recover via a slow XMODEM timeout.
        if (serialPort.isOpen()) {
            try {
                protocol.sendTransferCancel();
            } catch (IOException e) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Failed to send cancel notification to remote: " + e.getMessage()));
            }
        }
        if (serialPort.currentEpoch() != expectedPortEpoch) {
            return;
        }
        // Drop stale transfer bytes so the listener does not misread them; live frames that
        // arrive later are unaffected (framing resync + periodic heartbeats).
        if (protocol.isXmodemInProgress()) {
            // This end is the receiver and its receive loop is still reading the peer's blocks:
            // purging the input here would tear the block it is midway through and desynchronize
            // the rest of the stream into a "too many errors" abort - the exact failure the cancel
            // is meant to avoid. The cancel above makes the peer stop and answer with its own CAN,
            // and the receive's exit path clears the stale bytes once it has stopped reading.
            return;
        }
        try {
            protocol.clearInputBuffer();
        } catch (IOException ignored) {
            // Best-effort hygiene; the frame resync also skips stale bytes.
        }
    }

    private static final int FOLDER_CONTEXT_TIMEOUT_MS = 5000;

    /**
     * Request remote folder context from the peer (receiver). Call only when this side is sender.
     * Pauses listener during exchange to avoid message stealing.
     *
     * @return remote sync folder path (normalized), or empty string on timeout/error
     */
    public String requestRemoteFolderContext() {
        boolean flushSharedText = false;
        try {
            synchronized (senderBlockingExchangeLock) {
                if (!roleNegotiationService.isSender()) {
                    return "";
                }
                File folder = getSyncFolder();
                if (folder == null || !folder.exists()) {
                    return "";
                }
                if (!tryAcquireProtocolExchangeGate()) {
                    return "";
                }
                try {
                    int savedTimeout = protocol.getTimeout();
                    protocol.setTimeout(FOLDER_CONTEXT_TIMEOUT_MS);
                    try {
                        protocol.sendFolderContextRequest();
                        return protocol.receiveFolderContextResponse();
                    } finally {
                        protocol.setTimeout(savedTimeout);
                    }
                } catch (IOException e) {
                    return "";
                } finally {
                    releaseProtocolExchangeGate();
                    connectionService.recordMessageActivity();
                    flushSharedText = true;
                }
            }
        } finally {
            if (flushSharedText) {
                flushSharedTextIfIdleAfterExchange();
            }
        }
    }

    private void handleFolderContextRequest() throws IOException {
        File folder = getSyncFolder();
        String path =
                (folder != null && folder.exists())
                        ? SettingsManager.normalizeFolderPath(folder.getAbsolutePath())
                        : "";
        protocol.sendFolderContextResponse(path);
    }

    /**
     * Handles a remote TIME-SYNC marker request: log the marker (synchronously into the log mirror
     * when a sink is wired, so it is guaranteed present when the requester fetches this device's
     * log), then ACK so the requester knows the marker is in place.
     */
    private void handleLogMarkerRequest() throws IOException {
        if (logMarkerSink != null) {
            logMarkerSink.accept(TimeSyncMarker.markerMessage());
        } else {
            eventBus.post(new SyncEvent.LogEvent(TimeSyncMarker.markerMessage()));
        }
        protocol.sendAck();
    }

    private void handleLogRequest() throws IOException {
        String logText = logTextProvider != null ? logTextProvider.get() : "";
        if (logText == null) {
            logText = "";
        }
        byte[] logBytes = logText.getBytes(StandardCharsets.UTF_8);
        try {
            if (logBytes.length > XMODEM_CONTENT_THRESHOLD) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Sending large log via XMODEM (" + logBytes.length + " bytes)"));
                protocol.sendLogViaXmodem(logBytes, logBytes.length);
                // XMODEM progress events disable the sync controls while the transfer is in
                // flight; refresh them now that the transfer has completed.
                eventBus.post(new SyncEvent.SyncControlRefreshEvent());
            } else {
                protocol.sendLogData(Base64.getEncoder().encodeToString(logBytes));
            }
        } catch (IOException e) {
            notePeerCancelledXmodem(e);
            eventBus.post(new SyncEvent.LogEvent("Failed to send log: " + e.getMessage()));
            // A failed XMODEM log send disabled the sync controls via its progress events;
            // this handler only posts a LogEvent, so refresh the controls here.
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        }
    }

    private void handleFolderChange(String encodedPath) {
        // Only receiver should process folder change notifications
        if (roleNegotiationService.isSender()) {
            return;
        }
        // Sender sends the receiver path directly (sender has the mapping, receiver does not)
        String receiverFolder = SyncProtocol.decodePathFromProtocol(encodedPath);
        if (receiverFolder == null || receiverFolder.isEmpty()) {
            return;
        }
        File folder = new File(receiverFolder);
        if (folder.exists() && folder.isDirectory()) {
            setSyncFolder(folder);
            eventBus.post(new SyncEvent.RemoteFolderChangedEvent(receiverFolder));
        }
    }

    public SyncPreviewPlan previewSync() {
        if (!isSender()) {
            throw new IllegalStateException(
                    "Cannot initiate sync preview as receiver. Change direction first.");
        }
        if (!connectionAlive.get()) {
            throw new IllegalStateException("Cannot preview sync while disconnected");
        }
        if (!roleNegotiated.get()) {
            throw new IllegalStateException("Cannot preview sync until role negotiation completes");
        }
        if (syncing.get()) {
            throw new IllegalStateException("Sync already in progress");
        }
        if (isTransferBusy()) {
            throw new IllegalStateException("Another transfer is in progress");
        }
        if (getSyncFolder() == null || !getSyncFolder().exists()) {
            throw new IllegalStateException("Please select a sync folder first");
        }
        try {
            return syncCoordinator.createSyncPreviewPlan();
        } catch (IOException e) {
            // A read timeout means the peer never answered the manifest round-trip — most likely
            // it already tore the link down. Fail the connection immediately so reconnect starts
            // right away instead of idling until the next heartbeat check notices.
            if (SyncCoordinator.isReadTimeout(e)) {
                connectionService.reportCommunicationFailure(
                        "Connection lost - read timeout during sync preview");
            }
            throw new RuntimeException("Failed to build sync preview: " + e.getMessage(), e);
        } finally {
            connectionService.recordMessageActivity();
            flushSharedTextIfIdleAfterExchange();
        }
    }

    /** Notify remote of direction change. */
    public void notifyDirectionChange() {
        roleNegotiationService.notifyDirectionChange();
    }

    /**
     * Fetch remote file content, reporting the transfer's completion percent to {@code progress}
     * while it runs. The content arrives compressed when compression shrinks it. Only an XMODEM
     * content transfer reports (the peer switches to it when the wire payload exceeds {@link
     * #XMODEM_CONTENT_THRESHOLD}); an inline Base64 response is a single frame with no intermediate
     * progress events, so the sink stays silent for it.
     *
     * @param relativePath the relative path of the file to fetch
     * @param progress receives the transfer's percent (0-100) as blocks complete; may be null
     * @return the file content bytes, or null if unavailable/timeout/error
     */
    public byte[] fetchRemoteFileContent(String relativePath, IntConsumer progress) {
        IntConsumer previousSink = fetchProgressSink.getAndSet(progress);
        try {
            return fetchRemoteFileContent(relativePath);
        } finally {
            fetchProgressSink.set(previousSink);
        }
    }

    /**
     * Map an XMODEM block count onto a completion percent, or -1 when the total is unknown (a
     * payload whose size the sender never announced).
     */
    static int transferPercent(int currentBlock, int totalBlocks) {
        if (totalBlocks <= 0 || currentBlock < 0) {
            return -1;
        }
        return currentBlock * 100 / totalBlocks;
    }

    /**
     * Fetch remote file content for conflict resolution during preview. Sends a request to the
     * receiver (which is the "remote" during preview as sender) to get the content of a file that
     * has a conflict.
     *
     * @param relativePath the relative path of the file to fetch
     * @return the file content bytes, or null if unavailable/timeout/error
     */
    public byte[] fetchRemoteFileContent(String relativePath) {
        final long TIMEOUT_MS =
                10000; // 10 seconds - may need adjustment for slow serial connections
        return blockingPeerFetch(
                // After a reconnect the role may re-negotiate to the opposite side (or flip),
                // so a fetch must not run on the stale pre-disconnect role (mirrors previewSync).
                () ->
                        isSender()
                                && connectionAlive.get()
                                && syncFolder != null
                                && roleNegotiated.get(),
                () ->
                        protocol.sendCommand(
                                SyncProtocol.CMD_FILE_CONTENT_REQ,
                                SyncProtocol.encodePathForProtocol(relativePath)),
                TIMEOUT_MS,
                msg -> {
                    String cmd = msg.getCommand();
                    if (SyncProtocol.CMD_FILE_CONTENT_DATA.equals(cmd)) {
                        String contentBase64 = msg.getParam(1);
                        if (contentBase64 != null && !contentBase64.isEmpty()) {
                            byte[] payload = Base64.getDecoder().decode(contentBase64);
                            return PeerFetchMatch.matched(
                                    decodeFileContent(
                                            payload, msg.getParamAsBoolean(2), relativePath));
                        }
                        return PeerFetchMatch.matched(null);
                    }
                    if (SyncProtocol.CMD_FILE_CONTENT_XFER.equals(cmd)) {
                        int payloadSize = msg.getParamAsInt(0);
                        boolean compressed = msg.getParamAsBoolean(1);
                        byte[] payload = protocol.receiveFileContentViaXmodem(payloadSize);
                        // XMODEM progress events disable the sync controls while the transfer is
                        // in flight; refresh them now that the transfer has completed.
                        eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                        return PeerFetchMatch.matched(
                                decodeFileContent(payload, compressed, relativePath));
                    }
                    return PeerFetchMatch.notMatched();
                },
                "Remote error during file content request: ",
                "preview: peer did not answer the file content request - ",
                // A failed preview fetch is not a fatal error: the preview dialog still opens
                // and explains that the peer's version is unavailable, and the user can retry
                // after reconnecting. Log the failure instead of raising an ERROR that would
                // also paint the progress bar red.
                false);
    }

    /**
     * Decode fetched file content: GZIP-decompress it when the peer flagged the payload as
     * compressed, otherwise return it as received.
     *
     * @param payload the bytes as received (Base64-decoded or XMODEM payload)
     * @param compressed whether the peer sent the payload GZIP-compressed
     * @param relativePath path of the file, for error messages
     * @return the file content bytes
     */
    private static byte[] decodeFileContent(byte[] payload, boolean compressed, String relativePath)
            throws IOException {
        if (!compressed) {
            return payload;
        }
        try {
            return CompressionUtil.decompress(payload);
        } catch (IOException e) {
            throw new IOException(
                    "Failed to decompress file content for " + relativePath + ": " + e.getMessage(),
                    e);
        }
    }

    /**
     * Abort the remote file-content fetch a preview UI started and then dismissed: the user closed
     * the sync preview (or started the sync) while a row's previous version was still streaming in.
     * The caller interrupts the fetch worker right after this returns, which is what unwinds a
     * worker parked in the command phase.
     *
     * <p>The cancel signal has to reach the peer while the worker is still inside its receive loop:
     * once the worker unwinds it clears the transfer flag, and a cancel sent past that point lands
     * on an idle line as a stray byte. Without it the peer keeps streaming the remaining blocks
     * into a receiver that has already given up, and those orphaned bytes are later misread as
     * command frames.
     */
    public void cancelRemoteFetch() {
        if (!protocol.isXmodemInProgress()) {
            // Nothing is streaming yet (the peer is still answering the request, or has already
            // finished), so there is no transfer to stop and no stray bytes to clean up.
            return;
        }
        long portEpoch = serialPort.currentEpoch();
        try {
            protocol.sendTransferCancel(portEpoch);
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.LogEvent(
                            "Failed to stop the preview transfer: " + e.getMessage()));
        }
        if (serialPort.currentEpoch() != portEpoch) {
            return;
        }
        // Drop whatever the aborted transfer left in the buffer so the listener cannot misread it
        // as a command frame; frames that arrive later resync on their own framing.
        try {
            protocol.clearInputBuffer();
        } catch (IOException ignored) {
            // Best-effort hygiene; the frame resync also skips stale bytes.
        }
        // The transfer's progress events disabled the sync controls while it ran, and nothing else
        // refreshes them now that the transfer is gone.
        eventBus.post(new SyncEvent.SyncControlRefreshEvent());
    }

    /** Default timeout for a remote log fetch (mirrors the file content fetch). */
    private static final long LOG_FETCH_TIMEOUT_MS = 10000;

    /**
     * Fetch the remote peer's log text for the "save combined log" feature. Call only when this
     * side is the sender (same protocol-exchange constraint as {@link #fetchRemoteFileContent}).
     * Pauses the listener during the exchange to avoid message stealing.
     *
     * @return the remote log text, or null on timeout/error/guard failure
     */
    public String fetchRemoteLogText() {
        return fetchRemoteLogText(LOG_FETCH_TIMEOUT_MS);
    }

    String fetchRemoteLogText(long timeoutMs) {
        return blockingPeerFetch(
                // After a reconnect the role may re-negotiate to the opposite side (or flip),
                // so a fetch must not run on the stale pre-disconnect role (mirrors previewSync).
                () -> isSender() && connectionAlive.get() && roleNegotiated.get(),
                () -> {
                    // Pin this exchange to the current serial session (see the epoch checks below).
                    long portEpoch = serialPort.currentEpoch();
                    // Ask the remote peer to log a TIME-SYNC marker before its log is fetched, so
                    // the combined-log save can align the two machines' clocks. Best-effort: a
                    // peer that does not ACK within the timeout (or an IO failure) falls back to
                    // a marker-less merge.
                    try {
                        protocol.sendLogMarkerRequest();
                        long markerDeadline = System.currentTimeMillis() + timeoutMs;
                        // Stop waiting once the port was closed/reopened under this fetch.
                        while (System.currentTimeMillis() < markerDeadline
                                && serialPort.currentEpoch() == portEpoch) {
                            SyncProtocol.Message markerResponse = protocol.receiveCommand();
                            if (markerResponse == null) {
                                try {
                                    Thread.sleep(10);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                                continue;
                            }
                            if (SyncProtocol.CMD_ACK.equals(markerResponse.getCommand())) {
                                break;
                            }
                            // Any other frame during the marker exchange is not part of the log
                            // fetch; ignore it rather than stash it (the fetch loop below never
                            // replays stashed messages).
                        }
                    } catch (IOException e) {
                        // Fall back to fetching without a marker; the merge will use raw
                        // timestamps.
                    }

                    // Never write CMD_LOG_REQ into a reopened port — abort the whole exchange
                    // instead (the marker wait above may have exited for exactly this reason).
                    if (serialPort.currentEpoch() != portEpoch) {
                        throw new IOException("Serial session changed during log fetch");
                    }
                    protocol.sendCommand(SyncProtocol.CMD_LOG_REQ);
                },
                timeoutMs,
                msg -> {
                    String cmd = msg.getCommand();
                    if (SyncProtocol.CMD_LOG_DATA.equals(cmd)) {
                        String logBase64 = msg.getParam(0);
                        if (logBase64 == null) {
                            return PeerFetchMatch.matched(null);
                        }
                        if (logBase64.isEmpty()) {
                            return PeerFetchMatch.matched("");
                        }
                        return PeerFetchMatch.matched(
                                new String(
                                        Base64.getDecoder().decode(logBase64),
                                        StandardCharsets.UTF_8));
                    }
                    if (SyncProtocol.CMD_LOG_XFER.equals(cmd)) {
                        int logSize = msg.getParamAsInt(0);
                        byte[] data = protocol.receiveFileContentViaXmodem(logSize);
                        // XMODEM progress events disable the sync controls while the transfer is
                        // in flight; refresh them now that the transfer has completed.
                        eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                        return PeerFetchMatch.matched(
                                data != null ? new String(data, StandardCharsets.UTF_8) : null);
                    }
                    return PeerFetchMatch.notMatched();
                },
                "Remote error during log request: ",
                "Failed to fetch remote log: ",
                true);
    }

    /**
     * Runs one sender-side blocking request/response exchange: re-check the guard under {@link
     * #senderBlockingExchangeLock}, flag the exchange, send the request, then poll {@link
     * SyncProtocol#receiveCommand()} until the expected answer arrives, the peer cancels/errors, or
     * the timeout elapses. CANCEL/ERROR/HEARTBEAT/HEARTBEAT_ACK frames and unrelated traffic
     * (stashed for the listener loop) are dispatched here; {@code onExpected} alone decides which
     * frames carry this fetch's payload — a matched frame ends the wait even when its decoded value
     * is null, while an unmatched frame keeps the loop waiting.
     *
     * @param ready guard re-checked after the lock: a caller queued behind a previous fetch must
     *     not run its exchange against a link that died in the meantime
     * @param sendRequest sends the request frames; may include preparatory waits (the log fetch
     *     waits for the peer's marker ACK first) and runs inside this method's try block, so its
     *     failures surface through the same handlers as the poll loop's
     * @param timeoutMs how long to wait for the expected answer
     * @param onExpected matches the frames this fetch waits for and decodes them
     * @param remoteErrorPrefix prepended to the peer's CMD_ERROR message
     * @param ioFailurePrefix prepended to the posted message when an IOException aborts the
     *     exchange
     * @param ioFailureIsError whether an IOException posts an ErrorEvent (true) or a benign
     *     LogEvent (false)
     * @return the decoded answer, or null on guard failure/timeout/interrupt/cancel/decode-null
     */
    private <T> T blockingPeerFetch(
            BooleanSupplier ready,
            PeerRequestSender sendRequest,
            long timeoutMs,
            PeerFetch<T> onExpected,
            String remoteErrorPrefix,
            String ioFailurePrefix,
            boolean ioFailureIsError) {
        boolean flushSharedText = false;
        try {
            synchronized (senderBlockingExchangeLock) {
                if (!ready.getAsBoolean()) {
                    return null;
                }
                if (!tryAcquireProtocolExchangeGate()) {
                    return null;
                }
                final long portEpoch = serialPort.currentEpoch();

                protocol.setAwaitingCommand(true);

                try {
                    sendRequest.sendRequest();

                    long startTime = System.currentTimeMillis();
                    while (System.currentTimeMillis() - startTime < timeoutMs) {
                        // The guard was only checked at entry: an orphaned fetch (SwingWorker
                        // threads survive executor shutdown) must stop when the link died or the
                        // port was closed and reopened underneath it, or it keeps stealing the
                        // new session's frames.
                        if (!ready.getAsBoolean() || serialPort.currentEpoch() != portEpoch) {
                            return null;
                        }
                        SyncProtocol.Message msg = protocol.receiveCommand();
                        if (msg == null) {
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return null;
                            }
                            continue;
                        }
                        PeerFetchMatch<T> match = onExpected.onFrame(msg);
                        if (match.matched()) {
                            return match.value();
                        }
                        String cmd = msg.getCommand();
                        if (SyncProtocol.CMD_CANCEL.equals(cmd)) {
                            return null;
                        }
                        if (SyncProtocol.CMD_ERROR.equals(cmd)) {
                            String errMsg =
                                    msg.getParams().length > 0 ? msg.getParam(0) : "unknown";
                            throw new IOException(remoteErrorPrefix + errMsg);
                        }
                        if (SyncProtocol.CMD_HEARTBEAT.equals(cmd)) {
                            protocol.sendHeartbeatAck();
                            connectionService.recordMessageActivity();
                        } else if (SyncProtocol.CMD_HEARTBEAT_ACK.equals(cmd)) {
                            connectionService.recordMessageActivity();
                        } else {
                            protocol.stashAsyncMessage(msg);
                        }
                    }
                } catch (TransferCancelledException e) {
                    // A peer cancel is an expected outcome; log it benignly instead of raising an
                    // error.
                    logPeerCancel(e);
                    // The cancelled XMODEM transfer already disabled the sync controls via its
                    // progress events; nothing else in this path refreshes them, so do it here.
                    eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                } catch (IOException e) {
                    if (Thread.currentThread().isInterrupted()) {
                        // The fetch was abandoned - the preview that started it was dismissed - and
                        // the interrupt is what unwound the read. There is nothing to report.
                        return null;
                    }
                    if (ioFailureIsError) {
                        eventBus.post(new SyncEvent.ErrorEvent(ioFailurePrefix + e.getMessage()));
                    } else {
                        eventBus.post(new SyncEvent.LogEvent(ioFailurePrefix + e.getMessage()));
                    }
                } finally {
                    protocol.setAwaitingCommand(false);
                    releaseProtocolExchangeGate();
                    flushSharedText = true;
                }
                return null;
            }
        } finally {
            if (flushSharedText) {
                flushSharedTextIfIdleAfterExchange();
            }
        }
    }

    /** A peer cancel is an expected outcome; log it benignly instead of raising an error. */
    private void logPeerCancel(TransferCancelledException e) {
        eventBus.post(new SyncEvent.LogEvent(e.getMessage()));
    }

    /**
     * Marks a peer-cancelled XMODEM send handled inside a listener handler so the trailing
     * control-plane CMD_CANCEL that comes with the CAN pair is absorbed by the suppressed branch of
     * the CMD_CANCEL case. That branch only logs; the full "remote cancelled sync" reset calls
     * {@link SyncProtocol#clearInputBuffer()}, and a requester that cancels a preview content fetch
     * may already have pipelined its next request behind the cancel — the clear would swallow it
     * and the follow-up fetch would time out.
     */
    private void notePeerCancelledXmodem(IOException e) {
        if (e instanceof TransferCancelledException) {
            lastTransferCancelAtMillis = System.currentTimeMillis();
        }
    }

    /**
     * Result of matching one received frame against a fetch's expected answer. {@code matched}
     * distinguishes "this frame answers the request; stop waiting" (even when {@code value} is
     * null) from "frame not ours; keep waiting" — the two null cases must not be conflated.
     */
    private record PeerFetchMatch<T>(boolean matched, T value) {

        static <T> PeerFetchMatch<T> matched(T value) {
            return new PeerFetchMatch<>(true, value);
        }

        static <T> PeerFetchMatch<T> notMatched() {
            return new PeerFetchMatch<>(false, null);
        }
    }

    /** Decides whether a frame is the answer this fetch waits for, decoding it when it is. */
    @FunctionalInterface
    private interface PeerFetch<T> {

        PeerFetchMatch<T> onFrame(SyncProtocol.Message msg) throws IOException;
    }

    /** Sends the request half of the exchange (may include preparatory waits). */
    @FunctionalInterface
    private interface PeerRequestSender {

        void sendRequest() throws IOException;
    }

    /**
     * Notify remote (receiver) that the sender folder has changed. Looks up the mapped receiver
     * path and sends it; the receiver has no mapping stored (only sender stores it after sync), so
     * we send the target path directly.
     *
     * <p>Note: This is sender-initiated only. The receiver cannot notify the sender of folder
     * changes - if both sides change folders simultaneously, there is no conflict resolution.
     *
     * @param senderFolderPath the new sender folder path (absolute)
     */
    public void notifyFolderChange(String senderFolderPath) {
        if (!isSender() || !isConnectionAlive()) {
            return;
        }
        String port = serialPort.getPortName();
        if (port == null) {
            port = "";
        }
        String receiverFolder = settings.findReceiverFolderForSender(senderFolderPath, port);
        if (receiverFolder == null || receiverFolder.isEmpty()) {
            return;
        }
        try {
            protocol.sendFolderChange(receiverFolder);
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Failed to send folder change notification: " + e.getMessage()));
        }
    }

    /** Get initial connection timeout value. */
    public static long getInitialConnectTimeoutMs() {
        return INITIAL_CONNECT_TIMEOUT_MS;
    }

    private void listenLoop() {
        while (running.get()) {
            try {
                if (!serialPort.isOpen()) {
                    Thread.sleep(500);
                    continue;
                }

                if (protocol.isXmodemInProgress()) {
                    Thread.sleep(100);
                    continue;
                }

                // Important: During an outgoing sync (this side is the sender), the sync thread
                // synchronously waits for specific protocol messages (e.g. ACK / MANIFEST_DATA)
                // using SyncProtocol.waitForCommand(), which reads from the same serial stream.
                // If this listener loop also reads at the same time, it can "steal" those ACKs,
                // causing the sender to never start XMODEM and the receiver to hit
                // "no response from sender within the 10000ms handshake window".
                //
                // To avoid concurrent consumption of the command stream, pause this listener
                // only while a synchronous serial read is actually in progress. The
                // awaitingCommand flag is set by waitForCommand and by the bare-receiveCommand
                // fetch methods (fetchRemoteFileContent / fetchRemoteLogText);
                // isXmodemInProgress covers XMODEM transfers.
                //
                // This deliberately does NOT pause on syncing or senderBlockingProtocolExchange
                // alone. Those flags span phases that include local CPU/disk work (e.g. manifest
                // generation) with no serial reads. Keeping the listener loop running during that
                // work lets it ACK the peer's heartbeats so the idle receiver does not falsely
                // declare "Connection lost".
                if ((protocol.isAwaitingCommand() || protocol.isXmodemInProgress())
                        && roleNegotiationService.isSender()) {
                    Thread.sleep(50);
                    continue;
                }

                // Dispatch messages stashed by synchronous exchanges (waitForCommand etc.)
                // before reading new data, so async commands (e.g. SHARED_TEXT) that
                // arrived mid-exchange are not lost.
                SyncProtocol.Message stashed;
                while ((stashed = protocol.pollStashedMessage()) != null) {
                    connectionService.recordMessageActivity();
                    handleIncomingMessage(stashed);
                }

                if (protocol.hasData()) {
                    SyncProtocol.Message msg = protocol.receiveCommand();
                    if (msg != null) {
                        connectionService.recordMessageActivity();
                        handleIncomingMessage(msg);
                    }
                } else {
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (SyncProtocol.Message.ProtocolFieldParseException e) {
                if (running.get()) {
                    eventBus.post(
                            new SyncEvent.ErrorEvent("Protocol parse error: " + e.getMessage()));
                    try {
                        protocol.sendError("Protocol parse error");
                    } catch (IOException ignored) {
                        // Ignore send failures while handling malformed inbound messages.
                    }
                }
            } catch (TransferCancelledException e) {
                // A peer-cancelled transfer is an expected outcome, not a link failure: log it
                // benignly and drain any residual cancel bytes so the session continues. The
                // timestamp suppresses the redundant CMD_CANCEL-triggered connection reset.
                lastTransferCancelAtMillis = System.currentTimeMillis();
                if (running.get()) {
                    eventBus.post(new SyncEvent.LogEvent(e.getMessage()));
                    try {
                        protocol.clearInputBuffer();
                    } catch (IOException ignored) {
                        // The link is gone for another reason; liveness detection handles it.
                    }
                }
            } catch (IOException e) {
                if (running.get()) {
                    if (SyncCoordinator.isReadTimeout(e)) {
                        // A read timeout here is not a dead link: the port was still open and
                        // silent, which is what a peer that stopped mid-frame (or one whose
                        // abandoned XMODEM payload kept streaming after our own fetch gave up)
                        // looks like. Treat it as stray data — drain it and keep the session
                        // instead of tearing the connection down. Genuine link loss is detected
                        // by the heartbeat, and a closed port fails differently.
                        eventBus.post(
                                new SyncEvent.LogEvent(
                                        "Ignoring stray data on the line: " + e.getMessage()));
                        try {
                            protocol.clearInputBuffer();
                        } catch (IOException ignored) {
                            // The link is gone for another reason; liveness detection handles it.
                        }
                    } else {
                        eventBus.post(
                                new SyncEvent.ErrorEvent("Communication error: " + e.getMessage()));
                        connectionService.reportCommunicationFailure(
                                "Connection lost - communication error: " + e.getMessage());
                    }
                }
            } catch (RuntimeException | Error t) {
                // An unexpected runtime failure (including an OutOfMemoryError from a message
                // handler) must not silently kill the listener thread and leave a half-dead link.
                // Log it and keep the loop alive; the next poll retries on a clean stack.
                if (t instanceof Error && !(t instanceof OutOfMemoryError)) {
                    throw t;
                }
                if (running.get()) {
                    eventBus.post(new SyncEvent.ErrorEvent("Unexpected listener error: " + t));
                }
            }
        }
    }

    /**
     * Parses an optional role-epoch frame parameter (the third ROLE_NEGOTIATE parameter or the
     * second DIRECTION_CHANGE one). Absent, empty or unparseable values fall back to {@link
     * RoleNegotiationService#UNVERSIONED_EPOCH}, which keeps the pre-epoch unconditional behaviour
     * instead of dropping the announcement.
     */
    private static long parseOptionalRoleEpoch(String rawEpoch) {
        if (rawEpoch == null || rawEpoch.isBlank()) {
            return RoleNegotiationService.UNVERSIONED_EPOCH;
        }
        try {
            return Long.parseLong(rawEpoch.trim());
        } catch (NumberFormatException e) {
            return RoleNegotiationService.UNVERSIONED_EPOCH;
        }
    }

    private void handleIncomingMessage(SyncProtocol.Message msg) throws IOException {
        switch (msg.getCommand()) {
            case SyncProtocol.CMD_MANIFEST_REQ -> {
                Boolean senderRespectGitignore = null;
                Boolean senderFastMode = null;
                if (msg.getParams().length >= 2) {
                    senderRespectGitignore = msg.getParamAsBoolean(0);
                    senderFastMode = msg.getParamAsBoolean(1);
                }
                syncCoordinator.handleManifestRequest(senderRespectGitignore, senderFastMode);
            }
            case SyncProtocol.CMD_FOLDER_CONTEXT_REQ -> handleFolderContextRequest();
            case SyncProtocol.CMD_FOLDER_CHANGE -> handleFolderChange(msg.getParam(0));
            case SyncProtocol.CMD_LOG_MARKER_REQ -> handleLogMarkerRequest();
            case SyncProtocol.CMD_LOG_REQ -> handleLogRequest();
            case SyncProtocol.CMD_FILE_CONTENT_REQ -> {
                String relativePath = SyncProtocol.decodePathFromProtocol(msg.getParam(0));
                if (relativePath != null && !relativePath.isEmpty()) {
                    File file;
                    try {
                        file = SyncCoordinator.resolveSafe(syncFolder, relativePath);
                    } catch (IOException e) {
                        eventBus.post(
                                new SyncEvent.ErrorEvent(
                                        "Invalid path in content request: " + e.getMessage()));
                        return;
                    }
                    if (file.exists() && file.isFile()) {
                        try {
                            long fileSize = file.length();
                            if (fileSize > 50 * 1024 * 1024) {
                                eventBus.post(
                                        new SyncEvent.LogEvent(
                                                "File too large for content request: "
                                                        + relativePath));
                                protocol.sendError(
                                        "File too large for content request: " + relativePath);
                                return;
                            }
                            byte[] content = Files.readAllBytes(file.toPath());
                            // Preview fetches use the same content-aware compression as regular
                            // transfers; the compressed bytes are what travel on the wire.
                            CompressionUtil.CompressedData payload =
                                    CompressionUtil.compressIfBeneficial(relativePath, content);
                            boolean compressed = payload.isCompressed();
                            byte[] wireData = payload.getData();
                            if (wireData.length > XMODEM_CONTENT_THRESHOLD) {
                                eventBus.post(
                                        new SyncEvent.LogEvent(
                                                "Sending large file via XMODEM: "
                                                        + relativePath
                                                        + " ("
                                                        + wireData.length
                                                        + " bytes"
                                                        + (compressed
                                                                ? ", compressed from " + fileSize
                                                                : "")
                                                        + ")"));
                                protocol.sendFileContentViaXmodem(
                                        wireData, wireData.length, compressed);
                                // XMODEM progress events disable the sync controls while the
                                // transfer is in flight; refresh them now that the transfer has
                                // completed.
                                eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                            } else {
                                if (compressed) {
                                    eventBus.post(
                                            new SyncEvent.LogEvent(
                                                    "Compressed file content: "
                                                            + relativePath
                                                            + " ("
                                                            + fileSize
                                                            + " -> "
                                                            + wireData.length
                                                            + " bytes)"));
                                }
                                protocol.sendFileContentResponse(
                                        relativePath, wireData, compressed);
                            }
                        } catch (IOException e) {
                            notePeerCancelledXmodem(e);
                            eventBus.post(
                                    new SyncEvent.LogEvent(
                                            "Failed to send file content: " + e.getMessage()));
                            // A failed XMODEM content send disabled the sync controls via its
                            // progress events; this handler only posts a LogEvent, so refresh
                            // the controls here.
                            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
                        }
                    }
                }
            }
            case SyncProtocol.CMD_MANIFEST_DATA -> {
                // Handled in initiateSync flow
            }
            case SyncProtocol.CMD_FILE_REQ -> syncCoordinator.handleFileRequest(msg.getParam(0));
            case SyncProtocol.CMD_FILE_DATA -> syncCoordinator.handleIncomingFileData(msg);
            case SyncProtocol.CMD_DELTA_SIG_REQ ->
                    syncCoordinator.handleDeltaSigRequest(List.of(msg.getParams()));
            case SyncProtocol.CMD_FILE_DELTA -> syncCoordinator.handleIncomingFileDelta(msg);
            case SyncProtocol.CMD_FILE_APPEND -> syncCoordinator.handleIncomingFileAppend(msg);
            case SyncProtocol.CMD_BASE_STALE -> syncCoordinator.handleIncomingBaseStale(msg);
            case SyncProtocol.CMD_CONFLICT_ADOPTED -> syncCoordinator.handleConflictAdopted(msg);
            case SyncProtocol.CMD_WRITE_FAILURES -> syncCoordinator.handleWriteFailures(msg);
            case SyncProtocol.CMD_BATCH_DATA -> {
                int expectedSize = msg.getParamAsInt(0);
                try {
                    syncCoordinator.handleIncomingBatchUnknownTotal(expectedSize);
                } catch (TransferCancelledException e) {
                    // A peer cancel is expected; log it benignly instead of raising an error.
                    // The stream was resynced, so also suppress the redundant CMD_CANCEL reset.
                    lastTransferCancelAtMillis = System.currentTimeMillis();
                    eventBus.post(new SyncEvent.LogEvent(e.getMessage()));
                } catch (IOException e) {
                    eventBus.post(
                            new SyncEvent.ErrorEvent("Batch receive failed: " + e.getMessage()));
                }
            }
            case SyncProtocol.CMD_DIRECTION_CHANGE -> {
                if (syncCoordinator.isSyncing() || protocol.isXmodemInProgress()) {
                    eventBus.post(
                            new SyncEvent.LogEvent(
                                    "Ignoring direction change during data transfer"));
                } else {
                    // handleDirectionChange fires the negotiated callback, which flushes any
                    // shared text queued while the session was un-negotiated. The optional second
                    // parameter is the peer's role epoch; a frame without one (older peer or a
                    // hand-injected frame) is unversioned and always accepted.
                    roleNegotiationService.handleDirectionChange(
                            msg.getParamAsBoolean(0), parseOptionalRoleEpoch(msg.getParam(1)));
                }
            }
            case SyncProtocol.CMD_SYNC_COMPLETE -> syncCoordinator.handleSyncComplete();
            case SyncProtocol.CMD_ERROR -> {
                syncCoordinator.cancelOngoingSync();
                eventBus.post(new SyncEvent.ErrorEvent("Remote error: " + msg.getParam(0)));
            }
            case SyncProtocol.CMD_CANCEL -> {
                long sinceCancel = System.currentTimeMillis() - lastTransferCancelAtMillis;
                if (sinceCancel >= 0 && sinceCancel < CANCEL_RESET_SUPPRESS_WINDOW_MS) {
                    // The transfer was already aborted via the CAN signal and the stream
                    // resynced; this redundant control-plane cancel needs no further action.
                    eventBus.post(new SyncEvent.LogEvent("Remote cancelled transfer"));
                } else {
                    // The peer cancelled outside a CAN-aborted transfer (e.g. during a manifest
                    // exchange). Clear local sync state benignly and drop stale transfer bytes;
                    // the link, listener and negotiated role stay as they were.
                    eventBus.post(new SyncEvent.LogEvent("Remote cancelled sync"));
                    syncCoordinator.cancelOngoingSync();
                    eventBus.post(new SyncEvent.SyncCancelledEvent());
                    try {
                        protocol.clearInputBuffer();
                    } catch (IOException ignored) {
                        // Stale bytes are also skipped by the frame resync on the next read.
                    }
                }
            }
            case SyncProtocol.CMD_HEARTBEAT -> {
                // Echo an ACK so the peer's liveness flips on this frame instead of waiting up
                // to HEARTBEAT_INTERVAL_MS for our next periodic heartbeat.
                protocol.sendHeartbeatAck();
                connectionService.handleHeartbeat();
            }
            case SyncProtocol.CMD_HEARTBEAT_ACK -> connectionService.handleHeartbeatAck();
            case SyncProtocol.CMD_DISCONNECT ->
                    // The remote side intentionally closed the connection; report the failure so
                    // markLost fires and onConnectionLost tears the link down.
                    connectionService.reportCommunicationFailure("Connection closed by remote");
            case SyncProtocol.CMD_ROLE_NEGOTIATE -> {
                long remotePriority = msg.getParamAsLong(0);
                long remoteTieBreaker = msg.getParamAsLong(1);
                roleNegotiationService.handleRoleNegotiate(
                        remotePriority, remoteTieBreaker, parseOptionalRoleEpoch(msg.getParam(2)));
            }
            case SyncProtocol.CMD_FILE_DELETE -> syncCoordinator.handleFileDelete(msg.getParam(0));
            case SyncProtocol.CMD_FILE_RENAME -> syncCoordinator.handleFileRename(msg);
            case SyncProtocol.CMD_RENAME_REJECTED ->
                    // A rename answer is consumed by the blocking sendFileRename wait that asked
                    // for it (the listener loop is paused during that exchange). A frame observed
                    // here is a late answer with no waiting caller: log it and move on.
                    eventBus.post(
                            new SyncEvent.LogEvent(
                                    "Remote rejected a rename ("
                                            + msg.getParam(0)
                                            + " -> "
                                            + msg.getParam(1)
                                            + "): "
                                            + msg.getParam(2)));
            case SyncProtocol.CMD_MKDIR -> syncCoordinator.handleMkdir(msg.getParam(0));
            case SyncProtocol.CMD_RMDIR -> syncCoordinator.handleRmdir(msg.getParam(0));
            case SyncProtocol.CMD_SHARED_TEXT -> {
                if (msg.getParams().length >= 2) {
                    sharedTextService.handleIncomingSharedText(
                            msg.getParamAsLong(0), msg.getParam(1), msg.getParamAsBoolean(2));
                } else {
                    sharedTextService.handleIncomingSharedText(msg.getParam(0));
                }
            }
            case SyncProtocol.CMD_SHARED_TEXT_DATA -> {
                if (msg.getParams().length >= 3) {
                    sharedTextService.handleIncomingSharedTextData(
                            msg.getParamAsLong(0),
                            msg.getParamAsBoolean(1),
                            msg.getParamAsInt(2),
                            msg.getParamAsBoolean(3));
                } else {
                    eventBus.post(new SyncEvent.ErrorEvent("Invalid shared text data message"));
                }
            }
            case SyncProtocol.CMD_DROP_FILE -> fileDropService.handleIncomingDropFile(msg);
            default -> {}
        }
    }

    private void ensureExecutor() {
        if (executor == null || executor.isShutdown()) {
            ScheduledThreadPoolExecutor exec =
                    new ScheduledThreadPoolExecutor(
                            4,
                            runnable -> {
                                Thread t = new Thread(runnable);
                                t.setName("FileSync-" + threadIdGenerator.incrementAndGet());
                                t.setDaemon(true);
                                return t;
                            });
            exec.setRemoveOnCancelPolicy(true);
            this.executor = exec;
        }
    }

    private void shutdownExecutor() {
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    private void onConnectionRestored() {
        roleNegotiationService.sendRoleNegotiation();
    }

    private void onConnectionLost() {
        if (syncCancelInProgress.get()) {
            return;
        }
        // Whether the link was lost to an unplugged COM adapter, a cable fault, or a remote
        // failure, we tear down immediately: no auto-reconnect is attempted, and the UI returns
        // to the initial disconnected state (the ConnectionEvent(false) posted by markLost
        // drives that transition).
        resetSyncStateForLinkTransition(false);
        // Mirror the user-cancel path (cancelSync) so the lingering sync worker's blocking read
        // unwinds promptly instead of lingering past the user's reconnect; the interrupt-driven
        // IOException surfaces as a cancellation. No peer CAN notification here — the link is
        // already dead.
        syncCoordinator.interruptOngoingSync();
        stopListening();
    }

    private void resetSyncStateForLinkTransition(boolean clearBufferedText) {
        if (syncing.get()) {
            syncCoordinator.cancelOngoingSync();
        }
        roleNegotiationService.resetForReconnect();
        if (clearBufferedText) {
            sharedTextService.clearPendingSharedText();
        }
    }

    private boolean tryAcquireProtocolExchangeGate() {
        protocol.lockWire();
        try {
            if (protocol.isXmodemInProgress() || fileDropService.isTransferInProgress()) {
                return false;
            }
            senderBlockingProtocolExchange.set(true);
            return true;
        } finally {
            protocol.unlockWire();
        }
    }

    private void releaseProtocolExchangeGate() {
        senderBlockingProtocolExchange.set(false);
    }

    private void flushSharedTextIfIdleAfterExchange() {
        if (!syncing.get()) {
            sharedTextService.flushIfIdle();
        }
    }

    private boolean isProtocolExchangeBusy() {
        return protocol.isXmodemInProgress() || senderBlockingProtocolExchange.get();
    }
}
