package com.filesync.sync;

import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.filechooser.FileSystemView;

/**
 * Handles drag-and-drop file and folder transfer between peers: a lone file goes as a drop-file
 * transfer, while multiple items or folders are packed into an archive and unpacked in Downloads.
 */
public class FileDropService {

    private static final String WINDOWS_DOWNLOADS_GUID = "{374DE290-123F-4565-9164-39C4925E467B}";
    private static final String WINDOWS_USER_SHELL_FOLDERS_KEY =
            "HKCU\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders";

    private final SyncProtocol protocol;
    private final SyncEventBus eventBus;
    private final BooleanSupplier runningSupplier;
    private final BooleanSupplier connectionAliveSupplier;
    private final BooleanSupplier syncingSupplier;
    private final BooleanSupplier transferBusySupplier;
    // Drop transfers have no sync boundary to flush at, so a shared text queued while a drop
    // transfer ran would otherwise wait for an unrelated trigger (next sync or next queue).
    private final Runnable sharedTextFlushCallback;
    private final AtomicBoolean transferInProgress = new AtomicBoolean(false);
    // Platform inputs for the downloads-directory fallback chain. Instance fields so tests can
    // exercise another platform's path without mutating JVM-wide system properties: os.name in
    // particular is read and cached by JDK internals (e.g. the AWT font manager).
    String osName = System.getProperty("os.name", "");
    String homeDir = System.getProperty("user.home");

    public FileDropService(
            SyncProtocol protocol,
            SyncEventBus eventBus,
            BooleanSupplier runningSupplier,
            BooleanSupplier connectionAliveSupplier,
            BooleanSupplier syncingSupplier,
            BooleanSupplier transferBusySupplier,
            Runnable sharedTextFlushCallback) {
        this.protocol = protocol;
        this.eventBus = eventBus;
        this.runningSupplier = runningSupplier;
        this.connectionAliveSupplier = connectionAliveSupplier;
        this.syncingSupplier = syncingSupplier;
        this.transferBusySupplier = transferBusySupplier;
        this.sharedTextFlushCallback = sharedTextFlushCallback;
    }

