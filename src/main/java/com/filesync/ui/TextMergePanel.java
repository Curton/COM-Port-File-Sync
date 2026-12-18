package com.filesync.ui;

import com.filesync.sync.ConflictAnalyzer;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.TextDiffUtil;
import com.filesync.sync.TextDiffUtil.DiffHunk;
import com.filesync.sync.TextDiffUtil.DiffLine;
import com.filesync.sync.TextDiffUtil.DiffLineType;
import com.filesync.sync.TextDiffUtil.DiffResult;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;

/**
 * Panel for resolving text file conflicts with merge option. Shows only the changed regions (diff
 * hunks) instead of the entire file, making it easier to spot and resolve conflicts.
 */
public class TextMergePanel extends JPanel implements ConflictChoicePanel {

    public enum Resolution {
        KEEP_LOCAL,
        KEEP_REMOTE,
        MERGE
    }

    private final JRadioButton keepLocalRadio;
    private final JRadioButton keepRemoteRadio;
    private final JRadioButton mergeRadio;
    private final JTextPane mergeTextArea;
    private final JPanel mergePanel;

    // Diff-related UI components
    private final JLabel changeCountLabel;
    private final JButton prevChangeButton;
    private final JButton nextChangeButton;
    private final JTextPane localDiffPane;
    private final JTextPane remoteDiffPane;
    private int currentHunkIndex = 0;
    private java.util.List<DiffHunk> hunks;
    private ConflictInfo currentConflict;
    private final boolean mergeAvailable;
    private final java.util.List<Runnable> selectionChangeListeners = new ArrayList<>();

    /**
     * Register a callback for a change of the selected resolution. The unified dialog uses it to
     * re-evaluate the controls that depend on the current choice (e.g. "use this for all
     * remaining").
     */
    @Override
    public void addSelectionChangeListener(Runnable listener) {
        selectionChangeListeners.add(listener);
    }

    private void fireSelectionChanged() {
        for (Runnable listener : selectionChangeListeners) {
            listener.run();
        }
    }

    public TextMergePanel(ConflictInfo conflict) {
        setLayout(new BorderLayout(8, 8));

        // Compute diff if not already done
        ConflictAnalyzer.computeConflictDiff(conflict);
        DiffResult diffResult = conflict.getDiffResult();
        this.hunks = diffResult != null ? diffResult.getHunks() : java.util.Collections.emptyList();
        this.currentConflict = conflict;
        // Without the local version there is nothing to merge against: offering a merge built
        // from an empty local side would write the remote version over the user's file.
        this.mergeAvailable = conflict.isLocalContentAvailable();

        // Header with change count
        JPanel headerPanel = new JPanel(new BorderLayout(4, 4));
        JLabel headerLabel =
                new JLabel(
                        "<html><b>Conflict Detected</b><br/>"
                                + "This file has been modified on both sides. Choose how to resolve:</html>");
        headerLabel.setBorder(javax.swing.BorderFactory.createEmptyBorder(0, 0, 4, 0));
        headerPanel.add(headerLabel, BorderLayout.NORTH);

        changeCountLabel = new JLabel();
        updateChangeCountLabel();
        headerPanel.add(changeCountLabel, BorderLayout.CENTER);
        if (!mergeAvailable) {
            JLabel warningLabel =
                    new JLabel(
                            "<html>The local version could not be loaded ("
                                    + UiFormatting.formatBytes(conflict.getLocalFileSize())
                                    + "), so it cannot be merged. Choose Keep Local or Keep Remote.</html>");
            warningLabel.setForeground(new Color(160, 60, 60));
            headerPanel.add(warningLabel, BorderLayout.SOUTH);
        }
        add(headerPanel, BorderLayout.NORTH);

        // Navigation buttons
        JPanel navPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        prevChangeButton = new JButton("◀ Previous Change");
        prevChangeButton.addActionListener(e -> navigateHunk(-1));
        nextChangeButton = new JButton("Next Change ▶");
        nextChangeButton.addActionListener(e -> navigateHunk(1));
        navPanel.add(prevChangeButton);
        navPanel.add(nextChangeButton);
        updateNavButtons();

        // Diff display panel
        JPanel diffPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 2, 2, 2);
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weightx = 0.5;
        gbc.weighty = 1.0;

