package com.filesync.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SingleInstanceLockTest {

    @TempDir Path tempDir;

    @Test
    void lockFileLivesUnderTheApplicationDataDirectory() {
        assertEquals(
                new File(AppLocations.dataDir(), "app.lock"),
                AppLocations.lockFile(),
                "single-instance lock belongs beside the other per-user state");
    }

    @Test
    void secondAcquireInSameJvmReturnsNullUntilReleased() throws Exception {
        File lockFile = tempDir.resolve("app.lock").toFile();

        SingleInstanceLock first = SingleInstanceLock.tryAcquire(lockFile);
        assertNotNull(first);
        assertTrue(lockFile.isFile());

        assertNull(SingleInstanceLock.tryAcquire(lockFile));

        first.close();
        first.close(); // idempotent

        try (SingleInstanceLock reacquired = SingleInstanceLock.tryAcquire(lockFile)) {
            assertNotNull(reacquired, "lock must be acquirable again after close()");
        }
        assertTrue(lockFile.exists(), "lock file must stay on disk to avoid inode races");
    }

    @Test
    void createsMissingParentDirectories() throws Exception {
        File nested = tempDir.resolve("nested/dir/app.lock").toFile();
        try (SingleInstanceLock lock = SingleInstanceLock.tryAcquire(nested)) {
            assertNotNull(lock);
            assertTrue(nested.isFile());
        }
    }

    @Test
    void rejectsNullOrUnwritableLockLocation() throws Exception {
        assertThrows(IOException.class, () -> SingleInstanceLock.tryAcquire(null));

        Path blocker = tempDir.resolve("plain-file");
        Files.writeString(blocker, "file", StandardCharsets.UTF_8);
        assertThrows(
                IOException.class,
                () -> SingleInstanceLock.tryAcquire(blocker.resolve("app.lock").toFile()));
    }

    @Test
    void blocksSecondJvmProcessWhileHeldAndAllowsItAfterRelease() throws Exception {
        File lockFile = tempDir.resolve("cross-jvm.lock").toFile();

        try (SingleInstanceLock held = SingleInstanceLock.tryAcquire(lockFile)) {
            assertNotNull(held);
            assertEquals(10, runLockProbe(lockFile), "child JVM must observe the lock as held");
        }

        assertEquals(
                0,
                runLockProbe(lockFile),
                "child JVM must acquire the lock once the first JVM releases it");
    }

    @Test
    void releasesLockWhenOwningProcessIsForciblyKilled() throws Exception {
        File lockFile = tempDir.resolve("killed.lock").toFile();
        Process holder = startLockHolder(lockFile);
        try {
            try (BufferedReader stdout =
                    new BufferedReader(
                            new InputStreamReader(
                                    holder.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals("LOCKED", stdout.readLine(), "holder JVM must report lock acquired");
            }
            assertNull(
                    SingleInstanceLock.tryAcquire(lockFile),
                    "parent JVM must not acquire the lock while the holder is alive");

            holder.destroyForcibly();
            assertTrue(holder.waitFor(15, TimeUnit.SECONDS), "holder JVM must exit when killed");
        } finally {
            holder.destroyForcibly();
        }

        // Windows can finish closing the terminated process's file-lock handle a few milliseconds
        // after waitFor() returns, so poll briefly instead of asserting on the first nanosecond.
        SingleInstanceLock reacquired = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reacquired == null && System.nanoTime() < deadline) {
            reacquired = SingleInstanceLock.tryAcquire(lockFile);
            if (reacquired == null) {
                Thread.sleep(10);
            }
        }
        try (SingleInstanceLock acquired = reacquired) {
            assertNotNull(acquired, "OS must release the lock after the owning process is killed");
        }
    }

    private static Process startLockHolder(File lockFile) throws IOException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        return new ProcessBuilder(
                        javaBin,
                        "-cp",
                        classpath,
                        LockHolder.class.getName(),
                        lockFile.getAbsolutePath())
                .redirectErrorStream(true)
                .start();
    }

    private static int runLockProbe(File lockFile) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        Process process =
                new ProcessBuilder(
                                javaBin,
                                "-cp",
                                classpath,
                                LockProbe.class.getName(),
                                lockFile.getAbsolutePath())
                        .redirectErrorStream(true)
                        .start();
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "lock probe JVM timed out");
        return process.exitValue();
    }

    /** Tiny standalone entry point invoked by the cross-JVM lock test. */
    public static final class LockProbe {
        private LockProbe() {}

        public static void main(String[] args) throws IOException {
            try (SingleInstanceLock lock = SingleInstanceLock.tryAcquire(new File(args[0]))) {
                System.exit(lock == null ? 10 : 0);
            }
        }
    }

    /** Holds a lock until terminated externally without running shutdown hooks or close(). */
    public static final class LockHolder {
        private LockHolder() {}

        public static void main(String[] args) throws Exception {
            SingleInstanceLock lock = SingleInstanceLock.tryAcquire(new File(args[0]));
            if (lock == null) {
                System.out.println("BUSY");
                System.out.flush();
                System.exit(10);
            }
            System.out.println("LOCKED");
            System.out.flush();
            Thread.sleep(60_000);
        }
    }
}
