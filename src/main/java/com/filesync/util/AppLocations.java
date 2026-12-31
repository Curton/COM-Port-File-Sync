package com.filesync.util;

import java.io.File;

/**
 * Filesystem locations for the data the application keeps outside its sync folder. The manifest and
 * signature caches already live under {@code ~/.filesync}; per-session diagnostics belong beside
 * them, in {@code ~/.filesync/logs}.
 */
public final class AppLocations {

    private static final String DATA_DIR_NAME = ".filesync";

    private AppLocations() {}

    /** The application's private data directory ({@code ~/.filesync}). */
    public static File dataDir() {
        return new File(System.getProperty("user.home"), DATA_DIR_NAME);
    }

    /** Directory holding the automatically saved session logs. */
    public static File logsDir() {
        return new File(dataDir(), "logs");
    }

    /** Lock file held by the active GUI instance to prevent multiple windows. */
    public static File lockFile() {
        return new File(dataDir(), "app.lock");
    }
}
