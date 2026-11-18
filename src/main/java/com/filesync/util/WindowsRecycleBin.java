package com.filesync.util;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Shell32;
import com.sun.jna.platform.win32.ShellAPI;
import java.io.File;
import java.io.IOException;

/** Move a local file into the Windows Recycle Bin instead of deleting it outright. */
public final class WindowsRecycleBin {

    private WindowsRecycleBin() {}

    /**
     * Send {@code file} to the Recycle Bin. {@code FOF_ALLOWUNDO} is what makes the operation
     * recoverable; without it SHFileOperation performs a permanent delete. The UI flags keep the
     * action silent — the caller has already decided, and an OS dialog here would block Swing's
     * event dispatch thread.
     *
     * @throws IOException if the platform has no Recycle Bin or the shell operation fails
     */
    public static void moveToTrash(File file) throws IOException {
        if (!Platform.isWindows()) {
            throw new IOException("Recycle Bin is only available on Windows");
        }
        String path = file.getAbsolutePath();
        if (path.indexOf('\0') >= 0) {
            throw new IOException("Path contains a NUL character: " + path);
        }

        ShellAPI.SHFILEOPSTRUCT operation = new ShellAPI.SHFILEOPSTRUCT();
        operation.wFunc = ShellAPI.FO_DELETE;
        operation.pFrom = operation.encodePaths(new String[] {path});
        operation.fFlags =
                (short)
                        (ShellAPI.FOF_ALLOWUNDO
                                | ShellAPI.FOF_NOCONFIRMATION
                                | ShellAPI.FOF_NOERRORUI
                                | ShellAPI.FOF_SILENT);

        int result = Shell32.INSTANCE.SHFileOperation(operation);
        if (result != 0 || operation.fAnyOperationsAborted) {
            throw new IOException(
                    "SHFileOperation failed for "
                            + path
                            + " (code "
                            + Integer.toHexString(result)
                            + (operation.fAnyOperationsAborted ? ", aborted" : "")
                            + ")");
        }
    }
}
