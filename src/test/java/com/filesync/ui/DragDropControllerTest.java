package com.filesync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.filesync.config.SettingsManager;
import com.filesync.serial.SerialPortManager;
import com.filesync.sync.FileSyncManager;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetListener;
import java.io.File;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

/**
 * The drop callback runs on the event dispatch thread, so it must never touch the dropped paths: a
 * stat on a network share or a suspended cloud-sync placeholder can block for the provider timeout
 * and freeze the whole window while it hangs (see {@link DragDropController}).
 */
class DragDropControllerTest {

    @Test
    @Timeout(30)
    void aDropReturnsBeforeTheDroppedFileIsStatted() throws Exception {
        BlockingFile dropped = new BlockingFile();
        BlockingDropSyncManager syncManager = new BlockingDropSyncManager();
        JPanel panel = new JPanel();
        DragDropController controller = controller(panel, syncManager);
        controller.setupDragAndDrop();
        TransferHandler handler = panel.getTransferHandler();
        TransferHandler.TransferSupport support = support(panel, dropped);

        AtomicBoolean accepted = new AtomicBoolean();
        CountDownLatch dropDone = new CountDownLatch(1);
        SwingUtilities.invokeLater(
                () -> {
                    accepted.set(handler.importData(support));
                    dropDone.countDown();
                });

        assertTrue(
                dropped.existsEntered.await(5, TimeUnit.SECONDS),
                "the dropped file must be validated on the worker thread");
        try {
            assertTrue(
                    dropDone.await(2, TimeUnit.SECONDS),
                    "the drop must return without waiting for the file stat to finish");
        } finally {
            // Always let the parked worker go, even when the assertion above fails.
            dropped.release.countDown();
        }
        assertTrue(accepted.get(), "the drop is accepted once it is handed to the worker");
        assertTrue(
                syncManager.sendEntered.await(5, TimeUnit.SECONDS),
                "the validated file is handed to the drop service");
    }

    @Test
    @Timeout(30)
    void aFinishedDropRestoresTheProgressBarText() throws Exception {
        BlockingDropSyncManager syncManager = new BlockingDropSyncManager();
        JPanel panel = new JPanel();
        MainFrameComponents components = new MainFrameComponents();
        DragDropController controller = controller(panel, components, syncManager);
        controller.setupDragAndDrop();
        TransferHandler handler = panel.getTransferHandler();
        TransferHandler.TransferSupport support = support(panel, new File("dropped.txt"));
        components.getProgressBar().setString("Ready");

        SwingUtilities.invokeAndWait(
                () -> {
                    handler.canImport(support);
                    handler.importData(support);
                });
        // The hint transitions are marshaled to the EDT; one more round trip flushes them.
        SwingUtilities.invokeAndWait(() -> {});

        assertEquals(
                "Ready",
                components.getProgressBar().getString(),
                "a finished drop must not leave the drop hint on the progress bar");
    }

    @Test
    @Timeout(30)
    void aDragLeavingWithoutDroppingRestoresTheProgressBarText() throws Exception {
        BlockingDropSyncManager syncManager = new BlockingDropSyncManager();
        JPanel panel = new JPanel();
        MainFrameComponents components = new MainFrameComponents();
        DragDropController controller = controller(panel, components, syncManager);
        controller.setupDragAndDrop();
        TransferHandler handler = panel.getTransferHandler();
        TransferHandler.TransferSupport support = support(panel, new File("dropped.txt"));
        components.getProgressBar().setString("Ready");

        // Headless runs never create a real DropTarget on the component, so wire the drag-exit
        // hook to a stand-in and drive the cancelled-drag path through the registered listener.
        DropTarget dropTarget = mock(DropTarget.class);
        controller.installDragExitHintReset(dropTarget);
        ArgumentCaptor<DropTargetListener> listener =
                ArgumentCaptor.forClass(DropTargetListener.class);
        verify(dropTarget).addDropTargetListener(listener.capture());

        SwingUtilities.invokeAndWait(() -> handler.canImport(support));
        // The hint transitions are marshaled to the EDT; one more round trip flushes them.
        SwingUtilities.invokeAndWait(() -> {});
        assertEquals(
                "Drop files or folders to send to remote",
                components.getProgressBar().getString(),
                "dragging files over the window must show the drop hint");

        SwingUtilities.invokeAndWait(() -> listener.getValue().dragExit(null));
        SwingUtilities.invokeAndWait(() -> {});
        assertEquals(
                "Ready",
                components.getProgressBar().getString(),
                "a drag leaving the window without a drop must restore the progress bar text");
    }

    private DragDropController controller(JPanel panel, BlockingDropSyncManager syncManager) {
        return controller(panel, new MainFrameComponents(), syncManager);
    }

    private DragDropController controller(
            JPanel panel, MainFrameComponents components, BlockingDropSyncManager syncManager) {
        MainFrameState state = new MainFrameState();
        state.setConnected(true);
        return new DragDropController(
                panel, components, syncManager, state, new LogController(new JTextArea()));
    }

    private TransferHandler.TransferSupport support(JPanel panel, File file) {
        Transferable transferable =
                new Transferable() {
                    @Override
                    public DataFlavor[] getTransferDataFlavors() {
                        return new DataFlavor[] {DataFlavor.javaFileListFlavor};
                    }

                    @Override
                    public boolean isDataFlavorSupported(DataFlavor flavor) {
                        return DataFlavor.javaFileListFlavor.equals(flavor);
                    }

                    @Override
                    public Object getTransferData(DataFlavor flavor) {
                        return List.of(file);
                    }
                };
        return new TransferHandler.TransferSupport(panel, transferable);
    }

    /** A dropped path whose existence check parks until the test releases it. */
    private static final class BlockingFile extends File {
        final CountDownLatch existsEntered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        private BlockingFile() {
            super("dropped.txt");
        }

        @Override
        public boolean exists() {
            existsEntered.countDown();
            try {
                release.await(25, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        }

        @Override
        public boolean isFile() {
            return true;
        }

        @Override
        public boolean isDirectory() {
            return false;
        }
    }

    /** Sync manager that records the drop hand-off instead of touching the serial link. */
    private static final class BlockingDropSyncManager extends FileSyncManager {
        final CountDownLatch sendEntered = new CountDownLatch(1);

        BlockingDropSyncManager() {
            super(new SerialPortManager(), new SettingsManager(true));
        }

        @Override
        public boolean isConnectionAlive() {
            return true;
        }

        @Override
        public void sendDropFile(File file) {
            sendEntered.countDown();
        }
    }
}
