package com.filesync.sync;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Containment check for remote-supplied relative paths, shared by every protocol entry point that
 * turns a peer-controlled path into a file operation.
 *
 * <p>A substring test for {@code "../"} is not enough. The bare forms {@code ".."}, {@code
 * "sub/.."}, {@code "."} and {@code ""} contain no {@code "../"} substring yet still resolve to the
 * base directory or to its parent — so a remote command carrying one of them would recursively
 * delete the folder that <em>contains</em> the sync folder, or the sync folder itself. The same
 * test is also too strict in the other direction: it rejects perfectly ordinary names such as
 * {@code "notes..txt"}, which aborts a whole batch transfer for a file that is entirely safe.
 *
 * <p>The checks are therefore layered: reject the forms our own manifest walk never produces
 * (empty, absolute, drive-qualified, {@code .}/{@code ..} segments), then verify canonically that
 * the result really is strictly inside the base.
 */
public final class SafePaths {

    private SafePaths() {}

    /**
     * Resolve a remote-supplied relative path against a base directory, rejecting anything that
     * could reach outside it.
     *
     * @return the canonical file, guaranteed to be strictly inside {@code baseDir}
     * @throws IOException if the path is empty, absolute, drive-qualified, contains a {@code .} or
     *     {@code ..} segment, or does not canonically resolve inside {@code baseDir}
     */
    public static File resolveWithin(File baseDir, String relativePath) throws IOException {
        if (relativePath == null || relativePath.isEmpty()) {
            throw new IOException("Path traversal rejected: empty path");
        }
        // Drive-qualified ("C:foo"), NTFS alternate-data-stream ("file.txt:stream") and UNC forms
        // are never produced by the manifest walk and must not be joined onto the base.
        if (relativePath.indexOf(':') >= 0) {
            throw new IOException("Path traversal rejected: " + relativePath);
        }
        String normalized = relativePath.replace('\\', '/');
        if (normalized.startsWith("/")) {
            throw new IOException("Path traversal rejected: " + relativePath);
        }
        for (String segment : normalized.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IOException("Path traversal rejected: " + relativePath);
            }
        }
        Path base = resolveReal(baseDir.getCanonicalFile().toPath());
        Path resolved = resolveReal(base.resolve(normalized));
        // Strictly inside: a path that canonicalizes onto the base itself names the sync root,
        // which no remote-supplied path may address.
        if (resolved.equals(base) || !resolved.startsWith(base)) {
            throw new IOException("Path traversal rejected: " + relativePath);
        }
        return resolved.toFile();
    }

    /**
     * Resolve {@code path} to its real path, following symlinks/junctions in every component that
     * exists and keeping the trailing components that do not exist yet.
     *
     * <p>{@link File#getCanonicalFile()} does this on POSIX but not on Windows, where it leaves
     * directory symlinks and junctions unresolved. A not-yet-existing file below a symlink inside
     * the sync root would then look contained while the write lands outside it. {@link
     * Path#toRealPath()} resolves reparse points on every platform, but only for paths that exist,
     * so the deepest existing ancestor is resolved and the missing tail is re-appended. A broken
     * symlink fails {@code toRealPath()} and rejects the path.
     */
    private static Path resolveReal(Path path) throws IOException {
        Deque<Path> missingTail = new ArrayDeque<>();
        Path existing = path;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            Path name = existing.getFileName();
            if (name == null) {
                break;
            }
            missingTail.addFirst(name);
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IOException("Path traversal rejected: " + path);
        }
        Path real = existing.toRealPath();
        for (Path name : missingTail) {
            real = real.resolve(name.toString());
        }
        return real;
    }
}
