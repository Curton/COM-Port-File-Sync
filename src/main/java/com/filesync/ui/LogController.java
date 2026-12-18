package com.filesync.ui;

import com.filesync.config.SettingsManager;
import com.filesync.util.SessionLogWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

/** Shared logging area controller. */
public class LogController {
    private static final int MAX_LOG_LINES = 10_000;
    private static final String DEBUG_PREFIX = "[DEBUG]";

    private final JTextArea logTextArea;
    private SettingsManager settings;
    private boolean debugModeEnabled;

    /**
     * Optional persistent sink for the same lines shown in the UI. Wired by {@code MainFrame} in
     * production; tests leave it null so they never write into the real {@code ~/.filesync}.
     */
    private SessionLogWriter sessionLog;

    /**
     * Mirror of the log document kept for thread-safe reads (e.g. by the remote peer's log request,
     * which runs on the serial listener thread and must not touch the JTextArea).
     */
    private final StringBuffer logBuffer = new StringBuffer();

    /**
     * Serialises buffer appends with their matching UI updates so the buffer, the document and the
     * pending EDT queue always carry lines in the same order.
     */
    private final Object logLock = new Object();

    public LogController(JTextArea logTextArea) {
        this.logTextArea = logTextArea;
    }

    public void setSessionLog(SessionLogWriter sessionLog) {
        this.sessionLog = sessionLog;
    }

    public void setSettingsManager(SettingsManager settings) {
        this.settings = settings;
        if (settings != null) {
            this.debugModeEnabled = settings.isDebugMode();
        }
    }

    public void setDebugMode(boolean enabled) {
        this.debugModeEnabled = enabled;
    }

    public boolean isDebugMode() {
        return debugModeEnabled;
    }

    public void log(String message) {
        if (!debugModeEnabled && message.contains(DEBUG_PREFIX)) {
            return;
        }
        emitLine(timestampedLine(message));
    }

    /**
     * Logs a line synchronously into the thread-safe log mirror and asynchronously into the UI.
     * Used by the serial listener thread when the remote peer requests a TIME-SYNC marker: the
     * marker must be visible in {@link #getLogText()} immediately, without waiting for the EDT.
     */
    public void logMarker(String message) {
        emitLine(timestampedLine(message));
    }

    /**
     * Appends the line to the mirror before queueing the UI update, with both steps in the same
     * critical section so concurrent {@code log}/{@code logMarker} callers cannot reorder the
     * mirror relative to the EDT queue (which would make the mirror diverge from the document,
     * especially once trimming starts deleting from the front).
     */
    private void emitLine(String line) {
        synchronized (logLock) {
            appendToSessionLog(line);
            appendToLogBuffer(line);
            SwingUtilities.invokeLater(() -> appendLineToUi(line));
        }
    }

    /**
     * Write on the caller thread rather than queueing onto the EDT, so background log traffic does
     * not push disk I/O onto the event-dispatch thread.
     */
    private void appendToSessionLog(String line) {
        if (sessionLog != null) {
            sessionLog.append(line);
        }
    }

    private static String timestampedLine(String message) {
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss");
        return "[" + sdf.format(new Date()) + "] " + message + "\n";
    }

    private void appendLineToUi(String line) {
        logTextArea.append(line);
        trimLogLinesIfNeeded();
        logTextArea.setCaretPosition(logTextArea.getDocument().getLength());
    }

    /** Snapshot of the current log text, safe to call from any thread. */
    public String getLogText() {
        return logBuffer.toString();
    }

    void appendToLogBuffer(String line) {
        logBuffer.append(line);
    }

    void trimLogBuffer(int charCount) {
        int toDelete = Math.min(Math.max(charCount, 0), logBuffer.length());
        if (toDelete > 0) {
            logBuffer.delete(0, toDelete);
        }
    }

    public void logDebug(String message) {
        if (debugModeEnabled) {
            log(DEBUG_PREFIX + " " + message);
        }
    }

    private void trimLogLinesIfNeeded() {
        try {
            int lineCount = logTextArea.getLineCount();
            if (lineCount <= MAX_LOG_LINES) {
                return;
            }

            int linesToTrim = lineCount - MAX_LOG_LINES;
            int endOffset = logTextArea.getLineEndOffset(linesToTrim - 1);
            logTextArea.getDocument().remove(0, endOffset);
            // The mirror is kept as the exact prefix-plus-pending-lines copy of the document, so
            // removing the same leading characters keeps getLogText() in lockstep with the UI.
            trimLogBuffer(endOffset);
        } catch (BadLocationException ex) {
            // Ignore trimming failure and keep all log lines.
        }
    }
}
