package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SyncPreviewPlanTest {

    @Test
    void createFilteredPlanRetainsOnlySelectedOperations() {
        FileChangeDetector.FileInfo transferOne =
                new FileChangeDetector.FileInfo("docs/readme.txt", 120L, 0L, "md5-a");
        FileChangeDetector.FileInfo transferTwo =
                new FileChangeDetector.FileInfo("src/main.java", 80L, 0L, "md5-b");

        SyncPreviewPlan basePlan =
                new SyncPreviewPlan(
                        List.of(transferOne, transferTwo),
                        List.of("create/only-dir"),
                        List.of("delete/obsolete.txt"),
                        List.of("delete/old-dir"),
                        200L,
                        true);

        Set<String> selectedFilesToTransfer = new LinkedHashSet<>(List.of("docs/readme.txt"));
        Set<String> selectedEmptyDirsToCreate = new LinkedHashSet<>(List.of("create/only-dir"));
        Set<String> selectedFilesToDelete = new LinkedHashSet<>(List.of("delete/obsolete.txt"));
        Set<String> selectedEmptyDirsToDelete = new LinkedHashSet<>();

        SyncPreviewPlan filteredPlan =
                basePlan.createFilteredPlan(
                        selectedFilesToTransfer,
                        selectedEmptyDirsToCreate,
                        selectedFilesToDelete,
                        selectedEmptyDirsToDelete);

        assertEquals(1, filteredPlan.getFilesToTransfer().size());
        assertEquals("docs/readme.txt", filteredPlan.getFilesToTransfer().get(0).getPath());
        assertEquals(List.of("create/only-dir"), filteredPlan.getEmptyDirectoriesToCreate());
        assertEquals(List.of("delete/obsolete.txt"), filteredPlan.getFilesToDelete());
        assertTrue(filteredPlan.getEmptyDirectoriesToDelete().isEmpty());
        assertEquals(120L, filteredPlan.getTotalBytesToTransfer());
        assertEquals(3, filteredPlan.getTotalOperations());
        assertEquals(basePlan.isStrictSyncMode(), filteredPlan.isStrictSyncMode());
    }

    @Test
    void createFilteredPlanKeepsEverythingWhenSelectionSetsAreNull() {
        List<FileChangeDetector.FileInfo> transferList = new ArrayList<>();
        transferList.add(new FileChangeDetector.FileInfo("a.txt", 10L, 0L, "md5-a"));
        transferList.add(new FileChangeDetector.FileInfo("b.txt", 15L, 0L, "md5-b"));

        List<String> createDirList = List.of("dir1", "dir2");
        List<String> deleteFileList = List.of("delete/a.bin", "delete/b.bin");
        List<String> deleteDirList = List.of("empty/old");

        SyncPreviewPlan basePlan =
                new SyncPreviewPlan(
                        transferList, createDirList, deleteFileList, deleteDirList, 25L, false);

        SyncPreviewPlan filteredPlan = basePlan.createFilteredPlan(null, null, null, null);

        assertEquals(
                basePlan.getFilesToTransfer().size(), filteredPlan.getFilesToTransfer().size());
        assertEquals(
                basePlan.getEmptyDirectoriesToCreate().size(),
                filteredPlan.getEmptyDirectoriesToCreate().size());
        assertEquals(basePlan.getFilesToDelete().size(), filteredPlan.getFilesToDelete().size());
        assertEquals(
                basePlan.getEmptyDirectoriesToDelete().size(),
                filteredPlan.getEmptyDirectoriesToDelete().size());
        assertEquals(basePlan.getTotalBytesToTransfer(), filteredPlan.getTotalBytesToTransfer());
        assertEquals(basePlan.getTotalOperations(), filteredPlan.getTotalOperations());
    }

    @Test
    void createFilteredPlan_excludesSkippedAndKeepRemoteConflicts() {
        for (ConflictInfo.Resolution resolution :
                new ConflictInfo.Resolution[] {
                    ConflictInfo.Resolution.SKIP, ConflictInfo.Resolution.KEEP_REMOTE
                }) {
            FileChangeDetector.FileInfo transferOne =
                    new FileChangeDetector.FileInfo("keep.txt", 100L, 0L, "md5-a");
            FileChangeDetector.FileInfo conflictFile =
                    new FileChangeDetector.FileInfo("conflict.txt", 200L, 0L, "md5-b");

            ConflictInfo conflict =
                    new ConflictInfo(
                            "conflict.txt",
                            new FileChangeDetector.FileInfo("conflict.txt", 200L, 0L, "md5-b"),
                            new FileChangeDetector.FileInfo("conflict.txt", 200L, 0L, "md5-c"),
                            false,
                            "local".getBytes());
            conflict.setResolution(resolution);

            SyncPreviewPlan basePlan =
                    new SyncPreviewPlan(
                            List.of(transferOne, conflictFile),
                            List.of(),
                            List.of(),
                            List.of(),
                            300L,
                            false,
                            List.of(conflict));

            SyncPreviewPlan filteredPlan =
                    basePlan.createFilteredPlan(
                            Set.of("keep.txt", "conflict.txt"), Set.of(), Set.of(), Set.of());

            assertEquals(1, filteredPlan.getFilesToTransfer().size());
            assertEquals("keep.txt", filteredPlan.getFilesToTransfer().get(0).getPath());
            assertEquals(1, filteredPlan.getConflicts().size());
        }
    }

    @Test
    void createFilteredPlan_includesKeepLocalAndMergeConflicts() {
        for (ConflictInfo.Resolution resolution :
                new ConflictInfo.Resolution[] {
                    ConflictInfo.Resolution.KEEP_LOCAL, ConflictInfo.Resolution.MERGE
                }) {
            FileChangeDetector.FileInfo conflictFile =
                    new FileChangeDetector.FileInfo("merge.txt", 200L, 0L, "md5-a");

            ConflictInfo conflict =
                    new ConflictInfo(
                            "merge.txt",
                            new FileChangeDetector.FileInfo("merge.txt", 200L, 0L, "md5-a"),
                            new FileChangeDetector.FileInfo("merge.txt", 200L, 0L, "md5-b"),
                            false,
                            "local content".getBytes());
            conflict.setRemoteContent("remote content".getBytes());
            conflict.setMergedContent("merged content");
            conflict.setResolution(resolution);

            SyncPreviewPlan basePlan =
                    new SyncPreviewPlan(
                            List.of(conflictFile),
                            List.of(),
                            List.of(),
                            List.of(),
                            200L,
                            false,
                            List.of(conflict));

            SyncPreviewPlan filteredPlan =
                    basePlan.createFilteredPlan(Set.of("merge.txt"), Set.of(), Set.of(), Set.of());

            assertEquals(1, filteredPlan.getFilesToTransfer().size());
            assertEquals("merge.txt", filteredPlan.getFilesToTransfer().get(0).getPath());
            assertEquals(1, filteredPlan.getConflicts().size());
            assertEquals(resolution, filteredPlan.getConflicts().get(0).getResolution());
        }
    }

    @Test
    void createFilteredPlan_preservesConflictsInFilteredPlan() {
        FileChangeDetector.FileInfo fileOne =
                new FileChangeDetector.FileInfo("file1.txt", 100L, 0L, "md5-a");
        FileChangeDetector.FileInfo fileTwo =
                new FileChangeDetector.FileInfo("file2.txt", 150L, 0L, "md5-b");

        ConflictInfo conflict1 =
                new ConflictInfo(
                        "file1.txt",
                        new FileChangeDetector.FileInfo("file1.txt", 100L, 0L, "md5-a"),
                        new FileChangeDetector.FileInfo("file1.txt", 100L, 0L, "md5-x"),
                        false,
                        "content1".getBytes());
        conflict1.setResolution(ConflictInfo.Resolution.KEEP_LOCAL);

        ConflictInfo conflict2 =
                new ConflictInfo(
                        "file2.txt",
                        new FileChangeDetector.FileInfo("file2.txt", 150L, 0L, "md5-b"),
                        new FileChangeDetector.FileInfo("file2.txt", 150L, 0L, "md5-y"),
                        false,
                        "content2".getBytes());
        conflict2.setResolution(ConflictInfo.Resolution.SKIP);

        SyncPreviewPlan basePlan =
                new SyncPreviewPlan(
                        List.of(fileOne, fileTwo),
                        List.of(),
                        List.of(),
                        List.of(),
                        250L,
                        true,
                        List.of(conflict1, conflict2));

        // Select only file1 - only file1 should be in transfer list
        // but conflicts list is preserved as-is (not filtered)
        SyncPreviewPlan filteredPlan =
                basePlan.createFilteredPlan(Set.of("file1.txt"), Set.of(), Set.of(), Set.of());

        assertEquals(1, filteredPlan.getFilesToTransfer().size());
        assertEquals("file1.txt", filteredPlan.getFilesToTransfer().get(0).getPath());
        // Conflicts list is preserved unchanged - both conflicts remain
        assertEquals(2, filteredPlan.getConflicts().size());
        assertEquals("file1.txt", filteredPlan.getConflicts().get(0).getPath());
        assertEquals("file2.txt", filteredPlan.getConflicts().get(1).getPath());
    }

    @Test
    void hasConflict_returnsTrueForExistingConflict() {
        ConflictInfo conflict =
                new ConflictInfo(
                        "conflict.txt",
                        new FileChangeDetector.FileInfo("conflict.txt", 100, 0, "a"),
                        new FileChangeDetector.FileInfo("conflict.txt", 100, 0, "b"),
                        false,
                        null);

        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(), List.of(), List.of(), List.of(), 0L, false, List.of(conflict));

        assertTrue(plan.hasConflict("conflict.txt"));
        assertFalse(plan.hasConflict("nonexistent.txt"));
    }

    @Test
    void getConflict_returnsMatchingConflictOrNull() {
        ConflictInfo conflict =
                new ConflictInfo(
                        "path.txt",
                        new FileChangeDetector.FileInfo("path.txt", 50, 0, "x"),
                        new FileChangeDetector.FileInfo("path.txt", 50, 0, "y"),
                        false,
                        null);

        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(), List.of(), List.of(), List.of(), 0L, false, List.of(conflict));

        assertEquals(conflict, plan.getConflict("path.txt"));
        assertNull(plan.getConflict("missing.txt"));
    }

    @Test
    void getTotalOperations_countsAllLists() {
        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(new FileChangeDetector.FileInfo("a.txt", 10, 0, "a")),
                        List.of("dir1", "dir2"),
                        List.of("del1"),
                        List.of(),
                        10L,
                        false);

        assertEquals(
                4,
                plan.getTotalOperations(),
                "Should sum files + dirs to create + files to delete + dirs to delete");
    }

    @Test
    void deltaCandidatePathsDefaultToEmpty() {
        SyncPreviewPlan defaultPlan =
                new SyncPreviewPlan(
                        List.of(new FileChangeDetector.FileInfo("a.bin", 10, 0, "a")),
                        List.of(),
                        List.of(),
                        List.of(),
                        10L,
                        false);
        assertTrue(defaultPlan.getDeltaCandidatePaths().isEmpty());

        // deltaCandidatePaths == null exercises the null-guard fallback in the constructor.
        SyncPreviewPlan nullPlan =
                new SyncPreviewPlan(
                        List.of(new FileChangeDetector.FileInfo("a.bin", 10, 0, "a")),
                        List.of(),
                        List.of(),
                        List.of(),
                        10L,
                        false,
                        List.of(),
                        null);
        assertTrue(nullPlan.getDeltaCandidatePaths().isEmpty());

        // Candidates supplied by the caller are retained as-is.
        Set<String> candidates = new LinkedHashSet<>(List.of("x.bin", "y.bin"));
        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(
                                new FileChangeDetector.FileInfo("x.bin", 10, 0, "a"),
                                new FileChangeDetector.FileInfo("y.bin", 10, 0, "b")),
                        List.of(),
                        List.of(),
                        List.of(),
                        20L,
                        false,
                        List.of(),
                        candidates);
        assertEquals(Set.of("x.bin", "y.bin"), plan.getDeltaCandidatePaths());
    }

    @Test
    void createFilteredPlanIntersectsDeltaCandidatesWithSelection() {
        FileChangeDetector.FileInfo keep = new FileChangeDetector.FileInfo("keep.bin", 10, 0, "a");
        FileChangeDetector.FileInfo drop = new FileChangeDetector.FileInfo("drop.bin", 10, 0, "b");
        Set<String> candidates = new LinkedHashSet<>(List.of("keep.bin", "drop.bin"));
        SyncPreviewPlan basePlan =
                new SyncPreviewPlan(
                        List.of(keep, drop),
                        List.of(),
                        List.of(),
                        List.of(),
                        20L,
                        false,
                        List.of(),
                        candidates);

        SyncPreviewPlan filtered =
                basePlan.createFilteredPlan(
                        new LinkedHashSet<>(List.of("keep.bin", "drop.bin")), null, null, null);

        assertEquals(Set.of("keep.bin", "drop.bin"), filtered.getDeltaCandidatePaths());
    }

    @Test
    void filterDeltaCandidates_excludesFilesNotInCandidateSet() {
        // A filtered file that is not a delta candidate exercises the contains()==false branch.
        FileChangeDetector.FileInfo cand = new FileChangeDetector.FileInfo("cand.bin", 10, 0, "a");
        FileChangeDetector.FileInfo normal =
                new FileChangeDetector.FileInfo("normal.txt", 10, 0, "b");
        Set<String> candidates = new LinkedHashSet<>(List.of("cand.bin"));
        SyncPreviewPlan basePlan =
                new SyncPreviewPlan(
                        List.of(cand, normal),
                        List.of(),
                        List.of(),
                        List.of(),
                        20L,
                        false,
                        List.of(),
                        candidates);

        SyncPreviewPlan filtered =
                basePlan.createFilteredPlan(
                        new LinkedHashSet<>(List.of("cand.bin", "normal.txt")), null, null, null);

        assertEquals(Set.of("cand.bin"), filtered.getDeltaCandidatePaths());
    }

    @Test
    void fullConstructorAcceptsNullCollections() {
        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        null, null, null, null, 0L, false, null, null, null, null, null, null,
                        null);

        assertTrue(plan.getFilesToTransfer().isEmpty());
        assertTrue(plan.getEmptyDirectoriesToCreate().isEmpty());
        assertTrue(plan.getFilesToDelete().isEmpty());
        assertTrue(plan.getEmptyDirectoriesToDelete().isEmpty());
        assertTrue(plan.getConflicts().isEmpty());
        assertTrue(plan.getDeltaCandidatePaths().isEmpty());
        assertTrue(plan.getAppendResumablePaths().isEmpty());
        assertTrue(plan.getExistingRemotePaths().isEmpty());
        assertTrue(plan.getLocalFileInfos().isEmpty());
        assertTrue(plan.getRenames().isEmpty());
        assertEquals(0, plan.getTotalOperations());
    }

    @Test
    void createFilteredPlanWithNullRenameSelectionKeepsAllRenames() {
        FileChangeDetector.FileRename rename =
                new FileChangeDetector.FileRename("old.txt", "new.txt", 10L, 5L, "md5");
        FileChangeDetector.FileRename other =
                new FileChangeDetector.FileRename("a.txt", "b.txt", 10L, 5L, "md5");
        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        0L,
                        false,
                        List.of(),
                        Set.of(),
                        Set.of(),
                        Set.of(),
                        Map.of(),
                        Map.of(),
                        List.of(rename, other));

        SyncPreviewPlan all = plan.createFilteredPlan(Set.of(), Set.of(), Set.of(), Set.of(), null);
        assertEquals(2, all.getRenames().size());

        SyncPreviewPlan onlyNew =
                plan.createFilteredPlan(Set.of(), Set.of(), Set.of(), Set.of(), Set.of("new.txt"));
        assertEquals(List.of(rename), onlyNew.getRenames());

        SyncPreviewPlan noRenamesPlan =
                new SyncPreviewPlan(List.of(), List.of(), List.of(), List.of(), 0L, false);
        assertTrue(
                noRenamesPlan
                        .createFilteredPlan(
                                Set.of(), Set.of(), Set.of(), Set.of(), Set.of("new.txt"))
                        .getRenames()
                        .isEmpty());
    }

    @Test
    void createFilteredPlanWithNullSelectionStillDropsSkippedConflicts() {
        FileChangeDetector.FileInfo keep = new FileChangeDetector.FileInfo("keep.txt", 10, 0, "a");
        FileChangeDetector.FileInfo skip = new FileChangeDetector.FileInfo("skip.txt", 10, 0, "b");
        ConflictInfo conflict = new ConflictInfo("skip.txt", skip, skip, false, "x".getBytes());
        conflict.setResolution(ConflictInfo.Resolution.SKIP);
        SyncPreviewPlan plan =
                new SyncPreviewPlan(
                        List.of(keep, skip),
                        List.of(),
                        List.of(),
                        List.of(),
                        20L,
                        false,
                        List.of(conflict));

        SyncPreviewPlan filtered = plan.createFilteredPlan(null, null, null, null);

        assertEquals(List.of(keep), filtered.getFilesToTransfer());
    }
}