    public void sendDropFile(File file) {
        if (file == null) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer failed: file is null"));
            return;
        }
        if (!file.exists() || !file.isFile()) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped file is not a valid file: " + file.getName()));
            return;
        }
        if (!runningSupplier.getAsBoolean() || !connectionAliveSupplier.getAsBoolean()) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer failed: not connected"));
            return;
        }
        if (syncingSupplier.getAsBoolean() || transferBusySupplier.getAsBoolean()) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped file transfer blocked while a transfer is in progress"));
            return;
        }

        // The claim shares SyncProtocol's write lock with SharedTextService's flush gate and
        // FileSyncManager's protocol-exchange gate: re-checking the busy flags inside the lock
        // makes the check and claim atomic against concurrent shared-text flushes and blocking
        // protocol exchanges (preview/preflight/remote fetch).
        boolean claimed;
        boolean blockedByBusy = false;
        protocol.lockWire();
        try {
            if (syncingSupplier.getAsBoolean() || transferBusySupplier.getAsBoolean()) {
                blockedByBusy = true;
                claimed = false;
            } else {
                claimed = transferInProgress.compareAndSet(false, true);
            }
        } finally {
            protocol.unlockWire();
        }
        if (blockedByBusy) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped file transfer blocked while a transfer is in progress"));
            return;
        }
        if (!claimed) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer is already running"));
            return;
        }

        try {
            protocol.sendDropFile(file, false);
            eventBus.post(new SyncEvent.LogEvent("Dropped file sent: " + file.getName()));
            // TRANSFER_COMPLETE also refreshes the sync controls and arms the Ready revert,
            // so the progress bar does not stay on the last block after a successful drop.
            eventBus.post(new SyncEvent.TransferCompleteEvent());
        } catch (TransferCancelledException e) {
            logPeerCancel(e);
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } catch (IOException e) {
            // After teardown the late failure report would only confuse the next session's log.
            if (runningSupplier.getAsBoolean()) {
                eventBus.post(
                        new SyncEvent.ErrorEvent("Failed to send dropped file: " + e.getMessage()));
            }
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } finally {
            transferInProgress.set(false);
            if (sharedTextFlushCallback != null) {
                sharedTextFlushCallback.run();
            }
        }
    }

    /**
     * Sends a multi-item drop selection (files and/or folders) as one archive transfer. A lone
     * folder is named after itself and packed by its contents; anything else goes out as a
     * timestamped multi-item archive. The receiver unpacks either into a folder under Downloads.
     */
    public void sendDropFiles(List<File> items) {
        if (items == null || items.isEmpty()) {
            eventBus.post(
                    new SyncEvent.ErrorEvent("Dropped items transfer failed: nothing to send"));
            return;
        }
        if (!runningSupplier.getAsBoolean() || !connectionAliveSupplier.getAsBoolean()) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped items transfer failed: not connected"));
            return;
        }
        if (syncingSupplier.getAsBoolean() || transferBusySupplier.getAsBoolean()) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped items transfer blocked while a transfer is in progress"));
            return;
        }

        // Claim before packing: re-check the busy flags under the wire lock so a concurrent
        // protocol exchange or XMODEM transfer cannot slip in between the fast check and the claim.
        boolean claimed;
        boolean blockedByBusy = false;
        protocol.lockWire();
        try {
            if (syncingSupplier.getAsBoolean() || transferBusySupplier.getAsBoolean()) {
                blockedByBusy = true;
                claimed = false;
            } else {
                claimed = transferInProgress.compareAndSet(false, true);
            }
        } finally {
            protocol.unlockWire();
        }
        if (blockedByBusy) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped items transfer blocked while a transfer is in progress"));
            return;
        }
        if (!claimed) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer is already running"));
            return;
        }

        File tempDir = null;
        try {
            tempDir = Files.createTempDirectory("com-file-sync-drop-").toFile();
            boolean singleFolder = items.size() == 1 && items.get(0).isDirectory();
            String baseName =
                    singleFolder
                            ? sanitizeFileName(items.get(0).getName())
                            : DropArchiveUtil.multiItemArchiveBaseName();
            File archive = new File(tempDir, baseName + ".zip");
            DropArchiveUtil.writeDropArchive(items, archive);
            protocol.sendDropFile(archive, true);
            eventBus.post(
                    new SyncEvent.LogEvent(
                            "Dropped items sent: "
                                    + items.size()
                                    + " item(s) packed as "
                                    + baseName
                                    + ".zip"));
            eventBus.post(new SyncEvent.TransferCompleteEvent());
        } catch (TransferCancelledException e) {
            logPeerCancel(e);
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } catch (IOException e) {
            // After teardown the late failure report would only confuse the next session's log.
            if (runningSupplier.getAsBoolean()) {
                eventBus.post(
                        new SyncEvent.ErrorEvent(
                                "Failed to send dropped items: " + e.getMessage()));
            }
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } finally {
            transferInProgress.set(false);
            if (sharedTextFlushCallback != null) {
                sharedTextFlushCallback.run();
            }
            if (tempDir != null) {
                DropArchiveUtil.deleteRecursively(tempDir);
            }
        }
    }

    public void handleIncomingDropFile(SyncProtocol.Message msg) {
        if (msg == null) {
            return;
        }

        String fileName = msg.getParam(0);
        if (fileName == null || fileName.trim().isEmpty()) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer failed: no filename"));
            return;
        }
        fileName = sanitizeFileName(fileName);
        int expectedSize = -1;
        if (msg.getParams().length > 1) {
            String expectedSizeParam = msg.getParam(1);
            if (expectedSizeParam != null && !expectedSizeParam.isBlank()) {
                try {
                    expectedSize = Integer.parseInt(expectedSizeParam);
                } catch (NumberFormatException e) {
                    eventBus.post(
                            new SyncEvent.ErrorEvent(
                                    "Dropped file transfer failed: invalid size header '"
                                            + expectedSizeParam
                                            + "'"));
                    return;
                }
            }
            if (expectedSizeParam != null && !expectedSizeParam.isBlank() && expectedSize < 0) {
                eventBus.post(
                        new SyncEvent.ErrorEvent(
                                "Dropped file transfer failed: negative size header "
                                        + expectedSizeParam));
                return;
            }
        }
        boolean compressed = msg.getParamAsBoolean(2);
        boolean unpack = msg.getParamAsBoolean(3);
        if (fileName == null || fileName.trim().isEmpty()) {
            eventBus.post(
                    new SyncEvent.ErrorEvent("Dropped file transfer failed: missing file name"));
            return;
        }

        File downloadsDir = getDownloadsDirectory();
        if (downloadsDir == null) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Dropped file transfer failed: unable to resolve Downloads folder"));
            return;
        }

        // Same wire-lock discipline as sendDropFile: a local text flush racing this claim must
        // either finish writing before the session takes the line or see the busy flag and queue.
        boolean claimed;
        protocol.lockWire();
        try {
            claimed = transferInProgress.compareAndSet(false, true);
        } finally {
            protocol.unlockWire();
        }
        if (!claimed) {
            eventBus.post(new SyncEvent.ErrorEvent("Dropped file transfer is already running"));
            return;
        }

        try {
            protocol.sendAck();
            File savedFile =
                    protocol.receiveDropFile(downloadsDir, fileName, expectedSize, compressed);
            if (unpack) {
                receiveDroppedArchive(savedFile, downloadsDir);
            } else {
                eventBus.post(
                        new SyncEvent.DropFileReceivedEvent(
                                savedFile.getName(), savedFile.getAbsolutePath(), false));
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Dropped file received: " + savedFile.getAbsolutePath()));
            }
            eventBus.post(new SyncEvent.TransferCompleteEvent());
        } catch (TransferCancelledException e) {
            logPeerCancel(e);
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } catch (IOException e) {
            // After teardown the late failure report would only confuse the next session's log.
            if (runningSupplier.getAsBoolean()) {
                eventBus.post(
                        new SyncEvent.ErrorEvent(
                                "Failed to receive dropped file: " + e.getMessage()));
            }
            eventBus.post(new SyncEvent.SyncControlRefreshEvent());
        } finally {
            transferInProgress.set(false);
            if (sharedTextFlushCallback != null) {
                sharedTextFlushCallback.run();
            }
        }
    }

    /** A peer cancel is an expected outcome; log it benignly instead of raising an error. */
    private void logPeerCancel(TransferCancelledException e) {
        eventBus.post(new SyncEvent.LogEvent(e.getMessage()));
    }

    /**
     * Unpacks a received drop archive into a folder under Downloads and removes the archive. A
     * failed extraction is reported but keeps the archive in place so the user can open it by hand;
     * the wire transfer itself already succeeded, so the outcome stays non-fatal.
     */
    private void receiveDroppedArchive(File savedArchive, File downloadsDir) {
        try {
            File folder = DropArchiveUtil.extractArchive(savedArchive, downloadsDir);
            if (!savedArchive.delete()) {
                eventBus.post(
                        new SyncEvent.LogEvent(
                                "Could not remove the received archive: "
                                        + savedArchive.getAbsolutePath()));
            }
            eventBus.post(
                    new SyncEvent.DropFileReceivedEvent(
                            folder.getName(), folder.getAbsolutePath(), true));
            eventBus.post(
                    new SyncEvent.LogEvent("Dropped folder received: " + folder.getAbsolutePath()));
        } catch (IOException e) {
            eventBus.post(
                    new SyncEvent.ErrorEvent(
                            "Failed to unpack the dropped archive (kept at "
                                    + savedArchive.getAbsolutePath()
                                    + "): "
                                    + e.getMessage()));
        }
    }

    public boolean isTransferInProgress() {
        return transferInProgress.get();
    }

    /**
     * Force-clears the drop-transfer gate on link teardown/reconnect. The in-flight drop's thread
     * clears it in a finally only after its blocking serial read fails; until then a stuck-true
     * flag makes isTransferBusy() refuse every new operation right after a reconnect.
     */
    public void resetTransferInProgress() {
        transferInProgress.set(false);
    }

    File getDownloadsDirectory() {
        File downloadsDir = getWindowsKnownDownloadsDirectory();
        if (downloadsDir != null) {
            return downloadsDir;
        }

        File home = new File(homeDir);
        File explicitDownloads = resolveExplicitDownloads(home);
        if (explicitDownloads != null) {
            return explicitDownloads;
        }

        File xdgDownloads = getXdgDownloadsDirectory(home);
        if (xdgDownloads != null) {
            return xdgDownloads;
        }

        try {
            File defaultDir = FileSystemView.getFileSystemView().getDefaultDirectory();
            if (defaultDir != null && defaultDir.exists() && defaultDir.isDirectory()) {
                if (looksLikeDownloadsFolder(defaultDir)) {
                    return defaultDir;
                }
            }
        } catch (Exception ignored) {
            // Best effort fallback
        }

        if (home != null && home.exists() && home.isDirectory()) {
            return home;
        }

        return null;
    }

    File getWindowsKnownDownloadsDirectory() {
        if (!osName.toLowerCase().contains("win")) {
            return null;
        }

        String command =
                String.format(
                        "reg query \"%s\" /v %s",
                        WINDOWS_USER_SHELL_FOLDERS_KEY, WINDOWS_DOWNLOADS_GUID);
        ProcessBuilder processBuilder = new ProcessBuilder("cmd", "/C", command);
        processBuilder.redirectErrorStream(true);
        try {
            Process process = processBuilder.start();
            boolean finished = process.waitFor(1500, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }
            String line;
            try (BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    process.getInputStream(), StandardCharsets.UTF_8))) {
                while ((line = reader.readLine()) != null) {
                    File candidateFile = parseKnownFolderFromRegLine(line);
                    if (candidateFile != null
                            && candidateFile.exists()
                            && candidateFile.isDirectory()) {
                        return candidateFile;
                    }
                }
            }
        } catch (Exception ignored) {
            // Best effort fallback
        }
        return null;
    }

    File parseKnownFolderFromRegLine(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }

        String trimmed = line.trim();
        Pattern regPattern =
                Pattern.compile(
                        "^" + Pattern.quote(WINDOWS_DOWNLOADS_GUID) + "\\s+REG_\\S+\\s+(.+)$",
                        Pattern.CASE_INSENSITIVE);
        Matcher matcher = regPattern.matcher(trimmed);
        if (!matcher.matches()) {
            return null;
        }

        String candidate = expandEnvironmentVariables(matcher.group(1).trim());
        if (candidate.isBlank()) {
            return null;
        }
        return new File(candidate);
    }

    String expandEnvironmentVariables(String value) {
        StringBuilder builder = new StringBuilder();
        int cursor = 0;
        while (cursor < value.length()) {
            int start = value.indexOf('%', cursor);
            if (start < 0) {
                builder.append(value, cursor, value.length());
                break;
            }

            int end = value.indexOf('%', start + 1);
            if (end < 0) {
                builder.append(value, cursor, value.length());
                break;
            }

            builder.append(value, cursor, start);
            String variableName = value.substring(start + 1, end);
            String variableValue = System.getenv(variableName);
            builder.append(variableValue != null ? variableValue : value.substring(start, end + 1));
            cursor = end + 1;
        }
        return builder.toString();
    }

    File resolveExplicitDownloads(File homeDir) {
        File explicitDownloads = new File(homeDir, "Downloads");
        if (explicitDownloads.exists() && explicitDownloads.isDirectory()) {
            return explicitDownloads;
        }
        return null;
    }

    File getXdgDownloadsDirectory(File homeDir) {
        File xdgFile = new File(homeDir, ".config/user-dirs.dirs");
        if (!xdgFile.exists() || !xdgFile.isFile()) {
            return null;
        }

        Pattern pattern = Pattern.compile("^XDG_DOWNLOAD_DIR=(.+)$");
        try {
            try (BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    new java.io.FileInputStream(xdgFile),
                                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Matcher matcher = pattern.matcher(line.trim());
                    if (!matcher.matches()) {
                        continue;
                    }
                    String raw = matcher.group(1).trim();
                    String decoded = decodeXdgDirectoryValue(raw, homeDir);
                    File xdgDownloads = decoded.isBlank() ? null : new File(decoded);
                    if (xdgDownloads != null
                            && xdgDownloads.exists()
                            && xdgDownloads.isDirectory()) {
                        return xdgDownloads;
                    }
                    break;
                }
            }
        } catch (IOException ignored) {
            // Best effort fallback
        }
        return null;
    }

    String decodeXdgDirectoryValue(String encoded, File homeDir) {
        if (encoded == null || encoded.isBlank()) {
            return "";
        }
        String value = encoded.trim();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() > 1) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.startsWith("$HOME")) {
            value = new File(homeDir, value.substring("$HOME".length())).getAbsolutePath();
        }
        return value;
    }

    boolean looksLikeDownloadsFolder(File directory) {
        if (directory == null) {
            return false;
        }
        return directory.getName().equalsIgnoreCase("Downloads")
                || directory.getName().equalsIgnoreCase("Download");
    }

    /** Strip path separators and traversal sequences from a remote-supplied filename. */
    static String sanitizeFileName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "file";
        }
        String sanitized = name.replace('\\', '/');
        // strip any leading path components
        int lastSlash = sanitized.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash < sanitized.length() - 1) {
            sanitized = sanitized.substring(lastSlash + 1);
        }
        // strip dangerous characters
        sanitized = sanitized.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return sanitized.isBlank() ? "file" : sanitized;
    }
}
