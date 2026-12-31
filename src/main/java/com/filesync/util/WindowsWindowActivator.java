package com.filesync.util;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.WINDOWPLACEMENT;
import com.sun.jna.ptr.IntByReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** Brings an already-running GUI window to the foreground on Windows without opening any port. */
public final class WindowsWindowActivator {

    private static final String SWING_FRAME_CLASS = "SunAwtFrame";

    private WindowsWindowActivator() {}

    /**
     * Finds a visible Swing frame belonging to another process whose title starts with {@code
     * titlePrefix}, restores it if minimized, and attempts to bring it to the foreground.
     *
     * @return {@code true} if a matching window was found and activation was requested
     */
    public static boolean activateByTitlePrefix(String titlePrefix) {
        if (!Platform.isWindows() || titlePrefix == null || titlePrefix.isEmpty()) {
            return false;
        }
        try {
            User32 user32 = User32.INSTANCE;
            long currentPid = ProcessHandle.current().pid();
            AtomicBoolean activated = new AtomicBoolean(false);
            user32.EnumWindows(
                    (hwnd, data) -> {
                        if (!matchesTargetWindow(user32, hwnd, titlePrefix, currentPid)) {
                            return true;
                        }
                        restoreIfMinimized(user32, hwnd);
                        user32.BringWindowToTop(hwnd);
                        user32.SetForegroundWindow(hwnd);
                        activated.set(true);
                        return false;
                    },
                    null);
            return activated.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean matchesTargetWindow(
            User32 user32, HWND hwnd, String titlePrefix, long currentPid) {
        if (!user32.IsWindowVisible(hwnd)) {
            return false;
        }
        IntByReference pidRef = new IntByReference();
        user32.GetWindowThreadProcessId(hwnd, pidRef);
        if (Integer.toUnsignedLong(pidRef.getValue()) == currentPid) {
            return false;
        }
        int titleLen = user32.GetWindowTextLength(hwnd);
        if (titleLen < titlePrefix.length()) {
            return false;
        }
        char[] classBuffer = new char[64];
        int classLen = user32.GetClassName(hwnd, classBuffer, classBuffer.length);
        if (classLen <= 0 || !SWING_FRAME_CLASS.equals(new String(classBuffer, 0, classLen))) {
            return false;
        }
        char[] titleBuffer = new char[titleLen + 1];
        int copied = user32.GetWindowText(hwnd, titleBuffer, titleBuffer.length);
        return copied >= titlePrefix.length()
                && new String(titleBuffer, 0, copied).startsWith(titlePrefix);
    }

    private static void restoreIfMinimized(User32 user32, HWND hwnd) {
        WINDOWPLACEMENT placement = new WINDOWPLACEMENT();
        placement.length = placement.size();
        if (user32.GetWindowPlacement(hwnd, placement).booleanValue()
                && placement.showCmd == WinUser.SW_SHOWMINIMIZED) {
            user32.ShowWindow(hwnd, WinUser.SW_RESTORE);
        }
    }
}
