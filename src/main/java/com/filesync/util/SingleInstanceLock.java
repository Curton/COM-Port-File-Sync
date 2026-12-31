package com.filesync.util;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;

/**
 * Prevents multiple GUI instances from running concurrently by holding an exclusive OS file lock
 * for the lifetime of the JVM.
 *
 * <p>The lock file is intentionally left on disk when {@link #close()} runs: deleting it introduces
 * a race where two starting processes lock different inodes, and the OS kernel automatically
 * releases the lock when the owning process exits or crashes.
 */
public final class SingleInstanceLock implements AutoCloseable {

    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    private SingleInstanceLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Attempts to acquire an exclusive lock on {@code lockFile} without blocking.
     *
     * @return a held lock that the caller must release via {@link #close()}, or {@code null} if
     *     another instance (or another caller in this JVM) already holds the lock
     * @throws IOException if the lock directory cannot be created or the lock file cannot be opened
     */
    public static SingleInstanceLock tryAcquire(File lockFile) throws IOException {
        if (lockFile == null) {
            throw new IOException("lock file is null");
        }
        File parent = lockFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create lock directory " + parent);
        }
        FileChannel channel =
                FileChannel.open(
                        lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                closeQuietly(channel);
                return null;
            }
            return new SingleInstanceLock(channel, lock);
        } catch (OverlappingFileLockException e) {
            closeQuietly(channel);
            return null;
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel);
            throw e;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } catch (IOException ignored) {
            // Best-effort release; the OS drops the lock as the channel closes or the JVM exits.
        }
        closeQuietly(channel);
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // Nothing actionable during lock teardown.
        }
    }
}
