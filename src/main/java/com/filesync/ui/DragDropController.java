package com.filesync.ui;

import com.filesync.sync.FileSyncManager;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetAdapter;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.dnd.DropTargetEvent;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TooManyListenersException;
import javax.swing.JComponent;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;

/**
 * Drag-and-drop handling for incoming dropped files.
 *
 * <p>{@link TransferHandler#importData} runs on the event dispatch thread, so it must not touch the
 * dropped paths at all. Every {@link File#exists()}/{@code isFile()}/{@code isDirectory()} is a
 * native call, and for a drag out of a network share or a cloud-synced/placeholder folder that call
 * can block for the SMB or cloud-filter timeout (tens of seconds, occasionally indefinitely when
 * the provider is wedged). While it blocks, the whole window stops repainting and every queued log
 * line waits behind it — the intermittent "the app hangs completely when I drop a file" symptom.
 * The drop callback therefore only extracts the file list and the in-memory connection flags;
 * validation, packing and the transfer itself run on a worker thread.
 */
public class DragDropController {
    private static final String DROP_HINT_TEXT = "Drop files or folders to send to remote";

    private final JComponent dropTarget;
    private final MainFrameComponents components;
    private final FileSyncManager syncManager;
    private final MainFrameState state;
    private final LogController logController;
    private String progressBarTextBeforeDrop;

    /** Last hint state requested; EDT-confined along with {@link #progressBarTextBeforeDrop}. */
    private volatile boolean dropHintRequested;

    public DragDropController(
            JComponent dropTarget,
            MainFrameComponents components,
            FileSyncManager syncManager,
            MainFrameState state,
            LogController logController) {
        this.dropTarget = dropTarget;
        this.components = components;
        this.syncManager = syncManager;
        this.state = state;
        this.logController = logController;
    }

    public void setupDragAndDrop() {
        dropTarget.setTransferHandler(
                new TransferHandler() {
                    @Override
                    public boolean canImport(TransferSupport support) {
                        boolean canImport =
                                support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
                        setDropHint(canImport);
                        return canImport;
                    }

                    @SuppressWarnings("unchecked")
                    @Override
                    public boolean importData(TransferSupport support) {
                        // Do not re-run canImport here: it would arm the drop hint again right
                        // after the clear below, leaving it on the progress bar after the drop.
                        clearDropHint();
                        if (!support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                            logController.log("Please drop files or folders to send.");
                            return false;
                        }

                        List<File> droppedFiles;
                        try {
                            droppedFiles =
                                    (List<File>)
                                            support.getTransferable()
                                                    .getTransferData(DataFlavor.javaFileListFlavor);
                        } catch (UnsupportedFlavorException ex) {
                            logController.log(
                                    "Cannot handle dropped item: unsupported data flavor");
                            return false;
                        } catch (IOException ex) {
                            logController.log("Failed to process dropped item: " + ex.getMessage());
                            return false;
                        }
                        return handleDroppedFiles(droppedFiles);
                    }
                });
        installDragExitHintReset(dropTarget.getDropTarget());
    }

    /**
     * Restores the progress-bar text when a drag leaves the component without a drop.
     *
     * <p>A {@link TransferHandler} is consulted on drag-enter/over ({@link
     * TransferHandler#canImport}) and on drop ({@link TransferHandler#importData}) only; Swing
     * never tells it that the drag left the component (pointer dragged out of the window, Escape
     * pressed, drag cancelled), so the hint armed by {@code canImport} would stay on the progress
     * bar forever. {@code setTransferHandler} installs Swing's {@code SwingDropTarget}, whose
     * {@code addDropTargetListener} accepts extra listeners next to the handler's own one and
     * multicasts {@code dragExit} to them.
     *
     * <p>Package-private and parameterized so the hook can be tested with a stand-in target:
     * headless runs (including the test JVM) never create a real {@code DropTarget}.
     */
    void installDragExitHintReset(DropTarget target) {
        if (target == null) {
            return;
        }
        try {
            target.addDropTargetListener(
                    new DropTargetAdapter() {
                        @Override
                        public void dragExit(DropTargetEvent dte) {
                            clearDropHint();
                        }

                        @Override
                        public void drop(DropTargetDropEvent dtde) {
                            // Swing also dispatches the drop to extra listeners; importData has
                            // already cleared the hint by then.
                        }
                    });
        } catch (TooManyListenersException ex) {
            logController.log("Cannot clear drop hint on drag exit: " + ex.getMessage());
        }
    }

