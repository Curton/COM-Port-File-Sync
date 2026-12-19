package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Unit tests for {@link GitStatusUtil}. */
class GitStatusUtilTest {

    // ---- parseGitStatusShort: deterministic parser tests ----

    @Test
    void parseEmptyOrNullReturnsEmpty() {
        assertTrue(GitStatusUtil.parseGitStatusShort(null).isEmpty());
        assertTrue(GitStatusUtil.parseGitStatusShort("").isEmpty());
        assertTrue(GitStatusUtil.parseGitStatusShort("   \n\n").isEmpty());
    }

    @ParameterizedTest
    @MethodSource("statusLineCases")
    void parseStatusLineReportsExpectedPaths(String line, Set<String> expectedPaths) {
        assertEquals(expectedPaths, GitStatusUtil.parseGitStatusShort(line));
    }

    private static Stream<Arguments> statusLineCases() {
        return Stream.of(
                // Leading status columns (including the space before M/D) must be preserved.
                arguments(" M src/Main.java\n", Set.of("src/Main.java")),
                arguments("A  new.txt\n", Set.of("new.txt")),
                arguments("?? untracked.txt\n", Set.of("untracked.txt")),
                arguments(" D gone.txt\n", Set.of("gone.txt")),
                // Rename/copy entries contribute BOTH sides of the arrow.
                arguments("R  old.txt -> new.txt\n", Set.of("old.txt", "new.txt")),
                arguments("C  orig.txt -> copy.txt\n", Set.of("orig.txt", "copy.txt")));
    }

    @Test
    void parseQuotedPathWithSpace() {
        Set<String> paths = GitStatusUtil.parseGitStatusShort("?? \"my file.txt\"\n");
        assertEquals(Set.of("my file.txt"), paths);
    }

    @Test
    void parseOctalEscapedNonAscii() {
        // "caf\303\251.txt" decodes (UTF-8) to "café.txt"
        Set<String> paths = GitStatusUtil.parseGitStatusShort("?? \"caf\\303\\251.txt\"\n");
        assertEquals(Set.of("café.txt"), paths);
    }

    @Test
    void parseQuotedRawNonAsciiPathWithSpace() {
        // With core.quotePath=false git leaves non-ASCII characters raw inside the quotes
        // (paths are still quoted because they contain a space).
        Set<String> paths = GitStatusUtil.parseGitStatusShort("?? \"中文 空格.txt\"\n");
        assertEquals(Set.of("中文 空格.txt"), paths);
    }

    @Test
    void dequoteQuotedPathWithRawAndOctalEscapedNonAscii() {
        assertEquals("中文\t空格.txt", GitStatusUtil.dequoteGitPath("\"中文\\t空格.txt\""));
        assertEquals("café 中文.txt", GitStatusUtil.dequoteGitPath("\"caf\\303\\251 中文.txt\""));
    }

    @Test
    void parseMixedMultipleLinesPreservesOrder() {
        String output =
                " M src/Main.java\n"
                        + "A  docs/readme.md\n"
                        + "?? tmp/untracked.log\n"
                        + " D obsolete/old.bin\n"
                        + "R  renamed/from.txt -> renamed/to.txt\n";
        Set<String> paths = GitStatusUtil.parseGitStatusShort(output);
        assertEquals(
                Set.of(
                        "src/Main.java",
                        "docs/readme.md",
                        "tmp/untracked.log",
                        "obsolete/old.bin",
                        "renamed/from.txt",
                        "renamed/to.txt"),
                paths);
        // LinkedHashSet preserves insertion order; verify the first reported entry.
        Iterator<String> it = paths.iterator();
        assertEquals("src/Main.java", it.next());
        assertEquals("docs/readme.md", it.next());
    }

    @Test
    void parseCrlfLineEndings() {
        Set<String> paths = GitStatusUtil.parseGitStatusShort(" M a.txt\r\n?? b.txt\r\n");
        assertEquals(Set.of("a.txt", "b.txt"), paths);
    }

    @Test
    void parseIgnoresShortLines() {
        Set<String> paths = GitStatusUtil.parseGitStatusShort("XY\n M ok.txt\n");
        assertEquals(Set.of("ok.txt"), paths);
    }

    // ---- dequoteGitPath: direct package-private tests ----

    @Test
    void dequoteUnquotedPathNormalizesBackslashes() {
        assertEquals("dir/file.txt", GitStatusUtil.dequoteGitPath("dir\\file.txt"));
    }

