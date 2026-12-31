package com.filesync.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mockStatic;

import com.sun.jna.Platform;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class WindowsWindowActivatorTest {

    @Test
    void returnsFalseOnNonWindowsPlatform() {
        try (MockedStatic<Platform> platform = mockStatic(Platform.class)) {
            platform.when(Platform::isWindows).thenReturn(false);
            assertFalse(WindowsWindowActivator.activateByTitlePrefix("COM Port File Sync v"));
        }
    }

    @Test
    void returnsFalseForNullOrEmptyPrefix() {
        assertFalse(WindowsWindowActivator.activateByTitlePrefix(null));
        assertFalse(WindowsWindowActivator.activateByTitlePrefix(""));
    }

    @Test
    void returnsFalseWhenNoWindowMatchesUniquePrefix() {
        assertFalse(
                WindowsWindowActivator.activateByTitlePrefix(
                        "__com_file_sync_no_such_window_title_prefix__"));
    }
}
