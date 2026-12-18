package com.filesync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TextMergePanelTest {

    /**
     * Test that a single-line conflict produces conflict markers only around that line, not the
     * entire file.
     */
    @Test
    void buildFullFileGitStyleMergeContent_singleLineConflict_showsOnlyChangedLine()
            throws Exception {
        // Create local and remote content that differ by only one line
        String localContent =
                "<?xml version=\"1.0\"?>\n"
                        + "<project>\n"
                        + "    <version>1.6.13</version>\n"
                        + "    <name>Test</name>\n"
                        + "</project>\n";
        String remoteContent =
                "<?xml version=\"1.0\"?>\n"
                        + "<project>\n"
                        + "    <version>1.6.14</version>\n"
                        + "    <name>Test</name>\n"
                        + "</project>\n";

        ConflictInfo conflict = createConflictInfo(localContent, remoteContent);
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        // Verify conflict markers are present
        assertTrue(result.contains("<<<<<<< LOCAL"), "Should contain LOCAL marker");
        assertTrue(result.contains("======="), "Should contain separator");
        assertTrue(result.contains(">>>>>>> REMOTE"), "Should contain REMOTE marker");

        // Verify only the changed line is in the conflict block
        String conflictBlock =
                result.substring(
                        result.indexOf("<<<<<<< LOCAL"), result.indexOf(">>>>>>> REMOTE") + 15);
        assertTrue(conflictBlock.contains("1.6.13"), "Should contain local version");
        assertTrue(conflictBlock.contains("1.6.14"), "Should contain remote version");

        // Verify unchanged lines are NOT inside conflict markers
        assertFalse(
                conflictBlock.contains("<?xml"),
                "XML declaration should not be inside conflict block");
        assertFalse(
                conflictBlock.contains("<name>"),
                "Name element should not be inside conflict block");
        assertFalse(
                conflictBlock.contains("</project>"),
                "Closing project tag should not be inside conflict block");

        // Verify unchanged lines appear outside conflict markers
        String beforeConflict = result.substring(0, result.indexOf("<<<<<<< LOCAL"));
        String afterConflict = result.substring(result.indexOf(">>>>>>> REMOTE") + 15);
        assertTrue(
                beforeConflict.contains("<?xml"), "XML declaration should appear before conflict");
        assertTrue(
                afterConflict.contains("</project>"),
                "Closing project tag should appear after conflict");
    }

    /** Test that identical files produce no conflict markers. */
    @Test
    void buildFullFileGitStyleMergeContent_identicalFiles_noConflictMarkers() throws Exception {
        String content =
                "<?xml version=\"1.0\"?>\n"
                        + "<project>\n"
                        + "    <version>1.0.0</version>\n"
                        + "</project>\n";

        ConflictInfo conflict = createConflictInfo(content, content);
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        assertFalse(result.contains("<<<<<<< LOCAL"), "Should not contain LOCAL marker");
        assertFalse(result.contains("======="), "Should not contain separator");
        assertFalse(result.contains(">>>>>>> REMOTE"), "Should not contain REMOTE marker");
        assertEquals(content, result, "Should return original content unchanged");
    }

    /** Test that multiple consecutive differing lines produce a single conflict block. */
    @Test
    void buildFullFileGitStyleMergeContent_multipleConflicts_singleConflictBlock()
            throws Exception {
        String localContent =
                "<root>\n"
                        + "    <version>1.0.0</version>\n"
                        + "    <name>Local</name>\n"
                        + "    <port>8080</port>\n"
                        + "</root>\n";
        String remoteContent =
                "<root>\n"
                        + "    <version>2.0.0</version>\n"
                        + "    <name>Remote</name>\n"
                        + "    <port>9090</port>\n"
                        + "</root>\n";

        ConflictInfo conflict = createConflictInfo(localContent, remoteContent);
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        // Count conflict markers
        int localMarkerCount = countOccurrences(result, "<<<<<<< LOCAL");
        int remoteMarkerCount = countOccurrences(result, ">>>>>>> REMOTE");

        // All consecutive lines differ, so there should be one conflict block
        assertEquals(1, localMarkerCount, "Should have one LOCAL marker");
        assertEquals(1, remoteMarkerCount, "Should have one REMOTE marker");

        // Verify all local values are in the conflict
        assertTrue(result.contains("1.0.0"), "Should contain local version");
        assertTrue(result.contains("Local"), "Should contain local name");
        assertTrue(result.contains("8080"), "Should contain local port");

        // Verify all remote values are in the conflict
        assertTrue(result.contains("2.0.0"), "Should contain remote version");
        assertTrue(result.contains("Remote"), "Should contain remote name");
        assertTrue(result.contains("9090"), "Should contain remote port");
    }

    /** Test that conflicts with context lines between them are properly separated. */
    @Test
    void buildFullFileGitStyleMergeContent_conflictsWithContextLines_separateBlocks()
            throws Exception {
        String localContent =
                "<root>\n"
                        + "    <version>1.0.0</version>\n"
                        + "    <unchanged>same</unchanged>\n"
                        + "    <port>8080</port>\n"
                        + "</root>\n";
        String remoteContent =
                "<root>\n"
                        + "    <version>2.0.0</version>\n"
                        + "    <unchanged>same</unchanged>\n"
                        + "    <port>9090</port>\n"
                        + "</root>\n";

        ConflictInfo conflict = createConflictInfo(localContent, remoteContent);
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        // Verify the unchanged line appears outside conflict markers
        assertTrue(
                result.contains("    <unchanged>same</unchanged>"),
                "Unchanged line should be present in output");

        // Check that the unchanged line is NOT between LOCAL and REMOTE markers of the same block
        // by verifying it appears outside any conflict block
        String[] parts = result.split("<<<<<<< LOCAL");
        for (int i = 1; i < parts.length; i++) {
            String conflictPart = parts[i];
            int separatorIdx = conflictPart.indexOf("=======");
            int remoteIdx = conflictPart.indexOf(">>>>>>> REMOTE");
            if (separatorIdx >= 0 && remoteIdx >= 0) {
                String conflictContent = conflictPart.substring(0, remoteIdx + 15);
                assertFalse(
                        conflictContent.contains("<unchanged>same</unchanged>"),
                        "Unchanged line should not be inside conflict block #" + i);
            }
        }
    }

    /** Test with longer files to ensure the LCS-based diff handles large files correctly. */
    @Test
    void buildFullFileGitStyleMergeContent_longFileWithSingleChange_onlyChangedLineInConflict()
            throws Exception {
        // Build a 100-line file with only line 50 differing
        StringBuilder localBuilder = new StringBuilder();
        StringBuilder remoteBuilder = new StringBuilder();
        for (int i = 1; i <= 100; i++) {
            if (i == 50) {
                localBuilder.append("line50-local\n");
                remoteBuilder.append("line50-remote\n");
            } else {
                localBuilder.append("line").append(i).append("\n");
                remoteBuilder.append("line").append(i).append("\n");
            }
        }
        String localContent = localBuilder.toString();
        String remoteContent = remoteBuilder.toString();

        ConflictInfo conflict = createConflictInfo(localContent, remoteContent);
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        // Verify conflict block only contains the changed line
        String conflictBlock =
                result.substring(
                        result.indexOf("<<<<<<< LOCAL"), result.indexOf(">>>>>>> REMOTE") + 15);
        assertTrue(conflictBlock.contains("line50-local"), "Should contain local line 50");
        assertTrue(conflictBlock.contains("line50-remote"), "Should contain remote line 50");
        assertFalse(conflictBlock.contains("line1"), "Line 1 should not be in conflict block");
        assertFalse(conflictBlock.contains("line100"), "Line 100 should not be in conflict block");

        // Verify lines before and after are outside conflict
        String beforeConflict = result.substring(0, result.indexOf("<<<<<<< LOCAL"));
        String afterConflict = result.substring(result.indexOf(">>>>>>> REMOTE") + 15);
        assertTrue(beforeConflict.contains("line1"), "Line 1 should appear before conflict");
        assertTrue(beforeConflict.contains("line49"), "Line 49 should appear before conflict");
        assertTrue(afterConflict.contains("line51"), "Line 51 should appear after conflict");
        assertTrue(afterConflict.contains("line100"), "Line 100 should appear after conflict");
    }

    /** An empty local file must not contribute a phantom blank line to the conflict block. */
    @Test
    void buildFullFileGitStyleMergeContent_emptyLocal_hasNoExtraBlankLine() throws Exception {
        ConflictInfo conflict = createConflictInfo("", "remote line\n");
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        assertEquals(
                "<<<<<<< LOCAL\n=======\nremote line\n>>>>>>> REMOTE\n",
                result,
                "Empty local side must not emit a blank line before the separator");
    }

    /** An empty remote file must not contribute a phantom blank line either. */
    @Test
    void buildFullFileGitStyleMergeContent_emptyRemote_hasNoExtraBlankLine() throws Exception {
        ConflictInfo conflict = createConflictInfo("local line\n", "");
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        assertEquals(
                "<<<<<<< LOCAL\nlocal line\n=======\n>>>>>>> REMOTE\n",
                result,
                "Empty remote side must not emit a blank line after the separator");
    }

    /** Newline-terminated files must not gain a trailing blank line around conflicts. */
    @Test
    void buildFullFileGitStyleMergeContent_newlineTerminatedFiles_noTrailingBlankLine()
            throws Exception {
        ConflictInfo conflict = createConflictInfo("a\nb\n", "a\nc\n");
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        assertEquals("a\n<<<<<<< LOCAL\nb\n=======\nc\n>>>>>>> REMOTE\n", result);
    }

    /** Internal blank lines remain part of the file content. */
    @Test
    void buildFullFileGitStyleMergeContent_preservesInternalBlankLines() throws Exception {
        ConflictInfo conflict = createConflictInfo("a\n\nb\n", "a\n\nc\n");
        TextMergePanel panel = new TextMergePanel(conflict);

        String result = invokeBuildFullFileGitStyleMergeContent(panel, conflict);

        assertEquals("a\n\n<<<<<<< LOCAL\nb\n=======\nc\n>>>>>>> REMOTE\n", result);
    }

    // Helper methods

    /**
     * A local text file larger than {@code ConflictInfo.MAX_FULL_READ_BYTES} cannot be loaded, and
     * the local side used to be reported as an empty string. The merge view was then built from ""
     * plus the remote content, and applying it overwrote the local file with remote-only data.
     */
    @Test
    void mergeIsUnavailableWhenTheLocalVersionCannotBeLoaded(@TempDir java.nio.file.Path tempDir)
            throws Exception {
        StringBuilder local = new StringBuilder();
        while (local.length() <= 1024 * 1024) {
            local.append("local line that must not be lost\n");
        }
        java.nio.file.Path localFile = tempDir.resolve("big.txt");
        java.nio.file.Files.writeString(localFile, local.toString());

        ConflictInfo conflict = createLazyConflictInfo(localFile);
        conflict.setRemoteContent(
                "remote line\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertFalse(
                conflict.isLocalContentAvailable(),
                "An oversized local file must be reported as unavailable");
        assertTrue(
                conflict.getLocalContentAsString().isEmpty(),
                "Documents the silent-empty behaviour the fix has to guard against");

        TextMergePanel panel = new TextMergePanel(conflict);

        assertFalse(
                panel.isMergeAvailable(), "MERGE must not be offered without the local version");
        assertTrue(
                containsLabelMentioning(panel, "could not be loaded"),
                "The user must be told why merging is unavailable");
        assertNull(
                panel.getMergedContent(),
                "No merge content may be produced from a local version that was never read");
    }

    /** An unreadable local file is the same situation as an oversized one: no merge. */
    @Test
    void mergeIsUnavailableWhenTheLocalFileCannotBeRead(@TempDir java.nio.file.Path tempDir)
            throws Exception {
        ConflictInfo conflict = createLazyConflictInfo(tempDir.resolve("missing.txt"));
        conflict.setRemoteContent(
                "remote line\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertFalse(conflict.isLocalContentAvailable(), "A missing local file is not available");

        TextMergePanel panel = new TextMergePanel(conflict);
        assertFalse(
                panel.isMergeAvailable(), "MERGE must not be offered without the local version");
    }

    /** Regression guard: an ordinary conflict still offers the manual merge. */
    @Test
    void mergeIsAvailableForAnOrdinaryConflict() throws Exception {
        ConflictInfo conflict = createConflictInfo("local\n", "remote\n");

        TextMergePanel panel = new TextMergePanel(conflict);

        assertTrue(panel.isMergeAvailable(), "A normal text conflict must still offer MERGE");
    }

    /**
     * The manual merge editor must colour the conflict block like the diff views: local lines on
     * the removed red, remote lines on the added green, markers on the header grey, and context
     * lines plain.
     */
    @Test
    void mergeEditorColorsConflictBlockLikeTheDiffViews() throws Exception {
        String localContent = "<?xml version=\"1.0\"?>\n" + "    <version>1.6.13</version>\n";
        String remoteContent = "<?xml version=\"1.0\"?>\n" + "    <version>1.6.14</version>\n";

        ConflictInfo conflict = createConflictInfo(localContent, remoteContent);
        TextMergePanel panel = new TextMergePanel(conflict);
        panel.getMergeRadio().doClick();

        javax.swing.JTextPane editor = panel.getMergeTextArea();
        // Read the document, not getText(): the JTextPane accessor rewrites newlines to the
        // platform separator, while the document keeps the inserted LF bytes verbatim.
        javax.swing.text.StyledDocument document = editor.getStyledDocument();
        String text = document.getText(0, document.getLength());
        assertEquals(
                invokeBuildFullFileGitStyleMergeContent(panel, conflict),
                text,
                "The styled view and the plain builder must carry the same text");
        assertFalse(
                panel.getMergedContent().contains("\r"),
                "The merged content must keep LF line endings, not the platform separator");

        assertEquals(
                DiffPaneSupport.REMOVED_COLOR,
                backgroundAttributeAt(document, text.indexOf("1.6.13")),
                "Local conflict lines carry the diff view's removed colour");
        assertEquals(
                DiffPaneSupport.ADDED_COLOR,
                backgroundAttributeAt(document, text.indexOf("1.6.14")),
                "Remote conflict lines carry the diff view's added colour");
        assertEquals(
                DiffPaneSupport.HEADER_BG_COLOR,
                backgroundAttributeAt(document, text.indexOf("<<<<<<<")),
                "Conflict markers carry the header colour");
        assertNull(
                backgroundAttributeAt(document, text.indexOf("<?xml")),
                "Context lines stay uncoloured");
    }

    private ConflictInfo createLazyConflictInfo(java.nio.file.Path localFile) {
        ConflictInfo conflict =
                new ConflictInfo(
                        "big.txt",
                        new FileChangeDetector.FileInfo("big.txt", 0, 0, null),
                        new FileChangeDetector.FileInfo("big.txt", 0, 0, null),
                        false,
                        (byte[]) null);
        conflict.setLazyLocalFile(localFile.toFile());
        return conflict;
    }

    private boolean containsLabelMentioning(java.awt.Container container, String text) {
        for (java.awt.Component component : container.getComponents()) {
            if (component instanceof javax.swing.JLabel
                    && ((javax.swing.JLabel) component).getText() != null
                    && ((javax.swing.JLabel) component).getText().contains(text)) {
                return true;
            }
            if (component instanceof java.awt.Container
                    && containsLabelMentioning((java.awt.Container) component, text)) {
                return true;
            }
        }
        return false;
    }

    private ConflictInfo createConflictInfo(String localContent, String remoteContent) {
        ConflictInfo conflict =
                new ConflictInfo(
                        "test.xml",
                        new FileChangeDetector.FileInfo("test.xml", 0, 0, null),
                        new FileChangeDetector.FileInfo("test.xml", 0, 0, null),
                        false,
                        localContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        conflict.setRemoteContent(remoteContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return conflict;
    }

    private String invokeBuildFullFileGitStyleMergeContent(
            TextMergePanel panel, ConflictInfo conflict) throws Exception {
        Method method =
                TextMergePanel.class.getDeclaredMethod(
                        "buildFullFileGitStyleMergeContent", ConflictInfo.class);
        method.setAccessible(true);
        return (String) method.invoke(panel, conflict);
    }

    /**
     * Raw background attribute of the character run containing {@code offset}. {@link
     * StyleConstants#getBackground} would paper over an unset attribute with a default colour, so
     * the raw attribute is what distinguishes "plain" from "coloured black".
     */
    private static Object backgroundAttributeAt(
            javax.swing.text.StyledDocument document, int offset) {
        return document.getCharacterElement(offset)
                .getAttributes()
                .getAttribute(javax.swing.text.StyleConstants.Background);
    }

    private int countOccurrences(String text, String substring) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(substring, index)) != -1) {
            count++;
            index += substring.length();
        }
        return count;
    }
}
