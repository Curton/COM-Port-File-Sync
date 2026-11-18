package com.filesync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.table.DefaultTableModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The right-click "Delete" action: which rows offer it, what it trashes, and its failure path. */
class SyncPreviewRendererDeleteTest {

    @TempDir Path tempDir;

    private static SyncPreviewRow row(SyncPreviewOperationType type, String path) {
        return new SyncPreviewRow(type, path, "1 B", 1L);
    }

    private static JMenuItem deleteItem(JPopupMenu popup) {
        assertEquals(2, popup.getComponentCount(), "Ignore must stay first, Delete below it");
        return (JMenuItem) popup.getComponent(1);
    }

    @Test
    void deleteSitsBelowIgnoreOnlyForRowsWithARealLocalFile() throws IOException {
        Path local = tempDir.resolve("docs/a.txt");
        Files.createDirectories(local.getParent());
        Files.writeString(local, "data");
        SyncPreviewRenderer renderer = renderer(new ArrayList<>(), new ArrayList<>());
        renderer.setPreviewSyncFolder(tempDir.toFile());
        List<SyncPreviewRow> rows =
                new ArrayList<>(
                        List.of(
                                row(SyncPreviewOperationType.NEW, "docs/a.txt"),
                                row(SyncPreviewOperationType.DELETE_FILE, "remote-only.txt"),
                                row(SyncPreviewOperationType.CREATE_DIR, "empty")));
        DefaultTableModel model = renderer.createSyncPreviewTableModel(rows);

        JPopupMenu transferPopup = renderer.buildIgnorePopup(rows.get(0), model, rows);
        assertEquals(
                "Ignore (add to .filesyncignore)",
                ((JMenuItem) transferPopup.getComponent(0)).getText());
        assertEquals("Delete (move to Recycle Bin)", deleteItem(transferPopup).getText());

        assertEquals(
                1,
                renderer.buildIgnorePopup(rows.get(1), model, rows).getComponentCount(),
                "A remote-only deletion has no local file to trash");
        assertEquals(
                1,
                renderer.buildIgnorePopup(rows.get(2), model, rows).getComponentCount(),
                "Directory rows never offer Delete");
    }

    @Test
    void deleteMovesTheLocalFileAndDropsTheRow() throws IOException {
        Path local = tempDir.resolve("docs/a.txt");
        Files.createDirectories(local.getParent());
        Files.writeString(local, "data");
        List<File> trashed = new ArrayList<>();
        List<String> log = new ArrayList<>();
        SyncPreviewRenderer renderer = renderer(trashed, log);
        renderer.setPreviewSyncFolder(tempDir.toFile());
        List<SyncPreviewRow> rows =
                new ArrayList<>(
                        List.of(
                                row(SyncPreviewOperationType.MODIFIED, "docs/a.txt"),
                                row(SyncPreviewOperationType.NEW, "docs/b.txt")));
        DefaultTableModel model = renderer.createSyncPreviewTableModel(rows);

        deleteItem(renderer.buildIgnorePopup(rows.get(0), model, rows)).doClick();

        assertEquals(1, trashed.size());
        assertEquals(local.toFile().getAbsolutePath(), trashed.get(0).getAbsolutePath());
        assertEquals(1, rows.size(), "The row must leave the preview so Start Sync skips it");
        assertEquals("docs/b.txt", rows.get(0).getPath());
        assertEquals(rows.size(), model.getRowCount());
        assertTrue(log.stream().anyMatch(line -> line.contains("Moved to Recycle Bin")));
    }

    @Test
    void renameRowTrashesTheOldLocalPath() throws IOException {
        Path oldPath = tempDir.resolve("old.txt");
        Files.writeString(oldPath, "data");
        List<File> trashed = new ArrayList<>();
        SyncPreviewRenderer renderer = renderer(trashed, new ArrayList<>());
        renderer.setPreviewSyncFolder(tempDir.toFile());
        SyncPreviewRow rename =
                new SyncPreviewRow(
                        SyncPreviewOperationType.RENAME, "new.txt", "old.txt", "1 B", 1L, null);
        List<SyncPreviewRow> rows = new ArrayList<>(List.of(rename));
        DefaultTableModel model = renderer.createSyncPreviewTableModel(rows);

        deleteItem(renderer.buildIgnorePopup(rename, model, rows)).doClick();

        assertEquals(1, trashed.size());
        assertEquals(oldPath.toFile().getAbsolutePath(), trashed.get(0).getAbsolutePath());
        assertTrue(rows.isEmpty(), "With its source gone there is no rename left to perform");
    }

    @Test
    void aFailedTrashKeepsTheRowAndReportsTheError() throws IOException {
        Path local = tempDir.resolve("locked.txt");
        Files.writeString(local, "data");
        List<String> log = new ArrayList<>();
        SyncPreviewRenderer renderer = renderer(new ArrayList<>(), log);
        renderer.setTrashMover(
                file -> {
                    throw new IOException("access denied");
                });
        renderer.setPreviewSyncFolder(tempDir.toFile());
        List<SyncPreviewRow> rows =
                new ArrayList<>(List.of(row(SyncPreviewOperationType.NEW, "locked.txt")));
        DefaultTableModel model = renderer.createSyncPreviewTableModel(rows);

        deleteItem(renderer.buildIgnorePopup(rows.get(0), model, rows)).doClick();

        assertEquals(1, rows.size(), "A failed move must not hide the file from the session");
        assertEquals(1, model.getRowCount());
        assertTrue(log.stream().anyMatch(line -> line.contains("access denied")));
    }

    @Test
    void onlyExistingFilesInsideTheSyncFolderAreEligible() throws IOException {
        Files.createDirectory(tempDir.resolve("sub"));
        SyncPreviewRenderer renderer = renderer(new ArrayList<>(), new ArrayList<>());
        renderer.setPreviewSyncFolder(tempDir.toFile());

        assertNull(renderer.localFileFor(row(SyncPreviewOperationType.NEW, "missing.txt")));
        assertNull(renderer.localFileFor(row(SyncPreviewOperationType.NEW, "sub")));
        assertNull(renderer.localFileFor(row(SyncPreviewOperationType.NEW, "../outside.txt")));
        assertNull(renderer.localFileFor(row(SyncPreviewOperationType.NEW, "/absolute.txt")));
        assertNull(renderer.localFileFor(row(SyncPreviewOperationType.DELETE_FILE, "sub")));

        Files.writeString(tempDir.resolve("present.txt"), "data");
        assertNotNull(renderer.localFileFor(row(SyncPreviewOperationType.CONFLICT, "present.txt")));

        SyncPreviewRenderer withoutFolder = renderer(new ArrayList<>(), new ArrayList<>());
        assertNull(withoutFolder.localFileFor(row(SyncPreviewOperationType.NEW, "present.txt")));
    }

    private static SyncPreviewRenderer renderer(List<File> trashed, List<String> log) {
        SyncPreviewRenderer renderer = new SyncPreviewRenderer(null, null, log::add);
        renderer.setTrashMover(trashed::add);
        return renderer;
    }
}
