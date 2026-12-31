package com.filesync.ui;

import com.filesync.AppVersion;
import com.filesync.config.SettingsManager;
import com.filesync.plugin.LinkPluginRegistry;
import com.filesync.serial.RoutingPortManager;
import com.filesync.serial.SerialPortManager;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.SyncEventListener;
import com.filesync.util.AppLocations;
import com.filesync.util.SessionLogWriter;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.WindowConstants;

/**
 * Main application window for COM Port File Sync. Provides UI orchestration and delegates UI
 * operations to specialized controllers.
 */
public class MainFrame extends JFrame {
    public static final String TITLE_PREFIX = "COM Port File Sync v";

    private final SettingsManager settings;
    private final SerialPortManager serialPort;
    private final FileSyncManager syncManager;
    private final com.filesync.sync.SyncEventBus eventBus;
    private final SyncEventListener eventBusListener;
    private final MainFrameState state;
    private final MainFrameComponents components;
    private final LogController logController;
    private final SessionLogWriter sessionLog;
    private final SettingsDialog settingsDialog;
    private final ConnectionController connectionController;
    private final FolderController folderController;
    private final SyncController syncController;
    private final SharedTextController sharedTextController;
    private final CombinedLogController combinedLogController;
    private final DragDropController dragDropController;
    private final JPanel mainPanel;

    public MainFrame() {
        settings = new SettingsManager();

        // Plugins are discovered once, before the port manager exists: the routing manager needs
        // to know which combo-box entries are endpoints rather than COM ports.
        LinkPluginRegistry pluginRegistry = LinkPluginRegistry.loadDefault();
        serialPort =
                new RoutingPortManager(
                        new SerialPortManager(
                                settings.getBaudRate(),
                                settings.getDataBits(),
                                settings.getStopBits(),
                                settings.getParity()),
                        pluginRegistry);
        syncManager = new FileSyncManager(serialPort, settings);
        eventBus = syncManager.getEventBus();

        state = new MainFrameState();
        components = new MainFrameComponents();
        logController = new LogController(components.getLogTextArea());
        logController.setSettingsManager(settings);
        // Every line shown in the UI is also appended to a per-run file under ~/.filesync/logs,
        // so a field failure (a transfer abort followed by a disconnect) can be diagnosed later.
        sessionLog = new SessionLogWriter(AppLocations.logsDir());
        logController.setSessionLog(sessionLog);
        settingsDialog = new SettingsDialog();

        syncController =
                new SyncController(this, components, syncManager, state, settings, logController);
        // Route git-selection outcomes into the main log: the preview dialog only surfaces them
        // in a small inline label, and failures must not be silent.
        SyncPreviewRenderer syncPreviewRenderer =
                new SyncPreviewRenderer(this, syncController, logController::log);
        syncController.setPreviewRenderer(syncPreviewRenderer);
        connectionController =
                new ConnectionController(
                        this,
                        components,
                        settings,
                        serialPort,
                        syncManager,
                        state,
                        logController,
                        syncController::updateSyncButtonState,
                        settingsDialog,
                        new PortListComposer(pluginRegistry));
        folderController =
                new FolderController(
                        components,
                        settings,
                        syncManager,
                        state,
                        logController,
                        syncController::updateSyncButtonState);
        sharedTextController =
                new SharedTextController(components, state, syncManager, settings, logController);
        combinedLogController =
                new CombinedLogController(
                        components, syncManager, folderController, settings, logController);
        // The remote peer requests this device's log via the serial listener thread; the
        // controller's buffer snapshot is safe to read from any thread (unlike the JTextArea).
        syncManager.setLogTextProvider(logController::getLogText);
        // TIME-SYNC marker requests (sent before a combined-log save) must write the marker into
        // the log mirror synchronously: the listener thread cannot wait for the EDT, and the marker
        // must be present before the requester fetches this device's log.
        syncManager.setLogMarkerSink(logController::logMarker);

        eventBusListener =
                new SyncEventBridge(
                                syncController,
                                logController,
                                sharedTextController,
                                folderController)
                        ::handleSyncEvent;
        mainPanel = components.createMainPanel();
        dragDropController =
                new DragDropController(mainPanel, components, syncManager, state, logController);

        String appVersion = AppVersion.get();
        setTitle(TITLE_PREFIX + appVersion);
        setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        setContentPane(mainPanel);
        components.configureFrame(this);

        // First log line: the combined-log merger pairs both peers' logs by timestamp, so the
        // build each side runs is visible side by side in the merged file.
        logController.log("COM Port File Sync v" + appVersion);
        File sessionLogFile = sessionLog.file();
        logController.log(
                "Session log: "
                        + (sessionLogFile != null
                                ? sessionLogFile.getAbsolutePath()
                                : "unavailable"));
        if (!pluginRegistry.isEmpty()) {
            logController.log("Loaded " + pluginRegistry.size() + " link plugin(s)");
        }

        initializeWorkflow();
    }

