package com.filesync.util;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;

/**
 * Appends every log line the UI shows to a per-run file, so a field failure (a transfer that aborts
 * and a link that disconnects) can be diagnosed after the fact instead of relying on the user's
 * memory of the last visible line.
 *
 * <p>A new file is created lazily on the first line and named {@code
 * session-yyyyMMdd-HHmmss-SSS.log}; the newest {@value #KEEP_FILES} session files are kept. Appends
 * are synchronized and flushed per line: the log path is event-driven (a few lines per second at
 * most), and a failure to open or write the file disables this writer without affecting the UI log.
 */
public final class SessionLogWriter implements AutoCloseable {

    private static final int KEEP_FILES = 10;
    private static final String PREFIX = "session-";
    private static final String SUFFIX = ".log";

    private final File directory;
    private BufferedWriter writer;
    private File file;
    private boolean disabled;
    private boolean closed;

    public SessionLogWriter(File directory) {
        this.directory = directory;
    }

    /** Appends one already timestamped line; I/O failures only disable this writer. */
    public synchronized void append(String line) {
        if (disabled || closed || line == null) {
            return;
        }
        try {
            if (writer == null) {
                open();
            }
            writer.write(line);
            if (!line.endsWith("\n")) {
                writer.write('\n');
            }
            writer.flush();
        } catch (IOException e) {
            disabled = true;
        }
    }

    /** The current session file, or {@code null} before the first line or when logging is off. */
    public synchronized File file() {
        return file;
    }

    private void open() throws IOException {
        if (directory == null) {
            throw new IOException("log directory is null");
        }
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("cannot create log directory " + directory);
        }
        purgeOldSessions();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date());
        File candidate = new File(directory, PREFIX + stamp + SUFFIX);
        writer =
                Files.newBufferedWriter(
                        candidate.toPath(),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
        file = candidate;
    }

    /** Leaves room for the new file: at most {@code KEEP_FILES} session logs after creation. */
    private void purgeOldSessions() {
        File[] files =
                directory.listFiles(
                        file -> {
                            String name = file.getName();
                            return file.isFile()
                                    && name.startsWith(PREFIX)
                                    && name.endsWith(SUFFIX);
                        });
        if (files == null || files.length < KEEP_FILES) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        int toDelete = files.length - (KEEP_FILES - 1);
        for (int i = 0; i < toDelete; i++) {
            files[i].delete();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // The process is going away; the per-line flush already put the text on disk.
            }
            writer = null;
        }
    }
}