    @Test
    void dequoteQuotedPathWithEscapedQuoteAndBackslash() {
        // "a\"b\\c.txt" -> a"b\c.txt -> normalized a"b/c.txt
        assertEquals("a\"b/c.txt", GitStatusUtil.dequoteGitPath("\"a\\\"b\\\\c.txt\""));
    }

    @Test
    void dequoteQuotedPathWithTabEscape() {
        assertEquals("a\tb.txt", GitStatusUtil.dequoteGitPath("\"a\\tb.txt\""));
    }

    @Test
    void dequoteQuotedPathWithNewlineAndCarriageReturnEscapes() {
        assertEquals("a\nb\rc.txt", GitStatusUtil.dequoteGitPath("\"a\\nb\\rc.txt\""));
    }

    @Test
    void dequoteQuotedPathWithShortAndFullOctalEscapes() {
        assertEquals("A", GitStatusUtil.dequoteGitPath("\"\\101\""));
        assertEquals("a\u0007b", GitStatusUtil.dequoteGitPath("\"a\\7b\""));
        assertEquals("a\u003fb", GitStatusUtil.dequoteGitPath("\"a\\77b\""));
    }

    @Test
    void dequoteQuotedPathStopsOctalRunAtNonOctalDigit() {
        assertEquals("a\u0001xb", GitStatusUtil.dequoteGitPath("\"a\\1xb\""));
    }

    @Test
    void dequoteQuotedPathKeepsUnknownEscapesVerbatim() {
        assertEquals("aqb", GitStatusUtil.dequoteGitPath("\"a\\qb\""));
    }

    @Test
    void dequoteQuotedPathFlushesEscapedBytesAtTheEnd() {
        assertEquals("ab\t", GitStatusUtil.dequoteGitPath("\"ab\\t\""));
        assertEquals("café", GitStatusUtil.dequoteGitPath("\"caf\\303\\251\""));
    }

    @Test
    void dequoteQuotedPathWithTrailingBackslashNormalizesIt() {
        assertEquals("a/", GitStatusUtil.dequoteGitPath("\"a\\\""));
    }

    @Test
    void dequoteEmptyQuotedPathIsEmpty() {
        assertEquals("", GitStatusUtil.dequoteGitPath("\"\""));
    }

    @Test
    void getChangedFilesRejectsNullWorkingDir() {
        IOException ex =
                assertThrows(IOException.class, () -> GitStatusUtil.getChangedFiles(null, 1000L));
        assertTrue(ex.getMessage().contains("workingDir is null"), ex.getMessage());
        assertThrows(IOException.class, () -> GitStatusUtil.getChangedFiles(null));
    }

    @Test
    void isProgramUnavailableRejectsMessagesWithoutErrorCode() {
        assertFalse(
                GitStatusUtil.isProgramUnavailable(
                        new IOException("Cannot run program \"git\": something else")));
        assertFalse(GitStatusUtil.isProgramUnavailable(new IOException("plain failure")));
    }

