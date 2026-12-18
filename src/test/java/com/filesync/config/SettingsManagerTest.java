package com.filesync.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class SettingsManagerTest {

    @Test
    void normalizeFolderPath_trimsAndReplacesBackslash() {
        assertEquals("C:/foo/bar", SettingsManager.normalizeFolderPath("C:\\foo\\bar"));
        assertEquals("/home/user", SettingsManager.normalizeFolderPath("  /home/user  "));
        assertEquals("", SettingsManager.normalizeFolderPath(null));
        assertEquals("", SettingsManager.normalizeFolderPath(""));
    }

    @ParameterizedTest
    @MethodSource("isMappingMatchCases")
    void isMappingMatch(
            String local,
            String remote,
            String rememberedSender,
            String rememberedReceiver,
            boolean expected) {
        boolean actual =
                SettingsManager.isMappingMatch(local, remote, rememberedSender, rememberedReceiver);
        assertEquals(expected, actual);
    }

    static List<Arguments> isMappingMatchCases() {
        return List.of(
                Arguments.arguments("/local", "/remote", "", "", true),
                Arguments.arguments("C:/foo", "D:/bar", "C:/foo", "D:/bar", true),
                Arguments.arguments("C:/foo", "D:/bar", "C:\\foo", "D:\\bar", true),
                Arguments.arguments("C:/foo", "D:/bar", "C:/other", "D:/bar", false),
                Arguments.arguments("C:/foo", "D:/bar", "C:/foo", "D:/other", false));
    }

    @Test
    void isBothSidesChangedFromRemembered_returnsTrueOnlyWhenBothDiffer() {
        assertTrue(
                SettingsManager.isBothSidesChangedFromRemembered(
                        "C:/newLocal", "D:/newRemote", "C:/oldLocal", "D:/oldRemote"));
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered(
                        "C:/newLocal", "D:/oldRemote", "C:/oldLocal", "D:/oldRemote"));
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered(
                        "C:/oldLocal", "D:/newRemote", "C:/oldLocal", "D:/oldRemote"));
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered(
                        "C:/newLocal", "", "C:/oldLocal", "D:/oldRemote"));
    }

    @Test
    void getRememberedFolderMappings_returnsEmptyWhenNothingStored() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_TEST_EMPTY_" + System.currentTimeMillis();
        assertTrue(settings.getRememberedFolderMappings(port).isEmpty());
    }

    @Test
    void setAndGetRememberedFolderMapping_persistsCorrectly() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_TEST_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(port, "C:/sender", "D:/receiver");
        List<String[]> result = settings.getRememberedFolderMappings(port);
        assertEquals(1, result.size());
        assertArrayEquals(new String[] {"C:/sender", "D:/receiver"}, result.get(0));
    }

    @Test
    void setRememberedFolderMapping_ignoresEmptyPaths() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_EMPTY_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(port, "", "D:/receiver");
        settings.setRememberedFolderMapping(port, "C:/sender", "");
        assertTrue(settings.getRememberedFolderMappings(port).isEmpty());
    }

    @Test
    void getRememberedFolderMappings_returnsMultipleInOrder() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_MULTI_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(port, "C:/sender1", "D:/receiver1");
        settings.setRememberedFolderMapping(port, "C:/sender2", "D:/receiver2");
        settings.setRememberedFolderMapping(port, "C:/sender3", "D:/receiver3");

        List<String[]> mappings = settings.getRememberedFolderMappings(port);
        assertEquals(3, mappings.size());
        assertArrayEquals(new String[] {"C:/sender3", "D:/receiver3"}, mappings.get(0));
        assertArrayEquals(new String[] {"C:/sender2", "D:/receiver2"}, mappings.get(1));
        assertArrayEquals(new String[] {"C:/sender1", "D:/receiver1"}, mappings.get(2));
    }

    @Test
    void setRememberedFolderMapping_removesExactDuplicateWhenSamePairAddedTwice() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_DUP_" + System.currentTimeMillis();
        String senderPath = "C:/sender_" + port;
        String receiverPath = "D:/receiver1";
        settings.setRememberedFolderMapping(port, senderPath, receiverPath);
        settings.setRememberedFolderMapping(port, senderPath, receiverPath);

        List<String[]> mappings = settings.getRememberedFolderMappings(port);
        assertEquals(1, mappings.size());
        assertArrayEquals(new String[] {senderPath, receiverPath}, mappings.get(0));
    }

    @Test
    void findReceiverFolderForSender_lookupScenarios() {
        SettingsManager settings = new SettingsManager(true);

        // No mapping stored for the port -> null.
        String emptyPort = "COM99_EMPTY_" + System.currentTimeMillis();
        assertNull(settings.findReceiverFolderForSender("C:/sender", emptyPort));

        // An exact stored mapping is returned for the matching sender.
        String mappedPort = "COM99_TEST_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(mappedPort, "C:/sender", "D:/receiver");
        assertEquals("D:/receiver", settings.findReceiverFolderForSender("C:/sender", mappedPort));

        // A sender matching none of the stored mappings -> null.
        String noMatchPort = "COM99_NOMATCH_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(noMatchPort, "C:/sender1", "D:/receiver1");
        settings.setRememberedFolderMapping(noMatchPort, "C:/sender2", "D:/receiver2");
        assertNull(settings.findReceiverFolderForSender("C:/unknown", noMatchPort));

        // When one sender maps to several receivers, the most recent mapping wins.
        String mruPort = "COM99_MRU_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(mruPort, "C:/sender", "D:/receiver1");
        settings.setRememberedFolderMapping(mruPort, "C:/sender", "D:/receiver2");
        assertEquals("D:/receiver2", settings.findReceiverFolderForSender("C:/sender", mruPort));
    }

    @Test
    void findReceiverFolderForSender_normalizesPaths() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_NORM_" + System.currentTimeMillis();
        settings.setRememberedFolderMapping(port, "C:\\sender", "D:\\receiver");

        String result = settings.findReceiverFolderForSender("C:/sender", port);
        assertEquals("D:/receiver", result);
    }

    @Test
    void findReceiverFolderForSender_handlesEmptyPortParameter() {
        SettingsManager settings = new SettingsManager(true);
        settings.setRememberedFolderMapping("", "C:/sender", "D:/receiver");

        String result = settings.findReceiverFolderForSender("C:/sender", "");
        assertEquals("D:/receiver", result);
    }

    @Test
    void findReceiverFolderForSender_returnsNullForNullOrEmptySenderPath() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_EMPTY_SENDER_" + System.currentTimeMillis();

        assertNull(settings.findReceiverFolderForSender(null, port));
        assertNull(settings.findReceiverFolderForSender("", port));
    }

    @Test
    void addRecentFolder_ignoresNullAndEmpty() {
        SettingsManager settings = new SettingsManager(true);
        int initialSize = settings.getRecentFolders().size();
        settings.addRecentFolder(null);
        settings.addRecentFolder("");
        assertEquals(initialSize, settings.getRecentFolders().size());
    }

    @Test
    void addRecentFolder_addsFolderToRecentList() {
        SettingsManager settings = new SettingsManager(true);
        String uniqueFolder = "C:/UNIQUE_ADDFIRST_" + System.nanoTime();

        settings.addRecentFolder(uniqueFolder);

        List<String> recent = settings.getRecentFolders();
        boolean found = recent.stream().anyMatch(f -> f.equals(uniqueFolder));
        assertTrue(found, "Should contain the added folder");

        String backslashFolder = "C:\\Users\\Test_" + System.currentTimeMillis();
        settings.addRecentFolder(backslashFolder);

        List<String> recentFolders = settings.getRecentFolders();
        boolean hasNormalized = recentFolders.stream().anyMatch(f -> f.contains("C:/Users/Test"));
        assertTrue(hasNormalized);
    }

    @Test
    void addRecentFolder_deduplicatesAndReorders() {
        SettingsManager settings = new SettingsManager(true);
        String uniqueId = "_DEDUP_" + System.currentTimeMillis();

        settings.addRecentFolder("C:/folder1" + uniqueId);
        settings.addRecentFolder("C:/folder2" + uniqueId);
        settings.addRecentFolder("C:/folder1" + uniqueId);

        List<String> recent = settings.getRecentFolders();
        String first = recent.get(0);
        assertTrue(first.startsWith("C:/folder1" + uniqueId));
        assertEquals(2, recent.stream().filter(f -> f.contains(uniqueId)).count());
    }

    @Test
    void addRecentFolder_respectsMaxRecentFolders() {
        SettingsManager settings = new SettingsManager(true);
        int initialSize = settings.getRecentFolders().size();

        for (int i = 0; i < 15; i++) {
            settings.addRecentFolder("C:/maxrecent_" + i + "_" + System.currentTimeMillis());
        }

        List<String> recent = settings.getRecentFolders();
        assertTrue(recent.size() <= initialSize + 10, "Should be capped at MAX_RECENT_FOLDERS=10");
    }

    @Test
    void getRecentFolders_returnsCopyOfList() {
        SettingsManager settings = new SettingsManager(true);
        int initialSize = settings.getRecentFolders().size();

        List<String> folders = settings.getRecentFolders();
        folders.add("C:/added_after");

        assertEquals(initialSize, settings.getRecentFolders().size());
    }

    @ParameterizedTest
    @CsvSource({"0,0", "1,1", "2,2", "3,3", "4,4", "5,0", "-1,0", "100,0"})
    void getParityIndex(int value, int expected) {
        assertEquals(expected, SettingsManager.getParityIndex(value));
    }

    @Test
    void save_and_load_portSettings() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_SAVE_" + System.currentTimeMillis();

        settings.setBaudRate(SettingsManager.DEFAULT_BAUD_RATE);
        settings.setDataBits(SettingsManager.DEFAULT_DATA_BITS);
        settings.setStopBits(2);
        settings.setParity(SettingsManager.DEFAULT_PARITY);
        settings.setLastPort(port);
        settings.setLastFolder("C:/last");
        settings.setStrictSync(false);
        settings.setRespectGitignore(false);
        settings.setFastMode(true);
        settings.save();

        SettingsManager loaded = new SettingsManager(true);
        assertEquals(SettingsManager.DEFAULT_BAUD_RATE, loaded.getBaudRate());
        assertEquals(SettingsManager.DEFAULT_DATA_BITS, loaded.getDataBits());
        assertEquals(2, loaded.getStopBits());
        assertEquals(SettingsManager.DEFAULT_PARITY, loaded.getParity());
        assertEquals(port, loaded.getLastPort());
        assertEquals("C:/last", loaded.getLastFolder());
        assertFalse(loaded.isStrictSync());
        assertFalse(loaded.isRespectGitignore());
        assertTrue(loaded.isFastMode());
    }

    @AfterEach
    void cleanup() {
        // Clean up test preferences only, never touch user's actual settings.
        SettingsManager settings = new SettingsManager(true);
        settings.setBaudRate(SettingsManager.DEFAULT_BAUD_RATE);
        settings.setDataBits(SettingsManager.DEFAULT_DATA_BITS);
        settings.setStopBits(SettingsManager.DEFAULT_STOP_BITS);
        settings.setParity(SettingsManager.DEFAULT_PARITY);
        settings.setLastPort("");
        settings.setLastFolder("");
        settings.setStrictSync(false);
        settings.setRespectGitignore(false);
        settings.setFastMode(true);
        settings.setDebugMode(false);
        settings.save();
    }

    /**
     * {@code saveRememberedFolderMappings} flushes the preferences node but {@code save} never did,
     * so on a file-backed backend (Linux/macOS) the last port, folder, recent list and every flag
     * could be lost on an abnormal exit. Both paths must go through the same persist step.
     */
    @Test
    void save_flushesPreferences() {
        CountingSettingsManager settings = new CountingSettingsManager(true);

        settings.setLastPort("COM7");
        settings.save();

        assertTrue(settings.persistCalls > 0, "save() must flush the preferences node");
    }

    @Test
    void setRememberedFolderMapping_flushesPreferences() {
        CountingSettingsManager settings = new CountingSettingsManager(true);

        settings.setRememberedFolderMapping("COM7", "C:/local", "D:/remote");

        assertTrue(
                settings.persistCalls > 0,
                "the mapping writer must still flush the preferences node");
    }

    // ========== persistence edge cases and history repair ==========

    @Test
    void sharedTextAutoCopyRoundTripsAndPersists() {
        SettingsManager settings = new SettingsManager(true);
        settings.setSharedTextAutoCopy(true);
        assertTrue(settings.isSharedTextAutoCopy());
        settings.save();
        assertTrue(new SettingsManager(true).isSharedTextAutoCopy());

        settings.setSharedTextAutoCopy(false);
        settings.save();
        assertFalse(new SettingsManager(true).isSharedTextAutoCopy());
    }

    @Test
    void getStopBitsIndexFindsKnownValuesAndDefaultsToZero() {
        assertEquals(0, SettingsManager.getStopBitsIndex(SettingsManager.STOP_BITS_VALUES[0]));
        assertEquals(1, SettingsManager.getStopBitsIndex(SettingsManager.STOP_BITS_VALUES[1]));
        assertEquals(2, SettingsManager.getStopBitsIndex(SettingsManager.STOP_BITS_VALUES[2]));
        assertEquals(0, SettingsManager.getStopBitsIndex(-12345));
    }

    @Test
    void loadRememberedFolderMappingsRepairsStaleEntries() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_STALE_" + System.nanoTime();
        Preferences prefs = testPrefs();
        String key = "folderMapping." + port + ".";
        prefs.putInt(key + "count", 3);
        prefs.put(key + "0.sender", "C:\\a");
        prefs.put(key + "0.receiver", "D:\\b");
        prefs.put(key + "1.sender", "  ");
        prefs.put(key + "1.receiver", "D:/orphan");
        prefs.put(key + "2.sender", "C:/a");
        prefs.put(key + "2.receiver", "D:/b");

        List<String[]> mappings = settings.getRememberedFolderMappings(port);

        assertEquals(1, mappings.size(), "blank and duplicate stored entries collapse to one");
        assertArrayEquals(new String[] {"C:/a", "D:/b"}, mappings.get(0));
        assertEquals(1, prefs.getInt(key + "count", -1), "the repaired list is written back");
        assertEquals("", prefs.get(key + "1.sender", ""), "stale slots are removed");
    }

    @Test
    void negativeStoredMappingCountIsNormalized() {
        Preferences prefs = testPrefs();
        String port = "COM99_NEG_" + System.nanoTime();
        String key = "folderMapping." + port + ".";
        prefs.putInt(key + "count", -4);
        SettingsManager settings = new SettingsManager(true);

        assertTrue(settings.getRememberedFolderMappings(port).isEmpty());
    }

    @Test
    void nullPortMapsToTheDefaultContext() {
        SettingsManager settings = new SettingsManager(true);
        String sender = "C:/nullport_" + System.nanoTime();
        try {
            settings.setRememberedFolderMapping(null, sender, "D:/r");
            assertEquals("D:/r", settings.findReceiverFolderForSender(sender, null));
        } finally {
            Preferences prefs = testPrefs();
            prefs.remove("folderMapping.default.count");
            for (int i = 0; i < SettingsManager.MAX_REMEMBERED_FOLDER_MAPPINGS; i++) {
                prefs.remove("folderMapping.default." + i + ".sender");
                prefs.remove("folderMapping.default." + i + ".receiver");
            }
        }
    }

    @Test
    void rememberedMappingsAreCappedAtTenNewestFirst() {
        SettingsManager settings = new SettingsManager(true);
        String port = "COM99_CAP_" + System.nanoTime();
        for (int i = 0; i < 12; i++) {
            settings.setRememberedFolderMapping(port, "C:/s" + i, "D:/r" + i);
        }

        List<String[]> mappings = settings.getRememberedFolderMappings(port);
        assertEquals(10, mappings.size());
        assertArrayEquals(new String[] {"C:/s11", "D:/r11"}, mappings.get(0));
        assertArrayEquals(new String[] {"C:/s2", "D:/r2"}, mappings.get(9));
    }

    @Test
    void recentFolderHistorySkipsBlankSlotsAndFallsBackToLastFolder() {
        Preferences prefs = testPrefs();
        String tag = "com99history" + System.nanoTime();
        prefs.putInt("folderHistorySize", 2);
        prefs.put("folderHistory.0", "   ");
        prefs.put("folderHistory.1", "");
        prefs.put("lastFolder", "C:\\legacy\\" + tag);
        try {
            SettingsManager settings = new SettingsManager(true);
            assertEquals(List.of("C:/legacy/" + tag), settings.getRecentFolders());
        } finally {
            prefs.put("lastFolder", "");
        }
    }

    @Test
    void saveClearsStaleRecentFolderSlotsWhenListIsShort() throws Exception {
        Preferences prefs = testPrefs();
        SettingsManager settings = new SettingsManager(true);
        setRecentFolders(settings, new ArrayList<>());
        prefs.put("folderHistory.5", "stale");

        settings.save();

        assertEquals("", prefs.get("folderHistory.5", ""));
        assertEquals(0, prefs.getInt("folderHistorySize", -1));

        setRecentFolders(settings, new ArrayList<>(List.of("C:/only")));
        settings.save();
        assertEquals("C:/only", prefs.get("folderHistory.0", ""));
        assertEquals("", prefs.get("folderHistory.1", ""));
    }

    @Test
    void recentFolderDedupeSkipsBlanksDropsDuplicatesAndCaps() throws Exception {
        SettingsManager settings = new SettingsManager(true);
        List<String> raw = new ArrayList<>();
        raw.add(null);
        raw.add("   ");
        raw.add("C:\\a");
        raw.add("C:/a");
        for (int i = 0; i < 12; i++) {
            raw.add("C:/x" + i);
        }
        setRecentFolders(settings, raw);

        settings.save();

        List<String> saved = settings.getRecentFolders();
        assertEquals(SettingsManager.MAX_RECENT_FOLDERS, saved.size());
        assertEquals("C:/a", saved.get(0), "duplicates collapse and blanks disappear");
        assertEquals("C:/x8", saved.get(saved.size() - 1), "oldest overflow entries are dropped");
        assertFalse(saved.contains("C:/x9"));
    }

    @Test
    void saveWritesEmptyStringsForNullPortAndFolder() {
        Preferences prefs = testPrefs();
        SettingsManager settings = new SettingsManager(true);
        settings.setLastPort(null);
        settings.setLastFolder(null);

        settings.save();

        assertEquals("", prefs.get("lastPort", "missing"));
        assertEquals("", prefs.get("lastFolder", "missing"));
    }

    @Test
    void persistPreferencesSwallowsFlushFailure() throws Exception {
        SettingsManager settings = new SettingsManager(true);
        Preferences mockPrefs = org.mockito.Mockito.mock(Preferences.class);
        org.mockito.Mockito.doThrow(new BackingStoreException("disk full")).when(mockPrefs).flush();
        java.lang.reflect.Field f = SettingsManager.class.getDeclaredField("prefs");
        f.setAccessible(true);
        Object original = f.get(settings);
        try {
            f.set(settings, mockPrefs);
            settings.persistPreferences(); // must swallow the failure
        } finally {
            f.set(settings, original);
        }
    }

    @Test
    void isMappingMatchWithOneEmptyRememberedSideComparesNormally() {
        assertFalse(SettingsManager.isMappingMatch("C:/local", "D:/remote", "", "D:/remote"));
        assertFalse(SettingsManager.isMappingMatch("C:/local", "D:/remote", "C:/local", ""));
        assertTrue(SettingsManager.isMappingMatch("", "", "", ""));
    }

    @Test
    void isBothSidesChangedReturnsFalseWhenAnySideIsEmpty() {
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered("", "D:/new", "C:/old", "D:/old"));
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered("C:/new", "D:/new", "", "D:/old"));
        assertFalse(
                SettingsManager.isBothSidesChangedFromRemembered("C:/new", "D:/new", "C:/old", ""));
    }

    private static Preferences testPrefs() {
        return Preferences.userRoot().node("com/filesync/test");
    }

    private static void setRecentFolders(SettingsManager settings, List<String> folders)
            throws Exception {
        java.lang.reflect.Field f = SettingsManager.class.getDeclaredField("recentFolders");
        f.setAccessible(true);
        f.set(settings, folders);
    }

    /** Records how often the persist step runs, without touching the real backing store. */
    private static final class CountingSettingsManager extends SettingsManager {
        int persistCalls;

        CountingSettingsManager(boolean testMode) {
            super(testMode);
        }

        @Override
        void persistPreferences() {
            persistCalls++;
        }
    }
}