    /**
     * Accepts a drop on the EDT. Only the in-memory connection gates are checked here (volatile
     * reads and atomics); the dropped paths are not touched — see {@link #sendDroppedItems}.
     */
    private boolean handleDroppedFiles(List<File> droppedFiles) {
        if (droppedFiles == null || droppedFiles.isEmpty()) {
            logController.log("No dropped files found");
            return false;
        }

        if (!state.isConnected() || !syncManager.isConnectionAlive()) {
            logController.log("Cannot send dropped items: not connected");
            return false;
        }
        if (syncManager.isTransferBusy()) {
            logController.log("Cannot send dropped items while a transfer is in progress");
            return false;
        }

        List<File> items = new ArrayList<>(droppedFiles.size());
        for (File file : droppedFiles) {
            if (file != null) {
                items.add(file);
            }
        }
        if (items.isEmpty()) {
            logController.log("No droppable files or folders found");
            return false;
        }

        Thread sender = new Thread(() -> sendDroppedItems(items), "DroppedFileSender");
        // A stat stuck in a dead network provider must not keep the JVM alive after the window
        // closes; the transfer itself owns the link either way.
        sender.setDaemon(true);
        sender.start();
        return true;
    }

    /**
     * Worker half of a drop: validates the paths off the EDT and hands them to the drop service.
     */
    private void sendDroppedItems(List<File> droppedFiles) {
        try {
            List<File> validItems = new ArrayList<>();
            for (File item : droppedFiles) {
                if (item.exists() && (item.isFile() || item.isDirectory())) {
                    validItems.add(item);
                } else {
                    logController.log(
                            "Skipping dropped item (not a file or folder): " + item.getName());
                }
            }
            if (validItems.isEmpty()) {
                logController.log("No droppable files or folders found");
                return;
            }

            if (validItems.size() == 1 && validItems.get(0).isFile()) {
                File droppedFile = validItems.get(0);
                logController.log("Sending dropped file: " + droppedFile.getAbsolutePath());
                syncManager.sendDropFile(droppedFile);
                return;
            }

            // Several items, or at least one folder: one packed archive transfer; the peer
            // unpacks it into a folder under its Downloads directory.
            logController.log(
                    "Sending "
                            + validItems.size()
                            + " dropped item(s) (folders are packed into an archive)");
            syncManager.sendDropFiles(validItems);
        } catch (RuntimeException ex) {
            // Dropped paths can fail in ways the drop service never sees (a SecurityException
            // from a protected folder, a provider error from a disconnected drive); this worker
            // is the last place that can report it.
            logController.log("Failed to process dropped items: " + ex.getMessage());
        }
    }

    /**
     * Arms or clears the progress-bar hint. Called on every drag-enter/drag-over event, so the
     * requested state is compared first: only a transition queues an EDT task instead of flooding
     * the queue with one repaint per mouse move.
     */
    private void setDropHint(boolean active) {
        if (dropHintRequested == active) {
            return;
        }
        dropHintRequested = active;
        SwingUtilities.invokeLater(() -> applyDropHint(active));
    }

    private void clearDropHint() {
        setDropHint(false);
    }

    /** EDT-only: swaps the progress-bar text on a hint transition. */
    private void applyDropHint(boolean active) {
        JProgressBar progressBar = components.getProgressBar();
        if (active) {
            progressBarTextBeforeDrop = progressBar.getString();
            progressBar.setString(DROP_HINT_TEXT);
            return;
        }
        // Restore only when the bar still shows the hint: a transfer's progress text (or the
        // Ready reset after a previous transfer) may have taken the bar over in the meantime.
        if (DROP_HINT_TEXT.equals(progressBar.getString())) {
            progressBar.setString(progressBarTextBeforeDrop);
        }
        progressBarTextBeforeDrop = null;
    }
}