        localDiffPane = DiffPaneSupport.monospacedPane();
        JScrollPane localScroll = new JScrollPane(localDiffPane);

        remoteDiffPane = DiffPaneSupport.monospacedPane();
        JScrollPane remoteScroll = new JScrollPane(remoteDiffPane);

        gbc.gridx = 0;
        gbc.gridy = 0;
        diffPanel.add(DiffPaneSupport.labeledPane("LOCAL VERSION", localScroll, false), gbc);

        gbc.gridx = 1;
        gbc.gridy = 0;
        diffPanel.add(DiffPaneSupport.labeledPane("REMOTE VERSION", remoteScroll, false), gbc);

        // Display the first hunk (or all if no hunks)
        displayCurrentHunk(conflict);

        // Center panel with nav and diff
        JPanel centerPanel = new JPanel(new BorderLayout(4, 4));
        centerPanel.add(navPanel, BorderLayout.NORTH);
        centerPanel.add(diffPanel, BorderLayout.CENTER);
        add(centerPanel, BorderLayout.CENTER);

        // Merge panel (initially hidden)
        mergePanel = new JPanel(new BorderLayout(4, 4));
        JLabel mergeLabel = new JLabel("EDIT MERGED VERSION:");
        mergeLabel.setBorder(javax.swing.BorderFactory.createEmptyBorder(8, 0, 4, 0));
        mergePanel.add(mergeLabel, BorderLayout.NORTH);

        mergeTextArea = new JTextPane();
        mergeTextArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane mergeScroll = new JScrollPane(mergeTextArea);
        mergeScroll.setPreferredSize(new Dimension(0, 150));
        mergePanel.add(mergeScroll, BorderLayout.CENTER);
        mergePanel.setVisible(false);

