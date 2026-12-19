package com.filesync.sync;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs {@code git status --short --porcelain} in a working directory and parses the output into a
 * set of paths relative to that working directory (forward-slash separated).
 *
 * <p>{@code git status} always reports repo-root-relative paths, even when run inside a
 * subdirectory, so the repository root is resolved via {@code git rev-parse --show-toplevel} and
 * the output paths are relativized back to the working directory (paths elsewhere in the repository
 * are dropped). {@code --untracked-files=all} is passed so files inside a wholly untracked
 * directory are listed individually instead of the directory being collapsed into a single {@code
 * ?? dir/} entry.
 *
 * <p>Supports the standard porcelain v1 quoting: paths containing spaces or special characters are
 * wrapped in double quotes, and non-ASCII bytes are octal-escaped as {@code \nnn}. Rename and copy
 * entries ({@code R}/{@code C}) report both the source and destination paths separated by {@code "
 * -> "}.
 *
 * <p>When {@code git} is not runnable from PATH (Git for Windows installed without "add to PATH"),
 * common install locations are probed — including {@code D:\appl\git} on the remote machine —
 * before giving up with an explicit "executable not found" error.
 */
public final class GitStatusUtil {

    private GitStatusUtil() {}

    /** Default deadline (ms) for a {@code git status} run; matches the folder-context timeout. */
    static final long DEFAULT_TIMEOUT_MS = 5000L;

    /** The git executable the most recent invocation actually used ("git" when from PATH). */
    private static volatile String lastUsedExecutable = "git";

    /**
     * Diagnostic for the log: which git executable the last run launched — plain {@code git} when
     * PATH worked, or the full path of the install-location fallback that was probed.
     */
    public static String lastUsedExecutable() {
        return lastUsedExecutable;
    }

    /**
     * Run {@code git -C <workingDir> rev-parse --show-toplevel} and {@code git -C <workingDir>
     * status --short --porcelain --untracked-files=all}, returning the set of changed paths
     * relative to {@code workingDir} (forward-slash separated). Each git invocation enforces a 5s
     * deadline.
     *
     * @param workingDir the repository working tree root (or any path inside it)
     * @return a possibly-empty set of changed relative paths
     * @throws IOException if git is not installed, {@code workingDir} is not inside a git
     *     repository, a command fails, or it does not finish within 5 seconds
     */
    public static Set<String> getChangedFiles(File workingDir) throws IOException {
        return getChangedFiles(workingDir, DEFAULT_TIMEOUT_MS);
    }

    /**
     * Run {@code git rev-parse --show-toplevel} and {@code git status --short --porcelain
     * --untracked-files=all} in {@code workingDir} with an explicit deadline per invocation.
     *
     * <p>Output is drained on a daemon background thread so a hung or verbose process cannot
     * deadlock the OS pipe buffer, and so the foreground {@link Process#waitFor(long, TimeUnit)}
     * can actually enforce {@code timeoutMs}. If the deadline elapses the process is destroyed
     * (then destroyed forcibly if still alive) and an {@link IOException} is thrown.
     *
     * @param timeoutMs maximum time to wait for each git invocation to terminate; {@code 0} reports
     *     a timeout immediately when the just-started process has not yet exited (used by tests)
     * @throws IOException on null working dir, git failure, interruption, or timeout
     */
    static Set<String> getChangedFiles(File workingDir, long timeoutMs) throws IOException {
        if (workingDir == null) {
            throw new IOException("workingDir is null");
        }
        File dir = workingDir.getAbsoluteFile();
        // git status reports repo-root-relative paths even when run inside a subdirectory, which
        // would never match sync-folder-relative preview paths. Resolve the repo root first so the
        // result can be relativized back to the sync folder.
        String rootOutput = runGit(List.of("rev-parse", "--show-toplevel"), dir, timeoutMs).trim();
        if (rootOutput.isEmpty()) {
            throw new IOException("could not resolve git repository root");
        }
        String statusOutput =
                runGit(
                        List.of("status", "--short", "--porcelain", "--untracked-files=all"),
                        dir,
                        timeoutMs);
        Set<String> repoPaths = parseGitStatusShort(statusOutput);
        return relativizeToWorkingDir(repoPaths, Paths.get(rootOutput), dir.toPath());
    }

    /** Spawn {@code git <args>} in {@code dir} and return the merged stdout/stderr output. */
    private static String runGit(List<String> args, File dir, long timeoutMs) throws IOException {
        Process process = startGitProcess(args, dir);

        // Drain stdout/stderr on a daemon thread so a hung or chatty git can't block the pipe and
        // waitFor(timeoutMs) below enforces the deadline rather than waiting on EOF.
        StringBuilder output = new StringBuilder();
        Thread drain =
                new Thread(
                        () -> {
                            try (BufferedReader reader =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    process.getInputStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = reader.readLine()) != null) {
                                    output.append(line).append('\n');
                                }
                            } catch (IOException ignored) {
                                // Best-effort drain; failures surface via exit code or timeout.
                            }
                        },
                        "GitStatusUtil-drain");
        drain.setDaemon(true);
        drain.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroy();
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            throw new IOException("git status interrupted", e);
        }
        if (!finished) {
            process.destroy();
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            throw new IOException("timed out after " + (timeoutMs / 1000) + "s");
        }
        int exitCode = process.exitValue();
        // The process has terminated; let the drain thread reach EOF and finish capturing output.
        try {
            drain.join(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (exitCode != 0) {
            String msg = output.toString().trim();
            if (msg.isEmpty()) {
                msg = "git " + args.get(0) + " failed with exit code " + exitCode;
            }
            throw new IOException(msg);
        }
        return output.toString();
    }

    /**
     * Start {@code git <args>} in {@code dir}. When plain {@code git} cannot be started because the
     * executable is missing or unavailable (not on PATH, or blocked by corporate policy such as
     * CreateProcess error=1260), the known install locations are probed in order and the first one
     * that actually launches is used; candidates that exist but fail to start are skipped and the
     * probe continues. Which executable was used is recorded in {@link #lastUsedExecutable()}.
     */
    private static Process startGitProcess(List<String> args, File dir) throws IOException {
        return startGitProcess(args, dir, gitExecutableCandidates());
    }

    /** See the candidate-list overload; probes the default install locations. */
    static Process startGitProcess(List<String> args, File dir, List<String> candidates)
            throws IOException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(dir.getAbsolutePath());
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.directory(dir);
        try {
            Process process = pb.start();
            lastUsedExecutable = "git";
            return process;
        } catch (IOException startError) {
            if (!isProgramUnavailable(startError)) {
                throw startError;
            }
        }
        return startFromCandidates(args, dir, candidates);
    }

    /**
     * Launch {@code git <args>} from the first known install location that actually starts. Each
     * existing candidate is really attempted - one that exists but is blocked or corrupt is
     * recorded as the last error and the probe continues.
     */
    static Process startFromCandidates(List<String> args, File dir, List<String> candidates)
            throws IOException {
        IOException lastStartError = null;
        for (String candidate : candidates) {
            Path path = Paths.get(candidate);
            if (!Files.isRegularFile(path) || !Files.isExecutable(path)) {
                continue;
            }
            List<String> command = new ArrayList<>();
            command.add(candidate);
            command.add("-C");
            command.add(dir.getAbsolutePath());
            command.addAll(args);
            ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
            pb.directory(dir);
            try {
                Process process = pb.start();
                lastUsedExecutable = candidate;
                return process;
            } catch (IOException startError) {
                lastStartError = startError;
            }
        }
        if (lastStartError != null) {
            // Keep the OS error (e.g. "CreateProcess error=1260, 组策略阻止了这个程序。") - it
            // names the blocked location and is what the user needs to escalate to IT.
            throw new IOException(
                    "git could not be started from any known install location - last attempt: "
                            + lastStartError.getMessage(),
                    lastStartError);
        }
        // Human-readable instead of the OS-localized "CreateProcess error=2, ...".
        throw new IOException("executable not found - install Git or add it to PATH");
    }

    /**
     * Whether an {@link IOException} from {@link ProcessBuilder#start()} means this executable
     * could not be launched and a different one might work: file not found (error=2), access denied
     * (error=5), or blocked by group policy (error=1260). Git running and failing on its own (e.g.
     * "fatal: not a git repository") is not affected. The error code is parsed exactly - a
     * substring match would confuse error=2 with error=267 (invalid directory).
     */
    static boolean isProgramUnavailable(IOException e) {
        String msg = e.getMessage();
        if (msg == null || !msg.startsWith("Cannot run program")) {
            return false;
        }
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("error=(\\d+)").matcher(msg);
        if (!matcher.find()) {
            return false;
        }
        int code = Integer.parseInt(matcher.group(1));
        return code == 2 || code == 5 || code == 1260;
    }

    /**
     * Known git.exe locations probed when {@code git} on PATH cannot be launched, in priority
     * order: Git for Windows install roots (machine-wide, 32-bit, per-user, and the remote
     * machine's custom root — each root's {@code cmd}, {@code bin}, {@code mingw64\bin} and {@code
     * usr\bin} layouts), scoop shims, then POSIX defaults.
     */
    static List<String> gitExecutableCandidates() {
        List<String> out = new ArrayList<>();
        String programFiles = System.getenv("ProgramFiles");
        String programFilesX86 = System.getenv("ProgramFiles(x86)");
        String localAppData = System.getenv("LOCALAPPDATA");
        String userProfile = System.getenv("USERPROFILE");
        addInstallRoot(out, programFiles != null ? programFiles + "\\Git" : null);
        addInstallRoot(out, programFilesX86 != null ? programFilesX86 + "\\Git" : null);
        addInstallRoot(out, localAppData != null ? localAppData + "\\Programs\\Git" : null);
        // Custom install root on the remote machine (git not added to PATH there).
        addInstallRoot(out, "D:\\appl\\git");
        if (userProfile != null) {
            out.add(userProfile + "\\scoop\\shims\\git.exe");
        }
        out.add("/usr/bin/git");
        out.add("/usr/local/bin/git");
        out.add("/opt/homebrew/bin/git");
        return out;
    }

    /** Add a Git for Windows install root's known git.exe layouts (cmd, bin, mingw64, usr). */
    private static void addInstallRoot(List<String> out, String root) {
        if (root == null || root.isBlank()) {
            return;
        }
        out.add(root + "\\cmd\\git.exe");
        out.add(root + "\\bin\\git.exe");
        out.add(root + "\\mingw64\\bin\\git.exe");
        out.add(root + "\\usr\\bin\\git.exe");
    }

    /**
     * Convert repo-root-relative git paths to paths relative to {@code workingDir}. Paths outside
     * {@code workingDir} (git reports the whole repository, the sync folder may be a subdirectory
     * of it) are dropped; a path equal to {@code workingDir} itself is dropped too.
     *
     * @param repoRootPaths repo-root-relative forward-slash paths
     * @param repoRoot the repository root as reported by {@code git rev-parse --show-toplevel}
     * @param workingDir the directory the caller wants paths relative to
     * @return working-dir-relative paths; empty if {@code workingDir} is not inside {@code
     *     repoRoot} or is the root itself
     */
    static Set<String> relativizeToWorkingDir(
            Set<String> repoRootPaths, Path repoRoot, Path workingDir) {
        // Resolve symlinks before comparing: git reports the repository root with symlinks
        // resolved (on macOS /var is a symlink to /private/var, so a temp dir under /var yields a
        // root of /private/var/...), while the caller's working dir may keep the symlinked form.
        // Comparing the unresolved paths would make startsWith fail and silently drop every path.
        Path root = canonicalize(repoRoot);
        Path work = canonicalize(workingDir);
        if (!work.startsWith(root)) {
            // Not inside the repository (should not happen: git resolves the repo by walking up
            // from the working dir). No git path can be inside it either.
            return Set.of();
        }
        String prefix = root.relativize(work).toString().replace('\\', '/');
        if (prefix.isEmpty()) {
            return repoRootPaths;
        }
        String dirPrefix = prefix + "/";
        Set<String> result = new LinkedHashSet<>();
        for (String path : repoRootPaths) {
            if (path.startsWith(dirPrefix)) {
                result.add(path.substring(dirPrefix.length()));
            }
        }
        return result;
    }

    /**
     * Resolve {@code path} to its real path (following symlinks on the path and its existing
     * ancestors); for a path that does not exist yet, the real path of the nearest existing
     * ancestor is resolved and the remaining segments are re-appended. Falls back to the normalized
     * absolute path when no ancestor can be resolved.
     */
    private static Path canonicalize(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            Path real = existing.toRealPath();
            return real.resolve(existing.relativize(absolute)).normalize();
        } catch (IOException e) {
            return absolute;
        }
    }

    /**
     * Parse {@code git status --short --porcelain} output into a set of repository-relative paths.
     *
     * <p>Each line begins with a two-character XY status followed by a space and one or two paths.
     * Rename/copy lines contain {@code -> } separating the source and destination; both are
     * returned. Quoted paths are de-quoted and unescaped.
     *
     * @param output the raw porcelain output; may be null or blank
     * @return a possibly-empty ordered set of forward-slash relative paths
     */
    public static Set<String> parseGitStatusShort(String output) {
        Set<String> paths = new LinkedHashSet<>();
        if (output == null || output.isEmpty()) {
            return paths;
        }
        for (String rawLine : output.split("\n", -1)) {
            String line =
                    rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.isEmpty()) {
                continue;
            }
            // Each porcelain v1 line is "XY<space><path>" (at least 3 chars).
            if (line.length() < 3) {
                continue;
            }
            // The path field starts after "XY " (2 status flags + 1 space).
            String pathField = line.substring(3);
            int arrow = pathField.indexOf(" -> ");
            if (arrow >= 0) {
                String src = pathField.substring(0, arrow);
                String dst = pathField.substring(arrow + 4);
                addDequoted(paths, src);
                addDequoted(paths, dst);
            } else {
                addDequoted(paths, pathField);
            }
        }
        return paths;
    }

    private static void addDequoted(Set<String> paths, String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return;
        }
        String dequoted = dequoteGitPath(rawPath);
        if (!dequoted.isEmpty()) {
            paths.add(dequoted);
        }
    }

    /**
     * Strip the surrounding double quotes (if present) from a porcelain-quoted path and unescape
     * the C-style sequences git emits: {@code \\}, {@code \"}, {@code \t}, {@code \n}, {@code \r},
     * and {@code \nnn} octal byte escapes (which are UTF-8 encoded). Raw non-ASCII characters
     * inside the quotes (when {@code core.quotePath=false}) are kept as-is. Backslashes are
     * normalized to forward slashes for cross-platform comparison.
     */
    static String dequoteGitPath(String rawPath) {
        String s = rawPath;
        boolean quoted = s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2;
        if (!quoted) {
            return s.replace('\\', '/');
        }
        s = s.substring(1, s.length() - 1);
        StringBuilder out = new StringBuilder(s.length());
        // Escapes (notably \nnn octal byte escapes) produce raw bytes that must be decoded as
        // UTF-8 together. Literal characters are already decoded Unicode text (git emits raw
        // UTF-8 inside the quotes when core.quotePath=false), so they are appended directly
        // instead of being narrowed to a single byte.
        java.io.ByteArrayOutputStream escapedBytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                if (escapedBytes.size() > 0) {
                    out.append(new String(escapedBytes.toByteArray(), StandardCharsets.UTF_8));
                    escapedBytes.reset();
                }
                out.append(c);
                continue;
            }
            i++;
            if (i >= s.length()) {
                // Trailing backslash; emit literally.
                escapedBytes.write('\\');
                break;
            }
            char esc = s.charAt(i);
            switch (esc) {
                case '\\':
                    escapedBytes.write('\\');
                    break;
                case '"':
                    escapedBytes.write('"');
                    break;
                case 't':
                    escapedBytes.write('\t');
                    break;
                case 'n':
                    escapedBytes.write('\n');
                    break;
                case 'r':
                    escapedBytes.write('\r');
                    break;
                default:
                    if (esc >= '0' && esc <= '7') {
                        // Up to three octal digits.
                        int val = esc - '0';
                        int count = 1;
                        while (count < 3 && i + 1 < s.length()) {
                            char d = s.charAt(i + 1);
                            if (d < '0' || d > '7') {
                                break;
                            }
                            val = (val << 3) | (d - '0');
                            i++;
                            count++;
                        }
                        escapedBytes.write(val & 0xFF);
                    } else {
                        // Unknown escape; keep the escaped char verbatim.
                        escapedBytes.write(esc & 0xFF);
                    }
            }
        }
        if (escapedBytes.size() > 0) {
            out.append(new String(escapedBytes.toByteArray(), StandardCharsets.UTF_8));
        }
        return out.toString().replace('\\', '/');
    }
}
