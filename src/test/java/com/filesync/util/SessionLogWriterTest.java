package com.filesync.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionLogWriterTest {

    @TempDir Path tempDir;

    @Test
    void sessionLogsLiveUnderTheApplicationDataDirectory() {
        assertEquals(
                new File(AppLocations.dataDir(), "logs"),
                AppLocations.logsDir(),
                "session logs belong beside the other per-user state");
    }

    @Test
    void writesEveryLineAndFlushesItImmediately() throws Exception {
        SessionLogWriter writer = new SessionLogWriter(tempDir.toFile());
        writer.append("one\n");
        writer.append("two");

        File file = writer.file();
        assertNotNull(file, "the first append must create the session file");
        assertEquals("one\ntwo\n", Files.readString(file.toPath(), StandardCharsets.UTF_8));
        writer.close();
    }

    @Test
    void keepsOnlyTheNewestSessionFiles() throws Exception {
        File dir = tempDir.toFile();
        for (int i = 0; i < 12; i++) {
            File old = new File(dir, "session-20200101-0000" + i + "-000.log");
            assertTrue(old.createNewFile());
            assertTrue(old.setLastModified(1_000L * i));
        }

        SessionLogWriter writer = new SessionLogWriter(dir);
        writer.append("new\n");
        File created = writer.file();
        writer.close();

        List<String> names;
        try (var stream = Files.list(dir.toPath())) {
            names = stream.map(p -> p.getFileName().toString()).collect(Collectors.toList());
        }
        assertEquals(10, names.size(), "newest 10 sessions must survive: " + names);
        assertFalse(names.contains("session-20200101-00000-000.log"));
        assertFalse(names.contains("session-20200101-00001-000.log"));
        assertFalse(names.contains("session-20200101-00002-000.log"));
        assertTrue(names.contains("session-20200101-000011-000.log"));
        assertNotNull(created);
        assertTrue(
                names.contains(created.getName()), "the new session log must be present: " + names);
    }

    @Test
    void anUnusableDirectoryOnlyDisablesTheWriter() throws Exception {
        Path notADirectory = tempDir.resolve("plain-file");
        Files.writeString(notADirectory, "keep me", StandardCharsets.UTF_8);

        SessionLogWriter writer = new SessionLogWriter(notADirectory.toFile());
        writer.append("discarded\n");
        writer.close();

        assertNull(writer.file());
        assertEquals("keep me", Files.readString(notADirectory, StandardCharsets.UTF_8));
    }

    @Test
    void appendAfterCloseIsIgnoredAndDoesNotReopenAFile() throws Exception {
        SessionLogWriter writer = new SessionLogWriter(tempDir.toFile());
        writer.append("before close\n");
        File created = writer.file();
        assertNotNull(created);
        writer.close();

        writer.append("after close\n");

        assertEquals("before close\n", Files.readString(created.toPath(), StandardCharsets.UTF_8));
        try (var stream = Files.list(tempDir)) {
            assertEquals(1, stream.count(), "closing must not allow a second session file");
        }
    }

    @Test
    void nullDirectoryAndNullLinesLeaveTheWriterDisabled() {
        SessionLogWriter writer = new SessionLogWriter(null);
        writer.append("line\n");
        assertNull(writer.file(), "a null log directory can never open a session file");
        writer.close();

        SessionLogWriter normal = new SessionLogWriter(tempDir.toFile());
        normal.append(null);
        assertNull(normal.file(), "a null line must not create a session file");
        normal.close();
    }

    @Test
    void createsAMissingLogDirectoryOnFirstLine() throws Exception {
        File missing = tempDir.resolve("logs/nested").toFile();
        SessionLogWriter writer = new SessionLogWriter(missing);
        writer.append("hello\n");
        try {
            assertNotNull(writer.file());
            assertTrue(missing.isDirectory(), "the missing directory tree must be created");
        } finally {
            writer.close();
        }
    }

    @Test
    void unableToCreateLogDirectoryDisablesTheWriter() throws Exception {
        Path plainFile = tempDir.resolve("blocker");
        Files.writeString(plainFile, "file", StandardCharsets.UTF_8);
        // The directory does not exist and mkdirs() cannot create it below a regular file.
        File impossible = plainFile.resolve("logs").toFile();

        SessionLogWriter writer = new SessionLogWriter(impossible);
        writer.append("discarded\n");

        assertNull(writer.file());
        writer.close();
    }

    @Test
    void purgeIgnoresFilesThatOnlyPartlyMatchTheSessionName() throws Exception {
        File dir = tempDir.toFile();
        assertTrue(new File(dir, "other.log").createNewFile());
        assertTrue(new File(dir, "session-not-a-log.txt").createNewFile());
        assertTrue(new File(dir, "session-dir.log").mkdir());
        for (int i = 0; i < 11; i++) {
            File old = new File(dir, "session-20200101-0100" + i + "-000.log");
            assertTrue(old.createNewFile());
            assertTrue(old.setLastModified(2_000L * i));
        }

        SessionLogWriter writer = new SessionLogWriter(dir);
        writer.append("new\n");
        File created = writer.file();
        writer.close();

        assertNotNull(created);
        assertTrue(new File(dir, "other.log").exists(), "non-session files are never purged");
        assertTrue(new File(dir, "session-not-a-log.txt").exists());
        assertTrue(new File(dir, "session-dir.log").isDirectory());
        assertFalse(new File(dir, "session-20200101-01000-000.log").exists());
        assertTrue(new File(dir, "session-20200101-01002-000.log").exists());
    }

    @Test
    void concurrentAppendsNeverInterleaveLines() throws Exception {
        SessionLogWriter writer = new SessionLogWriter(tempDir.toFile());
        int threads = 4;
        int perThread = 100;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int thread = t;
            Thread worker =
                    new Thread(
                            () -> {
                                try {
                                    start.await();
                                    for (int i = 0; i < perThread; i++) {
                                        writer.append("t" + thread + "-" + i + "\n");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                } finally {
                                    done.countDown();
                                }
                            });
            worker.start();
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        writer.close();

        List<String> lines = Files.readAllLines(writer.file().toPath(), StandardCharsets.UTF_8);
        assertEquals(threads * perThread, lines.size());
        for (String line : lines) {
            assertTrue(line.matches("t[0-3]-\\d{1,3}"), "torn line: " + line);
        }
        long distinct = IntStream.range(0, lines.size()).mapToObj(lines::get).distinct().count();
        assertEquals(lines.size(), distinct);
    }
}