    private void initializeWorkflow() {
        eventBus.register(eventBusListener);

        syncController.initActionHandlers();
        connectionController.initEventHandlers(this::updateSettingsLabel);
        // Returning to the initial disconnected state rescans ports so a just-unplugged
        // adapter disappears from the combo box.
        syncController.setOnDisconnectedCallback(connectionController::refreshPorts);
        folderController.initEventHandlers();
        sharedTextController.initEventHandlers();
        combinedLogController.initEventHandlers();

        connectionController.refreshPorts();
        // Hot-plug detection: the list is rescanned off the EDT while the link is idle.
        connectionController.startPortPolling();
        loadSavedState();
        connectionController.attemptAutoConnectOnStartup();
        dragDropController.setupDragAndDrop();

        addWindowListener(
                new WindowAdapter() {
                    @Override
                    public void windowClosing(WindowEvent e) {
                        cleanup();
                    }
                });
    }

    private void loadSavedState() {
        String lastPort = settings.getLastPort();
        if (lastPort != null && !lastPort.isEmpty()) {
            MainFrameComponents.selectPortByName(components, lastPort);
        }

        folderController.loadFolderHistory();
        if (components.getFolderComboBox().getItemCount() > 0) {
            folderController.applyFolderSelection(
                    (String) components.getFolderComboBox().getItemAt(0), false);
        } else {
            folderController.applyFolderSelection(settings.getLastFolder(), false);
        }

        loadModeCheckBox(
                components.getStrictSyncCheckBox(),
                settings::isStrictSync,
                syncManager::setStrictSyncMode);
        loadModeCheckBox(
                components.getRespectGitignoreCheckBox(),
                settings::isRespectGitignore,
                syncManager::setRespectGitignoreMode);
        loadModeCheckBox(
                components.getFastModeCheckBox(), settings::isFastMode, syncManager::setFastMode);

        components.getSendToRemoteClipboardCheckBox().setSelected(settings.isSharedTextAutoCopy());

        syncController.updateRespectGitignoreState();
        syncController.applyDirection(state.isSender());
        updateSettingsLabel();
        syncController.updateSyncButtonState();
        components.getProgressBar().setString("Ready");
    }

    /** Restores a mode checkbox from settings and applies the loaded value to the manager. */
    private void loadModeCheckBox(
            JCheckBox box, BooleanSupplier readSetting, Consumer<Boolean> applyToManager) {
        boolean enabled = readSetting.getAsBoolean();
        box.setSelected(enabled);
        applyToManager.accept(enabled);
    }

    private void updateSettingsLabel() {
        components.setSettingsLabel(SettingsDialog.getSettingsString(settings));
    }

    private void cleanup() {
        connectionController.stopPortPolling();
        if (eventBus != null && eventBusListener != null) {
            eventBus.unregister(eventBusListener);
        }
        // Every line is flushed as it is written; the close only releases the file handle before
        // the teardown thread outlives the window.
        sessionLog.close();
        // Closing the port can wait on a driver whose read is parked, and the disconnect notice
        // can wait on a busy wire. Neither may block windowClosing(): that would make the window
        // itself impossible to close. The thread is a daemon, so EXIT_ON_CLOSE does not wait for
        // it.
        Thread teardown = new Thread(() -> syncManager.disconnect(true), "WindowCloseTeardown");
        teardown.setDaemon(true);
        teardown.start();
    }
}
