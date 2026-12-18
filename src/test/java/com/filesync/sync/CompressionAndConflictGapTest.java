package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fills remaining reachable branches in CompressionUtil and ConflictAnalyzer. */
class CompressionAndConflictGapTest {

    @TempDir Path tempDir;

    @Test
    void readPrefixRejectsFileThatShrankMidSample() throws Exception {
        File shortFile = tempDir.resolve("short.bin").toFile();
        Files.write(shortFile.toPath(), new byte[] {1, 2, 3});
        Method readPrefix =
                CompressionUtil.class.getDeclaredMethod("readPrefix", File.class, int.class);
        readPrefix.setAccessible(true);

        InvocationTargetException ex =
                assertThrows(
                        InvocationTargetException.class,
                        () -> readPrefix.invoke(null, shortFile, 10));
        assertTrue(ex.getCause() instanceof IOException);
        assertTrue(ex.getCause().getMessage().contains("File shrank while sampling"));
    }

    @Test
    void countingOutputStreamCountsSingleBytes() throws Exception {
        Class<?> cls = Class.forName("com.filesync.sync.CompressionUtil$CountingOutputStream");
        java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object stream = ctor.newInstance();
        Method write = cls.getDeclaredMethod("write", int.class);
        write.setAccessible(true);
        write.invoke(stream, 65);
        write.invoke(stream, 66);
        Method count = cls.getDeclaredMethod("count");
        count.setAccessible(true);
        assertEquals(2L, count.invoke(stream));
    }

    @Test
    void filterTrivialConflictsKeepsUnreadableTextConflict() {
        FileChangeDetector.FileInfo local = new FileChangeDetector.FileInfo("n.txt", 3, 1L, "m1");
        FileChangeDetector.FileInfo remote = new FileChangeDetector.FileInfo("n.txt", 4, 2L, "m2");
        ConflictInfo conflict = new ConflictInfo("n.txt", local, remote, false, null);
        List<ConflictInfo> conflicts = new ArrayList<>(List.of(conflict));

        ConflictAnalyzer.filterTrivialConflicts(conflicts);

        assertEquals(1, conflicts.size());
    }

    @Test
    void exemptPrefixShapedConflictsSkipsIncompleteOrUnverifiedEntries() {
        FileChangeDetector.FileInfo local = new FileChangeDetector.FileInfo("b.bin", 10, 1L, "lm");
        FileChangeDetector.FileInfo remoteNoHash =
                new FileChangeDetector.FileInfo("b.bin", 5, 1L, "");
        FileChangeDetector.FileInfo remoteHashed =
                new FileChangeDetector.FileInfo("b.bin", 5, 1L, "rm");

        List<ConflictInfo> conflicts =
                new ArrayList<>(
                        List.of(
                                new ConflictInfo("b.bin", null, remoteHashed, true, null),
                                new ConflictInfo("b.bin", local, null, true, null),
                                new ConflictInfo("b.bin", local, remoteNoHash, true, null)));

        Set<String> exempted =
                ConflictAnalyzer.exemptPrefixShapedConflicts(conflicts, tempDir.toFile());

        assertTrue(exempted.isEmpty());
        assertEquals(3, conflicts.size());
    }

    @Test
    void findPrefixShapedDeltaCandidatesSkipsUnverifiedAndShortFiles() throws Exception {
        FileChangeDetector.FileInfo noMd5 =
                new FileChangeDetector.FileInfo("empty-md5.bin", 5, 1L, "");
        FileChangeDetector.FileInfo zeroSize =
                new FileChangeDetector.FileInfo("zero-size.bin", 0, 1L, "abc");
        FileChangeDetector.FileInfo shortLocalEntry =
                new FileChangeDetector.FileInfo("short.bin", 10, 1L, "abc");
        FileChangeDetector.FileManifest manifest =
                new FileChangeDetector.FileManifest(
                        Map.of(
                                "empty-md5.bin", noMd5,
                                "zero-size.bin", zeroSize,
                                "short.bin", shortLocalEntry));

        File shortLocal = tempDir.resolve("short.bin").toFile();
        Files.writeString(shortLocal.toPath(), "tiny");

        Set<String> result =
                ConflictAnalyzer.findPrefixShapedDeltaCandidates(
                        Set.of("empty-md5.bin", "zero-size.bin", "short.bin", "absent.bin"),
                        manifest,
                        tempDir.toFile());

        assertTrue(result.isEmpty());
    }
}