    @Test
    void getChangedFilesAbortsWhenInterrupted(@TempDir Path tempDir) throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");
        File repo = tempDir.toFile();
        runGit(repo, "init");
        Thread.currentThread().interrupt();
        try {
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () -> GitStatusUtil.getChangedFiles(repo, DEFAULT_TIMEOUT_FOR_TEST));
            assertTrue(ex.getMessage().contains("interrupted"), ex.getMessage());
        } finally {
            Thread.interrupted(); // clear the interrupt flag for the remaining tests
        }
    }

    private static final long DEFAULT_TIMEOUT_FOR_TEST = 5000L;

    @Test
    void relativizeReturnsEmptyWhenWorkingDirIsOutsideTheRepoTree(@TempDir Path tempDir) {
        Path repoRoot = tempDir.resolve("repo");
        Path outside = tempDir.resolve("other");
        assertEquals(
                Set.of(), GitStatusUtil.relativizeToWorkingDir(Set.of("a.txt"), repoRoot, outside));
    }

    @Test
    void startGitProcessUsesPlainGitWhenAvailable(@TempDir Path tempDir) throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping");
        Process process =
                GitStatusUtil.startGitProcess(List.of("--version"), tempDir.toFile(), List.of());
        try {
            assertNotNull(process);
            assertEquals("git", GitStatusUtil.lastUsedExecutable());
            assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            process.destroyForcibly();
        }
    }

    // ---- relativizeToWorkingDir: repo-root -> working-dir path conversion ----

    @Test
    void relativizeReturnsInputWhenWorkingDirIsRepoRoot(@TempDir Path tempDir) {
        Set<String> in = Set.of("a.txt", "dir/b.txt");
        assertEquals(in, GitStatusUtil.relativizeToWorkingDir(in, tempDir, tempDir));
    }

    @Test
    void relativizeStripsSubdirectoryPrefixAndDropsOutsidePaths(@TempDir Path tempDir) {
        Path sub = tempDir.resolve("sub");
        Set<String> in = Set.of("sub/inside.txt", "root.txt", "sub", "other/sub2.txt");
        // Only files under "sub" belong to the sync folder; a path equal to the folder itself
        // ("sub") is dropped too.
        assertEquals(Set.of("inside.txt"), GitStatusUtil.relativizeToWorkingDir(in, tempDir, sub));
    }

    @Test
    void relativizeResolvesSymlinkedWorkingDirAgainstRealRepoRoot(@TempDir Path tempDir)
            throws Exception {
        // git rev-parse --show-toplevel reports the real path (on macOS /var -> /private/var),
        // while the working dir may be supplied through a symlink. The paths must still match
        // instead of silently returning an empty set.
        Path realRepo = tempDir.toRealPath();
        Path realSub = Files.createDirectories(realRepo.resolve("sub"));
        Path link = tempDir.resolveSibling(tempDir.getFileName() + "-link");
        try {
            Files.createSymbolicLink(link, realRepo);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links are not supported here: " + e.getMessage());
        }
        try {
            Set<String> in = Set.of("root.txt", "sub/a.txt");
            assertEquals(
                    Set.of("a.txt"),
                    GitStatusUtil.relativizeToWorkingDir(in, realRepo, link.resolve("sub")));
            assertTrue(Files.isDirectory(realSub));
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void relativizeReturnsEmptyWhenWorkingDirOutsideRepoRoot(@TempDir Path tempDir) {
        Path other = tempDir.resolve("other");
        assertEquals(
                Set.of(), GitStatusUtil.relativizeToWorkingDir(Set.of("a.txt"), tempDir, other));
    }

    // ---- git executable fallback: probed when plain "git" cannot be launched ----

    @ParameterizedTest
    @MethodSource("programUnavailableMessages")
    void isProgramUnavailable_classifiesLaunchFailures(String message, boolean expected) {
        assertEquals(expected, GitStatusUtil.isProgramUnavailable(new IOException(message)));
    }

    private static Stream<Arguments> programUnavailableMessages() {
        return Stream.of(
                // The "git" executable itself cannot be launched: missing, denied, or blocked.
                arguments("Cannot run program \"git\": CreateProcess error=2, 系统找不到指定的文件。", true),
                arguments("Cannot run program \"git\": error=2, No such file or directory", true),
                // Corporate machines block the PATH-resolved git.exe via group policy (seen in the
                // field).
                arguments(
                        "Cannot run program \"git\" (in directory \"D:\\x\"): "
                                + "CreateProcess error=1260, 组策略阻止了这个程序。",
                        true),
                arguments("Cannot run program \"git\": CreateProcess error=5, 拒绝访问。", true),
                // git ran but failed on its own, or an error unrelated to the executable itself -
                // the message must pass through untouched and no fallback probing may run.
                arguments(
                        "fatal: not a git repository (or any of the parent directories): .git",
                        false),
                arguments("Cannot run program \"git\": CreateProcess error=267, 目录名称无效。", false),
                arguments(null, false));
    }

    @Test
    void candidatesIncludeStandardRootsAndRemoteMachineRoot() {
        List<String> candidates = GitStatusUtil.gitExecutableCandidates();
        String programFiles = System.getenv("ProgramFiles");
        if (programFiles != null) {
            assertTrue(
                    candidates.contains(programFiles + "\\Git\\cmd\\git.exe"),
                    "expected machine-wide Git for Windows location in: " + candidates);
        }
        // The remote machine's custom install root: git-bash.exe works there while the
        // PATH-resolved git.exe is blocked, so cmd/bin/mingw64/usr layouts are all probed.
        assertTrue(candidates.contains("D:\\appl\\git\\cmd\\git.exe"));
        assertTrue(candidates.contains("D:\\appl\\git\\bin\\git.exe"));
        assertTrue(candidates.contains("D:\\appl\\git\\mingw64\\bin\\git.exe"));
        assertTrue(candidates.contains("D:\\appl\\git\\usr\\bin\\git.exe"));
        assertTrue(candidates.contains("/usr/bin/git"));
    }

    @Test
    void startFromCandidatesFallsBackThroughCandidates(@TempDir Path tempDir) throws Exception {
        // A directory named git.exe must be skipped, an existing but non-launchable file must
        // fail the attempt and let the loop continue, and the first launchable candidate wins.
        // Called directly (bypassing the plain-"git" attempt) so the probe is deterministic.
        Path dirNamedGitExe = tempDir.resolve("Git").resolve("cmd").resolve("git.exe");
        Files.createDirectories(dirNamedGitExe);
        Path badExe = tempDir.resolve("Broken").resolve("cmd").resolve("git.exe");
        writeUnlaunchableExecutable(badExe);
        String exeName =
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? "java.exe"
                        : "java";
        Path javaBin = Paths.get(System.getProperty("java.home"), "bin", exeName);
        assumeTrue(Files.isRegularFile(javaBin), "java executable not found");

        Process process =
                GitStatusUtil.startFromCandidates(
                        List.of("-version"),
                        tempDir.toFile(),
                        List.of(dirNamedGitExe.toString(), badExe.toString(), javaBin.toString()));
        try {
            assertNotNull(process);
            assertEquals(javaBin.toString(), GitStatusUtil.lastUsedExecutable());
        } finally {
            process.destroy();
        }
    }

    @Test
    void startFromCandidatesThrowsFriendlyErrorWhenNoCandidateIsLaunchable(@TempDir Path tempDir)
            throws Exception {
        // Only a directory (skipped, never attempted) and a missing path: no candidate is even
        // tried, so the plain "not found" message is thrown.
        Path dirNamedGitExe = tempDir.resolve("Git").resolve("cmd").resolve("git.exe");
        Files.createDirectories(dirNamedGitExe);
        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                GitStatusUtil.startFromCandidates(
                                        List.of("--version"),
                                        tempDir.toFile(),
                                        List.of(
                                                dirNamedGitExe.toString(),
                                                tempDir.resolve("nope")
                                                        .resolve("cmd")
                                                        .resolve("git.exe")
                                                        .toString())));
        assertTrue(ex.getMessage().contains("executable not found"), ex.getMessage());
    }

    @Test
    void startFromCandidatesReportsLastErrorWhenCandidatesExistButFailToStart(@TempDir Path tempDir)
            throws Exception {
        // A candidate that exists but cannot launch (corrupt/unsupported binary) is attempted,
        // recorded as the last error, and reported with the OS error text for escalation.
        Path badExe = tempDir.resolve("Broken").resolve("cmd").resolve("git.exe");
        writeUnlaunchableExecutable(badExe);
        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                GitStatusUtil.startFromCandidates(
                                        List.of("--version"),
                                        tempDir.toFile(),
                                        List.of(badExe.toString())));
        assertTrue(ex.getMessage().contains("any known install location"), ex.getMessage());
        assertNotNull(ex.getCause());
    }

    /**
     * Create a file that exists and is executable but fails to launch on every platform. A script
     * whose shebang points to a non-existent interpreter makes POSIX exec fail with ENOENT, and
     * Windows CreateProcess rejects the non-PE file. A plain text file without a shebang is not
     * portable: POSIX shells fall back to /bin/sh on ENOEXEC and launch it successfully (exit code
     * 127), so {@code ProcessBuilder.start()} would not throw.
     */
    private static void writeUnlaunchableExecutable(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path missingInterpreter = file.getParent().resolve("no-such-interpreter");
        Files.writeString(file, "#!" + missingInterpreter + "\n");
        makeExecutable(file);
    }

    /** Make a file executable on POSIX filesystems; Windows needs no chmod for isExecutable. */
    private static void makeExecutable(Path file) throws IOException {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException ignored) {
            // Windows filesystem: Files.isExecutable accepts any accessible regular file.
        }
    }

    // ---- getChangedFiles: integration test guarded by git availability ----

    @Test
    void getChangedFilesReportsModifiedAndUntracked(@TempDir Path tempDir) throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");

        File repo = tempDir.toFile();
        runGit(repo, "init");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "Test User");
        // Commit a baseline file so a later modification shows up as " M".
        Path committed = tempDir.resolve("committed.txt");
        Files.writeString(committed, "v1\n", StandardCharsets.UTF_8);
        runGit(repo, "add", "committed.txt");
        runGit(repo, "commit", "-m", "baseline");

        // Modify the tracked file and add an untracked file.
        Files.writeString(committed, "v2\n", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("untracked.txt"), "new\n", StandardCharsets.UTF_8);

        Set<String> changed = GitStatusUtil.getChangedFiles(repo);
        assertNotNull(changed);
        assertFalse(changed.isEmpty());
        assertTrue(changed.contains("committed.txt"), "expected modified file in: " + changed);
        assertTrue(changed.contains("untracked.txt"), "expected untracked file in: " + changed);
    }

    @Test
    void getChangedFilesReadsRawNonAsciiQuotedPathWhenQuotePathDisabled(@TempDir Path tempDir)
            throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");
        File repo = tempDir.toFile();
        runGit(repo, "init");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "Test User");
        runGit(repo, "config", "core.quotePath", "false");
        // Space forces quoting even with core.quotePath=false; non-ASCII stays raw inside quotes.
        Files.writeString(tempDir.resolve("中文 空格.txt"), "new\n", StandardCharsets.UTF_8);

        Set<String> changed = GitStatusUtil.getChangedFiles(repo);
        assertTrue(changed.contains("中文 空格.txt"), "expected non-ASCII path in: " + changed);
    }

    @Test
    void getChangedFilesRelativizesToSubDirectoryAndExpandsUntrackedDirs(@TempDir Path tempDir)
            throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");

        Path repoDir = tempDir.toRealPath();
        File repo = repoDir.toFile();
        runGit(repo, "init");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "Test User");
        Path rootFile = repoDir.resolve("root.txt");
        Path sub = repoDir.resolve("sub");
        Files.createDirectories(sub);
        Path subFile = sub.resolve("sub.txt");
        Files.writeString(rootFile, "v1\n", StandardCharsets.UTF_8);
        Files.writeString(subFile, "v1\n", StandardCharsets.UTF_8);
        runGit(repo, "add", ".");
        runGit(repo, "commit", "-m", "baseline");

        // Modify both tracked files and add a file inside a NEW (wholly untracked) directory.
        Files.writeString(rootFile, "v2\n", StandardCharsets.UTF_8);
        Files.writeString(subFile, "v2\n", StandardCharsets.UTF_8);
        Path newDir = sub.resolve("newdir");
        Files.createDirectories(newDir);
        Files.writeString(newDir.resolve("newfile.txt"), "new\n", StandardCharsets.UTF_8);

        // Sync folder is a subdirectory of the repo: paths must be relative to it, the modified
        // root-level file is outside and dropped, and the untracked directory is expanded
        // file-by-file (git collapses it to "?? newdir/" without --untracked-files=all).
        Set<String> changed = GitStatusUtil.getChangedFiles(sub.toFile());
        assertEquals(Set.of("sub.txt", "newdir/newfile.txt"), changed);

        // From the repo root the same changes report repo-root-relative paths.
        Set<String> fromRoot = GitStatusUtil.getChangedFiles(repo);
        assertEquals(Set.of("root.txt", "sub/sub.txt", "sub/newdir/newfile.txt"), fromRoot);
    }

    @Test
    void getChangedFilesThrowsForNonRepository(@TempDir Path tempDir) {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");
        File notARepo = tempDir.toFile();
        try {
            GitStatusUtil.getChangedFiles(notARepo);
            org.junit.jupiter.api.Assertions.fail(
                    "expected IOException for directory outside a git repository");
        } catch (IOException expected) {
            // Expected: git status fails outside a repository.
        }
    }

    @Test
    void getChangedFilesTimesOutWhenDeadlineIsZero(@TempDir Path tempDir) throws Exception {
        assumeTrue(isGitAvailable(), "git is not installed; skipping integration test");
        // A real (empty) repository keeps `git status` a valid runnable command. With timeoutMs=0
        // the package-private overload calls Process.waitFor(0, MILLISECONDS) immediately after
        // start(), when the just-launched git process has not yet terminated, so waitFor returns
        // false deterministically (no race with a fast exit) and the timeout path is taken.
        File repo = tempDir.toFile();
        runGit(repo, "init");
        IOException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        IOException.class, () -> GitStatusUtil.getChangedFiles(repo, 0L));
        org.junit.jupiter.api.Assertions.assertTrue(
                ex.getMessage().contains("timed out"),
                "expected a timeout message, got: " + ex.getMessage());
    }

    /** Best-effort check that a {@code git} executable is on PATH. */
    private static boolean isGitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            int exit = p.waitFor();
            return exit == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void runGit(File workingDir, String... args)
            throws IOException, InterruptedException {
        String[] full = new String[args.length + 1];
        full[0] = "git";
        System.arraycopy(args, 0, full, 1, args.length);
        ProcessBuilder pb =
                new ProcessBuilder(full).directory(workingDir).redirectErrorStream(true);
        Process p = pb.start();
        // Drain output.
        byte[] out = p.getInputStream().readAllBytes();
        int exit = p.waitFor();
        if (exit != 0) {
            throw new IOException(
                    "git "
                            + String.join(" ", args)
                            + " failed (exit "
                            + exit
                            + "): "
                            + new String(out, StandardCharsets.UTF_8));
        }
    }
}