        // Resolution choices
        JPanel choicePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 8));
        keepLocalRadio = new JRadioButton("Keep Local");
        keepLocalRadio.setSelected(true);
        keepRemoteRadio = new JRadioButton("Keep Remote");
        mergeRadio = new JRadioButton("Merge (Manual Edit)");

        ButtonGroup group = new ButtonGroup();
        group.add(keepLocalRadio);
        group.add(keepRemoteRadio);
        group.add(mergeRadio);

        mergeRadio.addActionListener(
                e -> {
                    if (!mergeAvailable) {
                        mergeRadio.setSelected(false);
                        keepLocalRadio.setSelected(true);
                        return;
                    }
                    mergePanel.setVisible(true);
                    // Show full file with git-merge-style conflict markers, coloured by side
                    renderStyledMergeContent(conflict);
                    revalidate();
                    repaint();
                    fireSelectionChanged();
                });

        if (!mergeAvailable) {
            mergeRadio.setEnabled(false);
            mergeRadio.setToolTipText(
                    "The local version could not be loaded, so it cannot be merged.");
        }

        keepLocalRadio.addActionListener(
                e -> {
                    mergePanel.setVisible(false);
                    fireSelectionChanged();
                });
        keepRemoteRadio.addActionListener(
                e -> {
                    mergePanel.setVisible(false);
                    fireSelectionChanged();
                });

        choicePanel.add(new JLabel("Resolution:"));
        choicePanel.add(keepLocalRadio);
        choicePanel.add(keepRemoteRadio);
        choicePanel.add(mergeRadio);

        JPanel southContainer = new JPanel(new BorderLayout(4, 4));
        southContainer.add(mergePanel, BorderLayout.NORTH);
        southContainer.add(choicePanel, BorderLayout.SOUTH);
        add(southContainer, BorderLayout.SOUTH);
    }

    private void updateChangeCountLabel() {
        int totalHunks = hunks != null ? hunks.size() : 0;
        if (totalHunks == 0) {
            changeCountLabel.setText(
                    "No changes detected (files may be identical after whitespace normalization)");
        } else if (totalHunks == 1) {
            changeCountLabel.setText("1 change region");
        } else {
            changeCountLabel.setText(totalHunks + " change regions");
        }
    }

    private void updateNavButtons() {
        int totalHunks = hunks != null ? hunks.size() : 0;
        prevChangeButton.setEnabled(currentHunkIndex > 0 && totalHunks > 1);
        nextChangeButton.setEnabled(currentHunkIndex < totalHunks - 1 && totalHunks > 1);

        if (totalHunks > 1) {
            changeCountLabel.setText(
                    "Change " + (currentHunkIndex + 1) + " of " + totalHunks + " regions");
        }
    }

    private void navigateHunk(int direction) {
        currentHunkIndex += direction;
        currentHunkIndex = Math.max(0, Math.min(currentHunkIndex, hunks.size() - 1));
        updateNavButtons();
        displayCurrentHunk(currentConflict);
    }

    private void displayCurrentHunk(ConflictInfo conflict) {
        DiffResult diffResult = conflict.getDiffResult();
        if (diffResult == null || diffResult.getHunks().isEmpty()) {
            // No changes - show full files
            displayFullFiles(conflict);
            return;
        }

        if (currentHunkIndex >= diffResult.getHunks().size()) {
            currentHunkIndex = diffResult.getHunks().size() - 1;
        }

        DiffHunk hunk = diffResult.getHunks().get(currentHunkIndex);

        // Build local and remote views from the hunk
        StringBuilder localText = new StringBuilder();
        StringBuilder remoteText = new StringBuilder();

        for (DiffLine line : hunk.getLines()) {
            switch (line.getType()) {
                case UNCHANGED:
                    localText.append("  ").append(line.getContent()).append("\n");
                    remoteText.append("  ").append(line.getContent()).append("\n");
                    break;
                case REMOVED:
                    localText.append("- ").append(line.getContent()).append("\n");
                    break;
                case ADDED:
                    remoteText.append("+ ").append(line.getContent()).append("\n");
                    break;
            }
        }

        displayColoredDiff(localText.toString(), remoteText.toString(), hunk);
    }

    private void displayColoredDiff(String localText, String remoteText, DiffHunk hunk) {
        localDiffPane.setText("");
        remoteDiffPane.setText("");

        try {
            // Build local pane with colors
            DiffPaneSupport.renderDiffLines(
                    localDiffPane,
                    hunk.getLines(),
                    type -> type == DiffLineType.UNCHANGED || type == DiffLineType.REMOVED,
                    type ->
                            type == DiffLineType.REMOVED
                                    ? DiffPaneSupport.REMOVED_COLOR
                                    : DiffPaneSupport.CONTEXT_COLOR,
                    type -> type == DiffLineType.REMOVED ? "- " : "  ");

            // Build remote pane with colors
            DiffPaneSupport.renderDiffLines(
                    remoteDiffPane,
                    hunk.getLines(),
                    type -> type == DiffLineType.UNCHANGED || type == DiffLineType.ADDED,
                    type ->
                            type == DiffLineType.ADDED
                                    ? DiffPaneSupport.ADDED_COLOR
                                    : DiffPaneSupport.CONTEXT_COLOR,
                    type -> type == DiffLineType.ADDED ? "+ " : "  ");
        } catch (BadLocationException e) {
            // Fallback to plain text
            localDiffPane.setText(localText);
            remoteDiffPane.setText(remoteText);
        }

        // Scroll to top
        localDiffPane.setCaretPosition(0);
        remoteDiffPane.setCaretPosition(0);
    }

    private void displayFullFiles(ConflictInfo conflict) {
        if (!conflict.isLocalContentAvailable()) {
            localDiffPane.setText(
                    "(local version could not be loaded: "
                            + UiFormatting.formatBytes(conflict.getLocalFileSize())
                            + ")");
        } else {
            localDiffPane.setText(conflict.getLocalContentAsString());
        }
        remoteDiffPane.setText(conflict.getRemoteContentAsString());
    }

    /**
     * Build full file content with git-merge-style conflict markers at change points. Shows the
     * entire file with &lt;&lt;&lt;&lt;&lt;&lt;&lt; LOCAL / ======= / &gt;&gt;&gt;&gt;&gt;&gt;&gt;
     * REMOTE markers. Uses LCS-based diff to accurately identify conflict regions.
     */
    private String buildFullFileGitStyleMergeContent(ConflictInfo conflict) {
        StringBuilder sb = new StringBuilder();
        for (MergeSegment segment : buildMergeSegments(conflict)) {
            sb.append(segment.text());
        }
        return sb.toString();
    }

    /**
     * Seed the merge editor with the git-style conflict view, each line carrying the background
     * colour of its side. Falls back to plain text if the styled insert ever fails.
     */
    private void renderStyledMergeContent(ConflictInfo conflict) {
        mergeTextArea.setText("");
        StyledDocument document = mergeTextArea.getStyledDocument();
        try {
            for (MergeSegment segment : buildMergeSegments(conflict)) {
                SimpleAttributeSet attr = new SimpleAttributeSet();
                if (segment.color() != null) {
                    StyleConstants.setBackground(attr, segment.color());
                }
                document.insertString(document.getLength(), segment.text(), attr);
            }
        } catch (BadLocationException e) {
            // Fallback to plain text
            mergeTextArea.setText(buildFullFileGitStyleMergeContent(conflict));
        }
        mergeTextArea.setCaretPosition(0);
    }

    /** One run of merge text plus the background colour it carries; a null colour means plain. */
    private record MergeSegment(String text, Color color) {}

    /**
     * Walk both file versions and emit the merged text as segments: context lines plain, conflict
     * markers on the header grey, local block lines on the diff view's removed red and remote block
     * lines on its added green.
     */
    private List<MergeSegment> buildMergeSegments(ConflictInfo conflict) {
        if (!conflict.isLocalContentAvailable()) {
            // Never fabricate a merge from an empty local side.
            return List.of(new MergeSegment(conflict.getLocalContentAsString(), null));
        }
        String localContent = conflict.getLocalContentAsString();
        String remoteContent = conflict.getRemoteContentAsString();

        // Use the proper LCS-based diff algorithm with 0 context lines
        DiffResult diffResult = TextDiffUtil.computeDiff(localContent, remoteContent, 0);

        if (!diffResult.hasChanges()) {
            // No differences - return content as-is
            return List.of(new MergeSegment(localContent, null));
        }

        String[] localLines = splitContentLines(localContent);
        String[] remoteLines = splitContentLines(remoteContent);
        List<MergeSegment> segments = new ArrayList<>();

        // Collect all changed line numbers from local and remote
        java.util.Set<Integer> changedLocalLines = new java.util.HashSet<>();
        java.util.Set<Integer> changedRemoteLines = new java.util.HashSet<>();

        for (DiffHunk hunk : diffResult.getHunks()) {
            for (DiffLine line : hunk.getLines()) {
                if (line.getType() == DiffLineType.REMOVED) {
                    changedLocalLines.add(line.getLocalLineNumber());
                } else if (line.getType() == DiffLineType.ADDED) {
                    changedRemoteLines.add(line.getRemoteLineNumber());
                }
            }
        }

        // Build output by iterating through both files simultaneously
        int localIdx = 0; // 0-based
        int remoteIdx = 0; // 0-based

        while (localIdx < localLines.length || remoteIdx < remoteLines.length) {
            int localLineNum = localIdx + 1; // 1-based
            int remoteLineNum = remoteIdx + 1; // 1-based

            boolean localChanged = changedLocalLines.contains(localLineNum);
            boolean remoteChanged = changedRemoteLines.contains(remoteLineNum);

            if (!localChanged && !remoteChanged) {
                // Both unchanged - output the line
                if (localIdx < localLines.length) {
                    segments.add(new MergeSegment(localLines[localIdx] + "\n", null));
                }
                localIdx++;
                remoteIdx++;
            } else {
                // At least one side has a change - collect the conflict block
                List<String> localBlockLines = new ArrayList<>();
                List<String> remoteBlockLines = new ArrayList<>();

                // Collect consecutive changed lines from local
                while (localIdx < localLines.length && changedLocalLines.contains(localIdx + 1)) {
                    localBlockLines.add(localLines[localIdx]);
                    localIdx++;
                }

                // Collect consecutive changed lines from remote
                while (remoteIdx < remoteLines.length
                        && changedRemoteLines.contains(remoteIdx + 1)) {
                    remoteBlockLines.add(remoteLines[remoteIdx]);
                    remoteIdx++;
                }

                // Write conflict markers
                segments.add(new MergeSegment("<<<<<<< LOCAL\n", DiffPaneSupport.HEADER_BG_COLOR));
                for (String line : localBlockLines) {
                    segments.add(new MergeSegment(line + "\n", DiffPaneSupport.REMOVED_COLOR));
                }
                segments.add(new MergeSegment("=======\n", DiffPaneSupport.HEADER_BG_COLOR));
                for (String line : remoteBlockLines) {
                    segments.add(new MergeSegment(line + "\n", DiffPaneSupport.ADDED_COLOR));
                }
                segments.add(new MergeSegment(">>>>>>> REMOTE\n", DiffPaneSupport.HEADER_BG_COLOR));
            }
        }

        return segments;
    }

    /**
     * Splits file content into real lines. Unlike {@code split("\n", -1)}, an empty file yields no
     * lines and the empty element after a trailing newline is not treated as an extra line;
     * emitting that phantom line as {@code "" + "\n"} is what added blank lines around conflicts.
     * Internal blank lines are preserved because only one trailing element is dropped.
     */
    private static String[] splitContentLines(String content) {
        if (content == null || content.isEmpty()) {
            return new String[0];
        }
        String[] lines = content.split("\n", -1);
        if (lines.length > 1 && lines[lines.length - 1].isEmpty()) {
            return Arrays.copyOf(lines, lines.length - 1);
        }
        return lines;
    }

    public Resolution getResolution() {
        if (keepLocalRadio.isSelected()) {
            return Resolution.KEEP_LOCAL;
        } else if (keepRemoteRadio.isSelected()) {
            return Resolution.KEEP_REMOTE;
        } else if (mergeRadio.isSelected()) {
            return Resolution.MERGE;
        }
        return Resolution.KEEP_LOCAL;
    }

    @Override
    public ConflictInfo.Resolution getConflictResolution() {
        return switch (getResolution()) {
            case KEEP_LOCAL -> ConflictInfo.Resolution.KEEP_LOCAL;
            case KEEP_REMOTE -> ConflictInfo.Resolution.KEEP_REMOTE;
            case MERGE -> ConflictInfo.Resolution.MERGE;
        };
    }

    public String getMergedContent() {
        if (!mergeAvailable) {
            // A merge built from content that was never read must never reach the caller.
            return null;
        }
        if (mergeRadio.isSelected()) {
            // JTextPane.getText() rewrites newlines to the platform separator; read the document
            // so the merged bytes keep the files' own line endings.
            try {
                javax.swing.text.Document document = mergeTextArea.getDocument();
                return document.getText(0, document.getLength()).replace("\r\n", "\n");
            } catch (BadLocationException e) {
                return mergeTextArea.getText().replace("\r\n", "\n");
            }
        }
        return null;
    }

    // Package-private accessors for the choice controls: the dialog drives them in tests to check
    // how a selection maps onto a resolution and an apply target.
    javax.swing.JRadioButton getKeepLocalRadio() {
        return keepLocalRadio;
    }

    javax.swing.JRadioButton getKeepRemoteRadio() {
        return keepRemoteRadio;
    }

    javax.swing.JRadioButton getMergeRadio() {
        return mergeRadio;
    }

    javax.swing.JTextPane getMergeTextArea() {
        return mergeTextArea;
    }

    /** Whether the manual merge option is offered for this conflict. */
    public boolean isMergeAvailable() {
        return mergeAvailable;
    }
}
