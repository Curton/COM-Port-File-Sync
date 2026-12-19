package com.filesync.sync;

import com.filesync.delta.HashUtil;
import com.filesync.protocol.SyncProtocol;
import com.filesync.util.IoUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Detects file changes by comparing file metadata including MD5 hashes. Generates file manifests
 * for synchronization comparison.
 */
public class FileChangeDetector {

    // Rsync-style timestamp tolerance (in milliseconds) to handle filesystem precision differences.
    // NTFS has 100ns precision, FAT32 has 2-second precision, and setLastModified() may not
    // preserve exact values across different filesystems. 3 seconds covers most cases.
    static final long MODIFY_WINDOW_MS = 3000;

    // Persisted-manifest cache location, mirroring SignatureCache: one JSON file per folder under
    // the shared cache directory (outside the sync folder so the manifest scan never sees it).
    private static final String MANIFEST_CACHE_PREFIX = "manifest-cache-";
    private static final String MANIFEST_CACHE_SUFFIX = ".json";

    /**
     * Callback interface for manifest generation progress. Default methods allow callers to
     * override only the hooks they need.
     *
     * <p>{@code totalFiles} is an estimate whenever a persisted manifest cache supplied it (the
     * pre-count walk is skipped there): it starts at the cache's size and grows monotonically as
     * files the cache does not know about are processed, so it may equal {@code processedFiles}
     * before the real file count is known. The exact count arrives with {@link #onComplete}.
     */
    public interface ManifestProgressCallback {
        default void onStart(int totalFiles) {}

        default void onProgress(int processedFiles, int totalFiles) {}

        default void onFileProcessed(String fileName) {}

        default void onFileProcessed(String fileName, int processedFiles, int totalFiles) {
            onFileProcessed(fileName);
        }

        default void onComplete(FileManifest manifest) {}

        /**
         * Invoked once after generation when some files could not be read for hashing. The manifest
         * still contains those files (metadata-only), so this is a warning, not a failure.
         */
        default void onWarning(String message) {}
    }

    /** Strategy for computing file hashes. Allows tests to inject counters or mocks. */
    public interface FileHasher {
        String hash(File file) throws IOException;
    }

    /** Options controlling manifest generation behavior. */
    public static final class ManifestGenerationOptions {
        private final boolean respectGitignore;
        private final boolean useQuickHash;
        private final ManifestProgressCallback progressCallback;
        private final int hashThreadPoolSize;
        private final File persistedManifestFile;
        private final boolean persistResult;
        private final FileManifest previousManifest;
        private final FileHasher hasher;

        private ManifestGenerationOptions(Builder builder) {
            this.respectGitignore = builder.respectGitignore;
            this.useQuickHash = builder.useQuickHash;
            this.progressCallback = builder.progressCallback;
            this.hashThreadPoolSize = Math.max(1, builder.hashThreadPoolSize);
            this.persistedManifestFile = builder.persistedManifestFile;
            this.persistResult = builder.persistResult;
            this.previousManifest = builder.previousManifest;
            this.hasher =
                    builder.hasher != null ? builder.hasher : FileChangeDetector::calculateMD5;
        }

        public boolean isRespectGitignore() {
            return respectGitignore;
        }

        public boolean isUseQuickHash() {
            return useQuickHash;
        }

        public ManifestProgressCallback getProgressCallback() {
            return progressCallback;
        }

        public int getHashThreadPoolSize() {
            return hashThreadPoolSize;
        }

        public File getPersistedManifestFile() {
            return persistedManifestFile;
        }

        public boolean isPersistResult() {
            return persistResult;
        }

        public FileManifest getPreviousManifest() {
            return previousManifest;
        }

        public FileHasher getHasher() {
            return hasher;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private boolean respectGitignore;
            private boolean useQuickHash;
            private ManifestProgressCallback progressCallback;
            private int hashThreadPoolSize =
                    Math.max(2, Runtime.getRuntime().availableProcessors());
            private File persistedManifestFile;
            private boolean persistResult = true;
            private FileManifest previousManifest;
            private FileHasher hasher;

            public Builder withRespectGitignore(boolean respectGitignore) {
                this.respectGitignore = respectGitignore;
                return this;
            }

            public Builder withUseQuickHash(boolean useQuickHash) {
                this.useQuickHash = useQuickHash;
                return this;
            }

            public Builder withProgressCallback(ManifestProgressCallback progressCallback) {
                this.progressCallback = progressCallback;
                return this;
            }

            public Builder withHashThreadPoolSize(int hashThreadPoolSize) {
                this.hashThreadPoolSize = hashThreadPoolSize;
                return this;
            }

            public Builder withPersistedManifestFile(File persistedManifestFile) {
                this.persistedManifestFile = persistedManifestFile;
                return this;
            }

            public Builder withPersistResult(boolean persistResult) {
                this.persistResult = persistResult;
                return this;
            }

            public Builder withPreviousManifest(FileManifest previousManifest) {
                this.previousManifest = previousManifest;
                return this;
            }

            public Builder withHasher(FileHasher hasher) {
                this.hasher = hasher;
                return this;
            }

            public ManifestGenerationOptions build() {
                return new ManifestGenerationOptions(this);
            }
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Compact JSON for the persisted cache file: a large folder's manifest stays much smaller than
     * the pretty wire format, and {@link #manifestFromJson} parses it back either way.
     */
    private static final Gson PERSIST_GSON = new GsonBuilder().create();

    /** Generate a manifest of all files in a directory */
    public static FileManifest generateManifest(File directory) throws IOException {
        return generateManifest(directory, false, false);
    }

    /**
     * Generate a manifest of all files in a directory with optional .gitignore support
     *
     * @param directory the directory to scan
     * @param respectGitignore if true, files matching .gitignore patterns will be excluded
     */
    public static FileManifest generateManifest(File directory, boolean respectGitignore)
            throws IOException {
        return generateManifest(directory, respectGitignore, false);
    }

    /**
     * Generate a manifest of all files in a directory with optional .gitignore support and fast
     * mode
     *
     * @param directory the directory to scan
     * @param respectGitignore if true, files matching .gitignore patterns will be excluded
     * @param useQuickHash if true (fast mode), text-extension files are still hashed with MD5
     *     (line-ending normalized), while binary and unknown files use size + lastModified instead
     *     of a content hash
     */
    public static FileManifest generateManifest(
            File directory, boolean respectGitignore, boolean useQuickHash) throws IOException {
        return generateManifest(directory, respectGitignore, useQuickHash, null);
    }

    /**
     * Generate a manifest of all files in a directory with progress reporting
     *
     * @param directory the directory to scan
     * @param respectGitignore if true, files matching .gitignore patterns will be excluded
     * @param useQuickHash if true (fast mode), text-extension files are still hashed with MD5
     *     (line-ending normalized), while binary and unknown files use size + lastModified instead
     *     of a content hash
     * @param progressCallback callback for progress reporting, can be null
     */
    public static FileManifest generateManifest(
            File directory,
            boolean respectGitignore,
            boolean useQuickHash,
            ManifestProgressCallback progressCallback)
            throws IOException {
        ManifestGenerationOptions options =
                ManifestGenerationOptions.builder()
                        .withRespectGitignore(respectGitignore)
                        .withUseQuickHash(useQuickHash)
                        .withProgressCallback(progressCallback)
                        .build();
        return generateManifest(directory, options);
    }

    /** Generate a manifest of all files in a directory with extended options. */
    public static FileManifest generateManifest(File directory, ManifestGenerationOptions options)
            throws IOException {
        if (!directory.exists() || !directory.isDirectory()) {
            throw new IOException("Invalid directory: " + directory.getAbsolutePath());
        }
        ManifestGenerationOptions resolvedOptions =
                options != null ? options : ManifestGenerationOptions.builder().build();

        // Initialize gitignore parser if needed
        GitignoreParser gitignoreParser = null;
        if (resolvedOptions.isRespectGitignore()) {
            gitignoreParser = new GitignoreParser(directory);
            gitignoreParser.loadGitignoreFiles();
        }
        final GitignoreParser parser = gitignoreParser;

        // The sync app's own ignore file is always active, independent of the .gitignore toggle
        // and of mirror mode: the right-click "ignore" action writes it, and its paths are exempt
        // from strict-sync deletion (see the ignore guards in getFilesToDelete/findRenames).
        GitignoreParser filesyncIgnoreParser =
                new GitignoreParser(directory, GitignoreParser.FILESYNC_IGNORE_FILENAME);
        filesyncIgnoreParser.loadRootFileOnly();
        final GitignoreParser filesyncIgnore = filesyncIgnoreParser;

        // Probed up front, while the probe file is still the only thing the folder holds: the walk
        // below must never see it.
        boolean caseSensitive = isCaseSensitiveFileSystem(directory);

        Map<String, FileInfo> files = new ConcurrentHashMap<>();
        Set<String> directories = ConcurrentHashMap.newKeySet();
        Set<String> emptyDirectories = ConcurrentHashMap.newKeySet();
        // Root paths the root .filesyncignore excluded from this manifest (a skipped directory is
        // recorded itself, its subtree not walked). They travel with the manifest so the peer can
        // skip transferring what this side ignores instead of re-sending it on every sync.
        Set<String> ignoredFiles = ConcurrentHashMap.newKeySet();
        Set<String> ignoredDirectories = ConcurrentHashMap.newKeySet();
        Map<String, Boolean> dirHasChildren = new ConcurrentHashMap<>();
        dirHasChildren.put("", false);
        Path basePath = directory.toPath();

        FileManifest cachedManifest = resolvedOptions.getPreviousManifest();
        if (cachedManifest == null) {
            cachedManifest = loadPersistedManifest(resolvedOptions.getPersistedManifestFile());
        }
        Map<String, FileInfo> cachedFiles =
                cachedManifest != null
                        ? cachedManifest.getFiles()
                        : java.util.Collections.emptyMap();

        // Progress totals (only when a callback is provided). With a persisted cache the tree is
        // NOT pre-counted: the cache size is a good-enough estimate and skipping the extra full
        // walk is the point of the cache (reportProgress grows the total monotonically for files
        // the cache does not know about). Without a cache — first generation, where hashing
        // dominates anyway — a full pre-count gives an exact denominator.
        AtomicInteger totalFiles = new AtomicInteger(0);
        AtomicInteger processedFiles = new AtomicInteger(0);
        // Serializes progress emission for THIS generation (independent generations keep their
        // own), so a listener observes the reports in a consistent order.
        Object progressLock = new Object();
        ManifestProgressCallback progressCallback = resolvedOptions.getProgressCallback();

        if (progressCallback != null) {
            if (cachedManifest != null) {
                totalFiles.set(cachedFiles.size());
            } else {
                // Files.find hands the walk's already-read attributes to the predicate, so counting
                // does not re-stat every path.
                try (Stream<Path> countPaths =
                        Files.find(
                                basePath,
                                Integer.MAX_VALUE,
                                (path, attrs) -> {
                                    try {
                                        if (!attrs.isRegularFile() || isHidden(attrs)) {
                                            return false;
                                        }

                                        String relativePath = toRelativePath(basePath, path);

                                        // Skip large-transfer staging files (partial disk-write);
                                        // they are protocol state, not user content
                                        if (isPartialStagePath(relativePath)) {
                                            return false;
                                        }

                                        // Skip a case-sensitivity probe the delete of which a
                                        // scanner refused
                                        if (isCaseProbePath(relativePath)) {
                                            return false;
                                        }

                                        // Skip .gitignore files themselves when respectGitignore is
                                        // enabled
                                        if (parser != null && relativePath.endsWith(".gitignore")) {
                                            return false;
                                        }

                                        // The root .filesyncignore never travels: it is per-side
                                        // local config
                                        if (relativePath.equals(
                                                GitignoreParser.FILESYNC_IGNORE_FILENAME)) {
                                            return false;
                                        }

                                        // Check if file should be ignored based on .gitignore
                                        if (parser != null
                                                && parser.isIgnored(relativePath, false)) {
                                            return false;
                                        }

                                        // Check the root .filesyncignore (always active)
                                        return !filesyncIgnore.isIgnored(relativePath, false);
                                    } catch (Exception e) {
                                        // Skip files that can't be accessed during counting
                                        return false;
                                    }
                                })) {
                    totalFiles.set((int) countPaths.count());
                }
            }
            progressCallback.onStart(totalFiles.get());
        }

        // Always create a hash pool: even in fast mode, text files are hashed (with line-ending
        // normalization) so CRLF/LF differences are ignored; binary/unknown files skip hashing.
        ExecutorService hashExecutor = createHashExecutor(resolvedOptions.getHashThreadPoolSize());
        List<Future<?>> hashTasks = new ArrayList<>();
        // Files whose hash could not be computed (locked by another process, permission denied,
        // ...). Recorded by the hash tasks, reported once after the walk completes.
        List<String> hashFailures = Collections.synchronizedList(new ArrayList<>());

        SimpleFileVisitor<Path> manifestVisitor =
                new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                            throws IOException {
                        if (dir.equals(basePath)) {
                            return FileVisitResult.CONTINUE;
                        }

                        String relativePath = toRelativePath(basePath, dir);

                        // Skip Windows hidden directories when generating manifest. Mark the parent
                        // as non-empty on every skip branch so a directory holding only hidden or
                        // ignored subdirectories is never reported in emptyDirectories.
                        if (isHidden(attrs)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.SKIP_SUBTREE;
                        }

                        // Skip .gitignore directories when respectGitignore is enabled
                        if (parser != null && parser.isIgnored(relativePath, true)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.SKIP_SUBTREE;
                        }

                        // Always honored, independent of the .gitignore toggle: the root
                        // .filesyncignore. Recording the skipped root lets the peer stop
                        // transferring into a tree this side deliberately ignores.
                        if (filesyncIgnore.isIgnored(relativePath, true)) {
                            ignoredDirectories.add(relativePath);
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.SKIP_SUBTREE;
                        }

                        directories.add(relativePath);
                        dirHasChildren.putIfAbsent(relativePath, false);
                        markParentHasChild(relativePath, dirHasChildren);

                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        // Regular files read their metadata from the attributes walkFileTree
                        // already fetched; other entries (symlinks) keep the link-following File
                        // APIs so their manifest metadata keeps describing the target.
                        boolean regularFile = attrs.isRegularFile();
                        boolean hidden = regularFile ? isHidden(attrs) : isWindowsHidden(file);
                        String relativePath = toRelativePath(basePath, file);

                        // Skip Windows hidden files when generating manifest. Mark the parent as
                        // non-empty on every skip branch below so a directory holding only hidden,
                        // ignored, or staging entries is never reported in emptyDirectories.
                        if (hidden) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // Skip large-transfer staging files (partial disk-write); they are
                        // protocol state, not user content
                        if (isPartialStagePath(relativePath)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // Skip a case-sensitivity probe the delete of which a scanner refused
                        if (isCaseProbePath(relativePath)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // Skip .gitignore files themselves when respectGitignore is enabled
                        if (parser != null && relativePath.endsWith(".gitignore")) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // The root .filesyncignore never travels: it is per-side local config
                        if (relativePath.equals(GitignoreParser.FILESYNC_IGNORE_FILENAME)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // Check if file should be ignored based on .gitignore
                        if (parser != null && parser.isIgnored(relativePath, false)) {
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        // Always honored, independent of the .gitignore toggle: the root
                        // .filesyncignore
                        if (filesyncIgnore.isIgnored(relativePath, false)) {
                            ignoredFiles.add(relativePath);
                            markParentHasChild(relativePath, dirHasChildren);
                            return FileVisitResult.CONTINUE;
                        }

                        File fileObj = file.toFile();
                        long size = regularFile ? attrs.size() : fileObj.length();
                        long lastModified =
                                regularFile
                                        ? attrs.lastModifiedTime().toMillis()
                                        : fileObj.lastModified();

                        FileInfo cachedInfo = cachedFiles.get(relativePath);
                        boolean quickMode = resolvedOptions.isUseQuickHash();
                        // In fast mode only text-extension files are hashed (with line-ending
                        // normalization) so CRLF/LF differences are ignored; binary and unknown
                        // files rely on size + lastModified alone and are not read. With fast mode
                        // off every file is hashed.
                        boolean needsHash =
                                !quickMode || CompressionUtil.isTextExtension(relativePath);

                        if (needsHash && canReuseHash(cachedInfo, size, lastModified)) {
                            // Metadata unchanged and a checksum is cached -> reuse without reading.
                            files.put(
                                    relativePath,
                                    new FileInfo(
                                            relativePath, size, lastModified, cachedInfo.getMd5()));
                            markParentHasChild(relativePath, dirHasChildren);
                            reportProgress(
                                    relativePath,
                                    processedFiles,
                                    totalFiles,
                                    progressCallback,
                                    progressLock);
                        } else if (needsHash) {
                            Future<?> future =
                                    hashExecutor.submit(
                                            () -> {
                                                String hash;
                                                try {
                                                    hash =
                                                            computeHash(
                                                                    resolvedOptions.getHasher(),
                                                                    fileObj);
                                                } catch (IOException e) {
                                                    // One unreadable file (locked, permission
                                                    // denied, deleted mid-walk, ...) must not
                                                    // abort the whole manifest. Fall back to a
                                                    // metadata-only entry, exactly like a
                                                    // quick-mode binary: the file stays in the
                                                    // manifest (so strict sync never deletes it
                                                    // for being "missing") and a later sync
                                                    // re-attempts the hash because
                                                    // canReuseHash requires a cached checksum.
                                                    hashFailures.add(
                                                            relativePath
                                                                    + " ("
                                                                    + (e.getMessage() != null
                                                                            ? e.getMessage()
                                                                            : e.toString())
                                                                    + ")");
                                                    hash = null;
                                                }
                                                files.put(
                                                        relativePath,
                                                        new FileInfo(
                                                                relativePath,
                                                                size,
                                                                lastModified,
                                                                hash));
                                                markParentHasChild(relativePath, dirHasChildren);
                                                reportProgress(
                                                        relativePath,
                                                        processedFiles,
                                                        totalFiles,
                                                        progressCallback,
                                                        progressLock);
                                            });
                            hashTasks.add(future);
                        } else {
                            // Fast mode, non-text file: rely on size + lastModified only. A
                            // previously cached checksum is reused for a later full-mode pass, but
                            // only while the cache still describes the bytes on disk. Carrying it
                            // across a metadata change would publish a self-contradictory entry
                            // (new size/lastModified, old checksum), and getChangedFiles treats two
                            // non-null checksums as the sole authority — so the modified file would
                            // compare equal to the peer's old copy and never be transferred.
                            String hash =
                                    canReuseHash(cachedInfo, size, lastModified)
                                            ? cachedInfo.getMd5()
                                            : null;
                            files.put(
                                    relativePath,
                                    new FileInfo(relativePath, size, lastModified, hash));
                            markParentHasChild(relativePath, dirHasChildren);
                            reportProgress(
                                    relativePath,
                                    processedFiles,
                                    totalFiles,
                                    progressCallback,
                                    progressLock);
                        }

                        return FileVisitResult.CONTINUE;
                    }
                };

        try {
            Files.walkFileTree(basePath, manifestVisitor);
            waitForHashes(hashTasks);
        } finally {
            // A cancelled sync interrupts the worker inside waitForHashes, so the shutdown must
            // not be conditional on reaching it: without this the pool's threads outlive the
            // manifest and, being non-daemon by default, keep the JVM alive.
            hashExecutor.shutdownNow();
        }

        if (!hashFailures.isEmpty() && progressCallback != null) {
            progressCallback.onWarning(buildHashFailureWarning(hashFailures));
        }

        for (String dir : directories) {
            boolean hasChildren = dirHasChildren.getOrDefault(dir, false);
            if (!hasChildren) {
                emptyDirectories.add(dir);
            }
        }

        FileManifest manifest =
                new FileManifest(
                        files, emptyDirectories, caseSensitive, ignoredFiles, ignoredDirectories);
        if (resolvedOptions.isPersistResult()) {
            try {
                persistManifest(resolvedOptions.getPersistedManifestFile(), manifest);
            } catch (IOException e) {
                // The cache is an optimization: an unwritable cache directory, a full disk or an
                // antivirus holding the file must not fail a manifest that was built correctly.
                // The next generation simply pays for a full re-hash.
                System.err.println(
                        "Failed to persist manifest cache: "
                                + resolvedOptions.getPersistedManifestFile()
                                + " - "
                                + e.getMessage());
            }
        }

        if (progressCallback != null) {
            progressCallback.onComplete(manifest);
        }

        return manifest;
    }

    /**
     * Generate a manifest for a sync flow, reusing checksums cached from the previous generation of
     * the same folder.
     *
     * <p>Enables the per-folder persisted manifest (see {@link #persistedManifestFileFor(File)}),
     * so a file whose size and lastModified are unchanged since the last generation reuses its
     * cached MD5 without reading the file. The first generation of a folder is a full hash;
     * subsequent ones only re-read files that visibly changed, which is what makes repeated sync
     * previews of large folders cheap. Correctness is unaffected: the persisted manifest is
     * discarded on any schema mismatch, and entries without a checksum (quick-mode binary files)
     * always fall back to hashing.
     */
    public static FileManifest generateManifestWithCache(
            File directory, boolean respectGitignore, boolean useQuickHash) throws IOException {
        return generateManifestWithCache(
                directory, respectGitignore, useQuickHash, persistedManifestFileFor(directory));
    }

    /**
     * Variant of {@link #generateManifestWithCache(File, boolean, boolean)} backed by the given
     * cache file instead of the default location.
     */
    static FileManifest generateManifestWithCache(
            File directory, boolean respectGitignore, boolean useQuickHash, File cacheFile)
            throws IOException {
        return generateManifestWithCache(
                directory, respectGitignore, useQuickHash, cacheFile, null);
    }

    /**
     * Variant of {@link #generateManifestWithCache(File, boolean, boolean)} backed by the given
     * cache file, forwarding progress and warning events (e.g. unreadable files) to the callback.
     */
    static FileManifest generateManifestWithCache(
            File directory,
            boolean respectGitignore,
            boolean useQuickHash,
            File cacheFile,
            ManifestProgressCallback progressCallback)
            throws IOException {
        return generateManifest(
                directory,
                ManifestGenerationOptions.builder()
                        .withRespectGitignore(respectGitignore)
                        .withUseQuickHash(useQuickHash)
                        .withPersistedManifestFile(cacheFile)
                        .withProgressCallback(progressCallback)
                        .build());
    }

    /**
     * Persisted-manifest cache file for a sync folder: {@code
     * manifest-cache-<md5-of-absolute-path>.json} under {@link CacheLocations#cacheDir()}, one file
     * per folder.
     */
    public static File persistedManifestFileFor(File directory) {
        String folderKey =
                HashUtil.md5Hex(directory.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        return new File(
                CacheLocations.cacheDir(),
                MANIFEST_CACHE_PREFIX + folderKey + MANIFEST_CACHE_SUFFIX);
    }

    /**
     * Compare two manifests and return files that need to be synced Returns files that exist in
     * source but are different or missing in target
     */
    public static List<FileInfo> getChangedFiles(FileManifest source, FileManifest target) {
        List<FileInfo> changedFiles = new ArrayList<>();
        // A receiver whose filesystem ignores letter case resolves "foo.txt" to the entry it stores
        // as "Foo.txt", so such a path is not missing there and has to be compared rather than
        // transferred as a brand-new file — otherwise every sync re-sends it forever. The index is
        // built on the first path the target does not have verbatim, the only case that needs it,
        // so a folder with nothing new for the receiver never pays for the fold.
        Map<String, String> targetPathsByFold = null;

        for (Map.Entry<String, FileInfo> entry : source.getFiles().entrySet()) {
            String path = entry.getKey();
            FileInfo sourceInfo = entry.getValue();
            FileInfo targetInfo = target.getFiles().get(path);
            if (targetInfo == null && !target.isCaseSensitive()) {
                if (targetPathsByFold == null) {
                    targetPathsByFold = caseFoldIndex(target.getFiles().keySet());
                }
                String targetSpelling = targetPathsByFold.get(foldCase(path));
                if (targetSpelling != null) {
                    targetInfo = target.getFiles().get(targetSpelling);
                }
            }

            if (targetInfo == null) {
                // File doesn't exist in target
                changedFiles.add(sourceInfo);
            } else if (sourceInfo.getMd5() != null && targetInfo.getMd5() != null) {
                // Both sides hashed: the checksum is the sole authority. A metadata match
                // must not rescue a proven content difference — a same-size edit landing
                // within MODIFY_WINDOW_MS (a quick post-sync re-edit, or FAT 2-second
                // timestamp granularity) would otherwise be skipped silently.
                if (!sourceInfo.getMd5().equals(targetInfo.getMd5())) {
                    changedFiles.add(sourceInfo);
                }
            } else {
                // Checksum missing on at least one side (quick-mode binaries): rsync-style
                // quick check based on metadata with timestamp tolerance.
                // Uses MODIFY_WINDOW_MS to handle filesystem timestamp precision differences
                // (similar to rsync's --modify-window option).
                boolean sameByMetadata =
                        sourceInfo.getSize() == targetInfo.getSize()
                                && Math.abs(
                                                sourceInfo.getLastModified()
                                                        - targetInfo.getLastModified())
                                        <= MODIFY_WINDOW_MS;

                if (!sameByMetadata) {
                    // File exists but appears different
                    changedFiles.add(sourceInfo);
                }
            }
        }

        return changedFiles;
    }

    /** {@link #getFilesToDelete(FileManifest, FileManifest, Predicate)} with no ignore guard. */
    public static List<String> getFilesToDelete(FileManifest source, FileManifest target) {
        return getFilesToDelete(source, target, path -> false);
    }

    /**
     * Compare two manifests and return files that need to be deleted from target Returns files that
     * exist in target but not in source (for strict sync mode)
     *
     * <p>A target path the source holds under a different spelling is not a deletion when the
     * target's filesystem ignores letter case: "Foo.txt" and "foo.txt" are one file there, so the
     * sender still has it. Deleting it would destroy the file this very sync writes — transfers run
     * before deletes — leaving the receiver without it while the sender keeps it, so the next sync
     * repeats the transfer and the delete for good. On a case-sensitive target the two spellings
     * are two entries and the rename is still mirrored as a transfer plus a delete.
     *
     * <p>{@code senderIgnored} exempts paths the sender's root .filesyncignore excludes: the sender
     * deliberately does not manage them, so strict mode must not mirror their absence as a delete
     * on the receiver. This guard is what lets .filesyncignore stay active under mirror mode, where
     * the .gitignore filter is disabled precisely because its ignored files would otherwise be
     * deleted.
     */
    public static List<String> getFilesToDelete(
            FileManifest source, FileManifest target, Predicate<String> senderIgnored) {
        List<String> filesToDelete = new ArrayList<>();
        Map<String, String> sourcePathsByFold =
                target.isCaseSensitive() ? null : caseFoldIndex(source.getFiles().keySet());

        for (String path : target.getFiles().keySet()) {
            if (source.getFiles().containsKey(path)) {
                continue;
            }
            if (sourcePathsByFold != null && sourcePathsByFold.containsKey(foldCase(path))) {
                // Differs from a path the source still has only by letter case - not obsolete
                continue;
            }
            if (senderIgnored.test(path)) {
                // The sender's ignore list owns this path; its absence from the sender is not an
                // instruction to delete it on the receiver
                continue;
            }
            // File exists in target but not in source - should be deleted
            filesToDelete.add(path);
        }

        return filesToDelete;
    }

    /**
     * Sender-side paths that the target also holds, under a different spelling of the same letters.
     *
     * <p>Empty when the target's filesystem is case-sensitive, where the two spellings are two
     * entries. Such a path is a rename that this sync deliberately does not carry out (see {@link
     * #getFilesToDelete}), and only exists so the preview can say so instead of looking like it
     * missed the rename.
     */
    public static List<String> findCaseOnlyRenamePaths(FileManifest source, FileManifest target) {
        List<String> caseOnlyRenames = new ArrayList<>();
        if (target.isCaseSensitive()) {
            return caseOnlyRenames;
        }
        Map<String, String> targetPathsByFold = caseFoldIndex(target.getFiles().keySet());
        for (String path : source.getFiles().keySet()) {
            if (target.getFiles().containsKey(path)) {
                continue;
            }
            if (targetPathsByFold.containsKey(foldCase(path))) {
                caseOnlyRenames.add(path);
            }
        }
        Collections.sort(caseOnlyRenames);
        return caseOnlyRenames;
    }

    /**
     * Pair files that a rename or move left behind: a path the sender added whose content (manifest
     * md5) is identical to a path the sender no longer has but the target still does. Each pair
     * becomes a {@link FileRename} — one {@code FILE_RENAME} command that moves the file on the
     * receiver in milliseconds, instead of transferring the whole file and deleting the old path.
     *
     * <p>Matching is deliberately conservative, because a false positive would make the receiver
     * drop content it should keep:
     *
     * <ul>
     *   <li>Both sides must carry the same hash. Without hashes (fast mode leaves binaries
     *       unhashed) there is nothing to match on and the file is transferred as usual.
     *   <li>The old path must be gone on the sender (it is one the strict-mode pass would delete),
     *       and the new path must be absent on the target (it would otherwise be a modification,
     *       not a rename), with the target's filesystem deciding how paths are compared.
     *   <li>Paths that differ only by letter case are never paired. On a case-insensitive target
     *       they are the same file, so the "rename" would move a file onto itself; on a
     *       case-sensitive one the pairing is skipped too, because the regular transfer plus delete
     *       mirrors that rename faithfully.
     *   <li>Matching is one-to-one in a deterministic order (by the new path, then the oldest
     *       candidate old path), so two copies of identical content cannot both claim the same old
     *       path and repeated syncs plan the same renames.
     * </ul>
     *
     * <p>The returned renames carry the sender's size, timestamp and md5 of the new path, which the
     * receiver verifies against the old file before moving it.
     *
     * <p>{@code senderIgnored} and {@code receiverIgnored} keep .filesyncignore-managed paths out
     * of the pairing: an old path the sender ignores must stay untouched on the receiver instead of
     * being moved, and a new path the receiver ignores would land in a tree its own ignore list
     * then hides from every later sync.
     */
    public static List<FileRename> findRenames(FileManifest source, FileManifest target) {
        return findRenames(source, target, path -> false, path -> false);
    }

    public static List<FileRename> findRenames(
            FileManifest source,
            FileManifest target,
            Predicate<String> senderIgnored,
            Predicate<String> receiverIgnored) {
        List<FileRename> renames = new ArrayList<>();
        if (source == null || target == null) {
            return renames;
        }

        Map<String, FileInfo> sourceFiles = source.getFiles();
        Map<String, FileInfo> targetFiles = target.getFiles();

        // Old-path candidates: the receiver's files the sender no longer has (the strict-mode
        // deletes), indexed by hash. Build the deletion list with the target's case semantics so a
        // case-insensitive receiver's "same file, different spelling" case is excluded here too.
        Set<String> deletedPaths = new HashSet<>(getFilesToDelete(source, target, senderIgnored));
        Map<String, List<String>> deletableByMd5 = new HashMap<>();
        for (String path : deletedPaths) {
            FileInfo info = targetFiles.get(path);
            String md5 = info != null ? info.getMd5() : null;
            if (md5 != null && !md5.isEmpty()) {
                deletableByMd5.computeIfAbsent(md5, key -> new ArrayList<>()).add(path);
            }
        }
        for (List<String> candidates : deletableByMd5.values()) {
            Collections.sort(candidates);
        }

        // New-path candidates: the sender's files the target does not have (the transfers), under
        // the target's own case resolution.
        Map<String, String> targetPathsByFold =
                target.isCaseSensitive() ? null : caseFoldIndex(targetFiles.keySet());
        Set<String> consumedOldPaths = new HashSet<>();

        List<String> newPaths = new ArrayList<>();
        for (String path : sourceFiles.keySet()) {
            FileInfo info = sourceFiles.get(path);
            if (info == null || info.getMd5() == null || info.getMd5().isEmpty()) {
                continue;
            }
            if (targetFiles.containsKey(path)) {
                continue;
            }
            if (targetPathsByFold != null && targetPathsByFold.containsKey(foldCase(path))) {
                continue;
            }
            if (receiverIgnored.test(path)) {
                continue;
            }
            newPaths.add(path);
        }
        Collections.sort(newPaths);

        for (String newPath : newPaths) {
            String md5 = sourceFiles.get(newPath).getMd5();
            List<String> candidates = deletableByMd5.get(md5);
            if (candidates == null) {
                continue;
            }
            String chosen = null;
            for (String candidate : candidates) {
                if (consumedOldPaths.contains(candidate)) {
                    continue;
                }
                // A case-only rename is a self-move on a case-insensitive target; skip it and let
                // the regular transfer handle the new spelling (see
                // FileChangeDetector.findCaseOnlyRenamePaths).
                if (foldCase(candidate).equals(foldCase(newPath))) {
                    continue;
                }
                chosen = candidate;
                break;
            }
            if (chosen == null) {
                continue;
            }
            consumedOldPaths.add(chosen);
            FileInfo newInfo = sourceFiles.get(newPath);
            renames.add(
                    new FileRename(
                            chosen,
                            newPath,
                            newInfo.getSize(),
                            newInfo.getLastModified(),
                            newInfo.getMd5()));
        }

        // Matching ran in new-path order; keep that order in the result so the preview, the
        // execution phase and the tests all see the same deterministic sequence.
        renames.sort(
                Comparator.comparing(FileRename::getToPath).thenComparing(FileRename::getFromPath));
        return renames;
    }

    /**
     * Compare two manifests and return empty directories that need to be created Returns
     * directories that exist in source but not in target
     */
    public static List<String> getEmptyDirectoriesToCreate(
            FileManifest source, FileManifest target) {
        List<String> dirsToCreate = new ArrayList<>();
        boolean caseInsensitive = !target.isCaseSensitive();

        for (String dir : source.getEmptyDirectories()) {
            // A directory that merely holds files is absent from the target's emptyDirectories
            // set yet still exists there, so existence must be checked against the file entries
            // too; otherwise the preview plans CREATE_DIR rows for directories already present.
            // On a case-insensitive target a differently-spelled directory is that same directory,
            // so there is nothing to create either.
            if (!directoryExistsInManifest(dir, target, caseInsensitive)) {
                dirsToCreate.add(dir);
            }
        }

        return dirsToCreate;
    }

    /**
     * Compare two manifests and return empty directories that need to be deleted Returns
     * directories that exist in target but not in source (for strict sync mode)
     */
    public static List<String> getEmptyDirectoriesToDelete(
            FileManifest source, FileManifest target) {
        return getEmptyDirectoriesToDelete(source, target, dir -> false);
    }

    /**
     * Compare two manifests and return empty directories that need to be deleted Returns
     * directories that exist in target but not in source (for strict sync mode)
     *
     * <p>{@code senderIgnored} exempts directories the sender's root .filesyncignore excludes, the
     * same guard {@link #getFilesToDelete(FileManifest, FileManifest, Predicate)} applies to files:
     * a directory the sender deliberately does not manage must not be mirrored away on the
     * receiver.
     */
    public static List<String> getEmptyDirectoriesToDelete(
            FileManifest source, FileManifest target, Predicate<String> senderIgnored) {
        List<String> dirsToDelete = new ArrayList<>();
        boolean caseInsensitive = !target.isCaseSensitive();

        for (String dir : target.getEmptyDirectories()) {
            // A source directory that gained files since the last sync leaves the source's
            // emptyDirectories set without being gone. Comparing the empty sets alone would
            // schedule its deletion on the receiver even though this very sync transfers files
            // into it — and rmdir is recursive, so it would wipe the fresh files right after
            // they landed. Only a directory absent from the source's file entries and
            // empty-directory entries alike is really gone. A differently-spelled source
            // directory counts as that same directory on a case-insensitive target, which makes
            // this check the difference between the rename and a recursive delete of the files
            // the sender is putting there.
            if (!directoryExistsInManifest(dir, source, caseInsensitive)) {
                if (senderIgnored.test(dir)
                        || directoryHasIgnoredEntries(dir, target, caseInsensitive)) {
                    // Either the sender's ignore list owns this directory or the receiver's own
                    // ignore list protects entries inside it; keep the receiver's copy.
                    continue;
                }
                // Directory exists in target but not in source - should be deleted
                dirsToDelete.add(dir);
            }
        }

        // Sort in reverse order so deeper directories are deleted first
        dirsToDelete.sort((a, b) -> b.length() - a.length());

        return dirsToDelete;
    }

    /** Sample size (bytes) inspected to decide text vs. binary before hashing. */
    private static final int BINARY_SAMPLE_SIZE = 4096;

    /** Read buffer size for streaming file hashing. */
    private static final int HASH_BUFFER_SIZE = 8192;

    /**
     * Calculate MD5 hash of a file.
     *
     * <p>For text files, line endings are normalized before hashing so that CRLF (Windows) and LF
     * (Unix) variants of the same content produce identical hashes. Binary files are hashed using
     * their raw bytes. The first {@value #BINARY_SAMPLE_SIZE} bytes are inspected to decide text
     * vs. binary via {@link CompressionUtil#isLikelyBinaryContent(byte[])}.
     */
    public static String calculateMD5(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            try (FileInputStream fis = new FileInputStream(file)) {
                // Read a sample for binary detection.
                byte[] sample = new byte[BINARY_SAMPLE_SIZE];
                int sampleRead = IoUtil.readFully(fis, sample, 0, BINARY_SAMPLE_SIZE);

                boolean binary = false;
                if (sampleRead > 0) {
                    // isLikelyBinaryContent inspects up to its own sample length, so pass an array
                    // sized exactly to the bytes read (trailing zeros would skew the ratio).
                    byte[] sampleForDetection =
                            sampleRead == BINARY_SAMPLE_SIZE
                                    ? sample
                                    : Arrays.copyOf(sample, sampleRead);
                    binary = CompressionUtil.isLikelyBinaryContent(sampleForDetection);
                }

                if (binary) {
                    // Hash raw bytes: feed the sample we already consumed, then the remainder.
                    if (sampleRead > 0) {
                        md.update(sample, 0, sampleRead);
                    }
                    byte[] buffer = new byte[HASH_BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = fis.read(buffer)) != -1) {
                        md.update(buffer, 0, bytesRead);
                    }
                } else {
                    // Hash with line-ending normalization (CRLF / lone CR / LF all collapse to LF).
                    byte[] outBuffer = new byte[HASH_BUFFER_SIZE];
                    boolean pendingCR = false;
                    if (sampleRead > 0) {
                        pendingCR =
                                updateNormalized(md, sample, 0, sampleRead, outBuffer, pendingCR);
                    }
                    byte[] buffer = new byte[HASH_BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = fis.read(buffer)) != -1) {
                        pendingCR =
                                updateNormalized(md, buffer, 0, bytesRead, outBuffer, pendingCR);
                    }
                    // Flush a trailing lone CR as LF.
                    if (pendingCR) {
                        md.update((byte) '\n');
                    }
                }
            }
            return HashUtil.toHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("MD5 algorithm not available", e);
        }
    }

    /**
     * Calculate the manifest-equivalent MD5 of the given bytes.
     *
     * <p>Applies the same classification and line-ending normalization as {@link
     * #calculateMD5(File)}: text content is hashed with CRLF/CR/LF collapsed to LF, binary content
     * is hashed raw. This is the hash for content that exists only in memory (e.g. a merged
     * conflict result) and must be recorded or verified the way a manifest entry would be.
     */
    public static String manifestMd5(byte[] data) throws IOException {
        return calculateMD5OfPrefix(data, data.length);
    }

    /**
     * Calculate the manifest-equivalent MD5 of the first {@code length} bytes of {@code data}.
     *
     * <p>Applies the same classification and line-ending normalization as {@link
     * #calculateMD5(File)}: text content is hashed with CRLF/CR/LF collapsed to LF, binary content
     * is hashed raw. This lets a sender verify that a prefix of its file matches the receiver's
     * file as described by the receiver's manifest, without a round trip.
     *
     * @param data the full content bytes
     * @param length the prefix length to hash; clamped to {@code data.length}
     */
    public static String calculateMD5OfPrefix(byte[] data, int length) throws IOException {
        int len = Math.min(length, data.length);
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            if (len <= 0) {
                return HashUtil.toHex(md.digest());
            }
            int sampleLen = Math.min(len, BINARY_SAMPLE_SIZE);
            byte[] sample = Arrays.copyOf(data, sampleLen);
            boolean binary = CompressionUtil.isLikelyBinaryContent(sample);
            if (binary) {
                md.update(data, 0, len);
            } else {
                byte[] outBuffer = new byte[HASH_BUFFER_SIZE];
                boolean pendingCR = false;
                // Feed in HASH_BUFFER_SIZE chunks; updateNormalized splits them internally so the
                // normalized output always fits outBuffer.
                for (int off = 0; off < len; off += HASH_BUFFER_SIZE) {
                    int chunkLen = Math.min(HASH_BUFFER_SIZE, len - off);
                    pendingCR = updateNormalized(md, data, off, chunkLen, outBuffer, pendingCR);
                }
                // Flush a trailing lone CR as LF, mirroring calculateMD5.
                if (pendingCR) {
                    md.update((byte) '\n');
                }
            }
            return HashUtil.toHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("MD5 algorithm not available", e);
        }
    }

    /**
     * Hash the first {@code prefixLength} bytes of {@code file} straight off disk, without holding
     * the file in memory. Text prefixes are hashed with CRLF/CR/LF collapsed to LF, binary prefixes
     * raw — classified from the first {@value #BINARY_SAMPLE_SIZE} bytes exactly like {@link
     * #calculateMD5(File)} — so the returned manifest digest equals {@link
     * #calculateMD5OfPrefix(byte[], int)} over the same bytes.
     *
     * <p>The companion raw digest has consumed exactly the prefix bytes and can be continued over
     * the rest of the file (see {@link PrefixHash#rawMd5With(byte[])}), letting a caller compute
     * both the manifest gate hash and the raw full-file hash in a single streaming pass.
     *
     * @param file the file to hash
     * @param prefixLength number of bytes to hash; must not be negative
     * @throws java.io.EOFException if the file holds fewer than {@code prefixLength} bytes
     */
    public static PrefixHash hashFilePrefix(File file, long prefixLength) throws IOException {
        if (prefixLength < 0) {
            throw new IllegalArgumentException(
                    "prefixLength must not be negative: " + prefixLength);
        }
        try {
            MessageDigest manifestMd = MessageDigest.getInstance("MD5");
            MessageDigest rawMd = MessageDigest.getInstance("MD5");
            long remaining = prefixLength;
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] sample = new byte[BINARY_SAMPLE_SIZE];
                int sampleRead =
                        IoUtil.readFully(
                                fis, sample, 0, (int) Math.min(BINARY_SAMPLE_SIZE, remaining));
                remaining -= sampleRead;

                boolean binary = false;
                if (sampleRead > 0) {
                    // isLikelyBinaryContent inspects up to its own sample length, so pass an
                    // array sized exactly to the bytes read (trailing zeros would skew the ratio).
                    byte[] sampleForDetection =
                            sampleRead == BINARY_SAMPLE_SIZE
                                    ? sample
                                    : Arrays.copyOf(sample, sampleRead);
                    binary = CompressionUtil.isLikelyBinaryContent(sampleForDetection);
                }

                if (binary) {
                    if (sampleRead > 0) {
                        manifestMd.update(sample, 0, sampleRead);
                        rawMd.update(sample, 0, sampleRead);
                    }
                    byte[] buffer = new byte[HASH_BUFFER_SIZE];
                    while (remaining > 0) {
                        int read = readBounded(fis, buffer, remaining);
                        manifestMd.update(buffer, 0, read);
                        rawMd.update(buffer, 0, read);
                        remaining -= read;
                    }
                } else {
                    byte[] outBuffer = new byte[HASH_BUFFER_SIZE];
                    boolean pendingCR = false;
                    if (sampleRead > 0) {
                        pendingCR =
                                updateNormalized(
                                        manifestMd, sample, 0, sampleRead, outBuffer, pendingCR);
                        rawMd.update(sample, 0, sampleRead);
                    }
                    byte[] buffer = new byte[HASH_BUFFER_SIZE];
                    while (remaining > 0) {
                        int read = readBounded(fis, buffer, remaining);
                        pendingCR =
                                updateNormalized(manifestMd, buffer, 0, read, outBuffer, pendingCR);
                        rawMd.update(buffer, 0, read);
                        remaining -= read;
                    }
                    // Flush a trailing lone CR as LF, mirroring calculateMD5.
                    if (pendingCR) {
                        manifestMd.update((byte) '\n');
                    }
                }
            }
            return new PrefixHash(HashUtil.toHex(manifestMd.digest()), rawMd);
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("MD5 algorithm not available", e);
        }
    }

    /**
     * Read up to {@code Math.min(HASH_BUFFER_SIZE, remaining)} bytes fully, throwing {@link
     * java.io.EOFException} when the stream ends early.
     */
    private static int readBounded(InputStream in, byte[] buffer, long remaining)
            throws IOException {
        int want = (int) Math.min(HASH_BUFFER_SIZE, remaining);
        int total = IoUtil.readFully(in, buffer, 0, want);
        if (total != want) {
            throw new java.io.EOFException("file ended inside the expected prefix");
        }
        return total;
    }

    /** Hashes of a file prefix produced by {@link #hashFilePrefix}. */
    public static final class PrefixHash {

        private final String manifestMd5;
        private final MessageDigest rawDigest;

        private PrefixHash(String manifestMd5, MessageDigest rawDigest) {
            this.manifestMd5 = manifestMd5;
            this.rawDigest = rawDigest;
        }

        /** The manifest-equivalent md5 of the prefix (line endings normalized for text). */
        public String manifestMd5() {
            return manifestMd5;
        }

        /**
         * Feed additional bytes (e.g. the appended tail) to the raw digest and return the raw MD5
         * hex of prefix + extra — the full-file hash a receiver verifies before writing.
         */
        public String rawMd5With(byte[] extra) {
            rawDigest.update(extra);
            return HashUtil.toHex(rawDigest.digest());
        }
    }

    /**
     * Feed {@code chunk[off..off+len)} into {@code md} with line-ending normalization: CRLF, a lone
     * CR, and a standalone LF all map to a single LF. Reuses {@code outBuffer} for normalized
     * output. Returns the updated pending-CR state so callers can carry it across chunk boundaries.
     *
     * <p>A lone CR carried in from the previous chunk is flushed as an extra LF *ahead of* this
     * chunk's own output, so a chunk of {@code outBuffer.length} input bytes can need one byte more
     * than the buffer holds. The input is therefore fed in sub-chunks of at most {@code
     * outBuffer.length - 1} bytes, which makes the buffer a hard bound instead of a convention
     * every caller has to uphold — sizing the buffer at exactly one read and assuming that was
     * enough is what crashed on a file with a lone CR on a read boundary. Splitting is invisible in
     * the digest: {@link MessageDigest#update} is order-preserving and the pending-CR state is
     * carried across the split.
     */
    private static boolean updateNormalized(
            MessageDigest md, byte[] chunk, int off, int len, byte[] outBuffer, boolean pendingCR) {
        int maxSubChunk = outBuffer.length - 1;
        int end = off + len;
        for (int pos = off; pos < end; pos += maxSubChunk) {
            pendingCR =
                    normalizeChunk(
                            md, chunk, pos, Math.min(maxSubChunk, end - pos), outBuffer, pendingCR);
        }
        return pendingCR;
    }

    /**
     * Normalize one sub-chunk of at most {@code outBuffer.length - 1} input bytes into {@code
     * outBuffer} and feed it to {@code md}. Output is at most {@code len + 1} bytes: one LF for a
     * CR pending from the previous chunk, then at most one byte per input byte.
     */
    private static boolean normalizeChunk(
            MessageDigest md, byte[] chunk, int off, int len, byte[] outBuffer, boolean pendingCR) {
        int outLen = 0;
        for (int i = off; i < off + len; i++) {
            int b = chunk[i] & 0xFF;
            if (b == '\r') {
                // A previous pending CR (lone CR not followed by LF) flushes as LF first.
                if (pendingCR) {
                    outBuffer[outLen++] = (byte) '\n';
                }
                pendingCR = true;
            } else if (b == '\n') {
                // Either CRLF (pending CR consumed) or a standalone LF -> single LF.
                outBuffer[outLen++] = (byte) '\n';
                pendingCR = false;
            } else {
                if (pendingCR) {
                    // Lone CR followed by a non-LF byte -> LF then the byte.
                    outBuffer[outLen++] = (byte) '\n';
                    pendingCR = false;
                }
                outBuffer[outLen++] = (byte) b;
            }
        }
        if (outLen > 0) {
            md.update(outBuffer, 0, outLen);
        }
        return pendingCR;
    }

    /** Serialize manifest to JSON */
    public static String manifestToJson(FileManifest manifest) {
        return GSON.toJson(manifest);
    }

    /** Deserialize manifest from JSON */
    public static FileManifest manifestFromJson(String json) {
        return GSON.fromJson(json, FileManifest.class);
    }

    private static String toRelativePath(Path basePath, Path path) {
        return basePath.relativize(path).toString().replace('\\', '/');
    }

    /**
     * Whether an entry is hidden by Windows DOS attributes, taken from the attributes the walk
     * already read (on Windows those implement {@link DosFileAttributes}). Ignores Unix-style
     * hidden semantics (names starting with '.') and reports not-hidden on filesystems without DOS
     * attributes — same semantics as {@link #isWindowsHidden(Path)} minus the extra attribute read.
     */
    private static boolean isHidden(BasicFileAttributes attrs) {
        return attrs instanceof DosFileAttributes dosAttrs && dosAttrs.isHidden();
    }

    /**
     * Whether a relative path is a receive-side staging file written by SyncProtocol's partial
     * disk-write receive ({@code ".<name>" + SyncProtocol.PARTIAL_SUFFIX}) or delta reconstruction
     * ({@code ".<name>" + SyncProtocol.DELTA_STAGE_SUFFIX}). The dot prefix alone is not
     * sufficient: the hidden check above is DOS-attribute-based, so the manifest must explicitly
     * skip these so a stage left behind by a crashed transfer is never synced as user content. It
     * is either consumed by the failure salvage, renamed over the target, or overwritten by the
     * next transfer of the same path.
     */
    private static boolean isPartialStagePath(String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        String name = slash >= 0 ? relativePath.substring(slash + 1) : relativePath;
        return name.startsWith(".")
                && (name.endsWith(SyncProtocol.PARTIAL_SUFFIX)
                        || name.endsWith(SyncProtocol.DELTA_STAGE_SUFFIX));
    }

    /**
     * Whether a relative path is this class's own case-sensitivity probe file. The probe is deleted
     * immediately after it is created, but a folder being scanned by an indexer or antivirus can
     * have that delete refused; a leftover probe must never be published to the peer as user
     * content.
     */
    private static boolean isCaseProbePath(String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        String name = slash >= 0 ? relativePath.substring(slash + 1) : relativePath;
        return name.startsWith(CASE_PROBE_PREFIX);
    }

    /**
     * Determine whether a path is hidden using Windows DOS attributes. Reads through symbolic
     * links, so it is used for walk entries whose manifest metadata also follows the target
     * (non-regular files); regular files use {@link #isHidden(BasicFileAttributes)} instead. This
     * ignores Unix-style hidden semantics (names starting with '.') and only treats entries with
     * the DOS hidden attribute as hidden.
     */
    private static boolean isWindowsHidden(Path path) {
        try {
            DosFileAttributes attrs = Files.readAttributes(path, DosFileAttributes.class);
            return attrs.isHidden();
        } catch (UnsupportedOperationException | IOException e) {
            // DOS attributes not supported (e.g. non-Windows filesystem) - do not treat as hidden
            // If attributes cannot be read, fail open and do not treat as hidden
            return false;
        }
    }

    /** Prefix of the throwaway file created to probe how a folder treats letter case. */
    static final String CASE_PROBE_PREFIX = ".filesync-case-probe-";

    /**
     * Whether {@code directory} lives on a filesystem that tells paths apart by letter case.
     *
     * <p>Probed rather than guessed from the OS name: a file is created under a mixed-case name and
     * a differently-cased spelling of that same name is then looked up. On a case-insensitive
     * filesystem (Windows, macOS default volumes, most vfat mounts) that lookup resolves to the
     * probe — the two spellings are one file; on a case-sensitive one it resolves to nothing. A
     * case-sensitive folder can perfectly well live inside a case-insensitive OS (case-sensitive
     * volumes, SMB mounts, WSL interiors), so the OS is not the authority here.
     *
     * <p>The probe file is removed before returning, and it is created before the manifest walk
     * starts. {@link #isCaseProbePath} keeps it out of a manifest even if the delete is refused.
     *
     * <p>If the probe cannot run at all (read-only folder, permission denied, unwritable medium)
     * the OS default answers instead.
     */
    static boolean isCaseSensitiveFileSystem(File directory) {
        if (directory == null) {
            return defaultCaseSensitivityByOs();
        }
        String token = Long.toHexString(System.nanoTime());
        File probe = new File(directory, CASE_PROBE_PREFIX + token + "Ab");
        File alternateSpelling = new File(directory, CASE_PROBE_PREFIX + token + "ab");
        try {
            if (!probe.createNewFile()) {
                return defaultCaseSensitivityByOs();
            }
            try {
                return !alternateSpelling.exists();
            } finally {
                probe.delete();
            }
        } catch (IOException | SecurityException e) {
            return defaultCaseSensitivityByOs();
        }
    }

    /** Fallback answer for {@link #isCaseSensitiveFileSystem} when the folder cannot be probed. */
    private static boolean defaultCaseSensitivityByOs() {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return !(osName.contains("win") || osName.contains("mac"));
    }

    private static void markParentHasChild(
            String relativePath, Map<String, Boolean> dirHasChildren) {
        int lastSeparator = relativePath.lastIndexOf('/');
        String parent = lastSeparator == -1 ? "" : relativePath.substring(0, lastSeparator);
        dirHasChildren.put(parent, true);
    }

    /**
     * Whether a directory exists anywhere in a manifest: recorded as an empty directory itself, or
     * (transitively) containing any file or empty-directory entry. Manifests persist only empty
     * directories explicitly — a directory that currently holds files exists solely through its
     * file entries — so both must be consulted before treating a directory as absent.
     */
    private static boolean directoryExistsInManifest(
            String dir, FileManifest manifest, boolean caseInsensitive) {
        String resolvedDir = resolveForComparison(dir, caseInsensitive);
        String resolvedChildPrefix = resolveForComparison(dir + "/", caseInsensitive);
        for (String path : manifest.getFiles().keySet()) {
            if (resolveForComparison(path, caseInsensitive).startsWith(resolvedChildPrefix)) {
                return true;
            }
        }
        for (String path : manifest.getEmptyDirectories()) {
            String resolved = resolveForComparison(path, caseInsensitive);
            if (resolved.equals(resolvedDir) || resolved.startsWith(resolvedChildPrefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code manifest} records any ignored file or directory at or beneath {@code dir}.
     * Guards strict-mode directory deletion against removing a receiver directory whose contents
     * were hidden by the receiver's own {@code .filesyncignore}.
     */
    private static boolean directoryHasIgnoredEntries(
            String dir, FileManifest manifest, boolean caseInsensitive) {
        String resolvedDir = resolveForComparison(dir, caseInsensitive);
        String resolvedChildPrefix = resolveForComparison(dir + "/", caseInsensitive);
        for (String path : manifest.getIgnoredFiles()) {
            if (resolveForComparison(path, caseInsensitive).startsWith(resolvedChildPrefix)) {
                return true;
            }
        }
        for (String path : manifest.getIgnoredDirectories()) {
            String resolved = resolveForComparison(path, caseInsensitive);
            if (resolved.equals(resolvedDir) || resolved.startsWith(resolvedChildPrefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The spelling a path is judged under: itself, or its case-folded form when the filesystem
     * being compared against ignores letter case.
     */
    private static String resolveForComparison(String path, boolean caseInsensitive) {
        return caseInsensitive ? foldCase(path) : path;
    }

    /** The spelling a case-insensitive filesystem resolves a path under, for lookups. */
    private static String foldCase(String path) {
        return path.toLowerCase(Locale.ROOT);
    }

    /**
     * Index of {@code paths} by their case-folded spelling, so a path can be looked up the way a
     * case-insensitive filesystem resolves it. Built only for the comparisons that need it, since
     * the fold of every path is not free on a large folder.
     */
    private static Map<String, String> caseFoldIndex(Collection<String> paths) {
        Map<String, String> byFold = new HashMap<>(paths.size());
        for (String path : paths) {
            byFold.putIfAbsent(foldCase(path), path);
        }
        return byFold;
    }

    private static boolean canReuseHash(FileInfo cachedInfo, long size, long lastModified) {
        return cachedInfo != null
                && cachedInfo.getMd5() != null
                && cachedInfo.getSize() == size
                && cachedInfo.getLastModified() == lastModified;
    }

    private static String computeHash(FileHasher hasher, File file) throws IOException {
        try {
            return hasher.hash(file);
        } catch (IOException e) {
            System.err.println(
                    "Failed to calculate hash for file: "
                            + file.getAbsolutePath()
                            + " - "
                            + e.getMessage());
            throw e;
        }
    }

    private static void reportProgress(
            String relativePath,
            AtomicInteger processedFiles,
            AtomicInteger totalFiles,
            ManifestProgressCallback progressCallback,
            Object progressLock) {
        if (progressCallback == null) {
            return;
        }
        // The CAS loop below keeps the total monotonic, but it is not enough on its own: reports
        // come from the hash pool and the walk, and without mutual exclusion a producer can read
        // the
        // total, be preempted, and emit after a later producer that already grew it — the listener
        // would then see the denominator (and the percentage) jump backwards. Serializing the
        // bookkeeping and the emission makes the (processed, total) sequence a single ordered log.
        synchronized (progressLock) {
            int processed = processedFiles.incrementAndGet();
            // The total may be an estimate from the persisted cache (the pre-count walk is skipped
            // there); grow it monotonically so the fraction can never exceed 1 when files beyond
            // the estimate show up.
            int total = totalFiles.get();
            while (total < processed && !totalFiles.compareAndSet(total, processed)) {
                total = totalFiles.get();
            }
            // Read the possibly-grown value once and hand the same number to both callbacks: two
            // separate reads can straddle another producer's growth, which would report a different
            // denominator to onProgress than to onFileProcessed for the same file.
            int reportedTotal = totalFiles.get();
            progressCallback.onProgress(processed, reportedTotal);
            progressCallback.onFileProcessed(relativePath, processed, reportedTotal);
        }
    }

    private static FileManifest loadPersistedManifest(File manifestFile) {
        if (manifestFile == null || !manifestFile.exists()) {
            return null;
        }
        try {
            String json = Files.readString(manifestFile.toPath());
            // Reject manifests persisted by an incompatible schema (e.g. pre line-ending
            // normalization, which used raw-byte hashes) so stale hashes are never reused as a
            // cache. Reading the version from the JSON tree directly avoids depending on Gson's
            // final-field overwrite semantics.
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (!obj.has("schemaVersion")
                    || obj.get("schemaVersion").getAsInt() != FileManifest.CURRENT_VERSION) {
                System.err.println(
                        "Discarding persisted manifest with incompatible schema: "
                                + manifestFile.getAbsolutePath());
                return null;
            }
            return manifestFromJson(json);
        } catch (IOException | RuntimeException e) {
            System.err.println(
                    "Failed to load persisted manifest: "
                            + manifestFile.getAbsolutePath()
                            + " - "
                            + e.getMessage());
            return null;
        }
    }

    private static void persistManifest(File manifestFile, FileManifest manifest)
            throws IOException {
        if (manifestFile == null) {
            return;
        }
        IoUtil.writeStringAtomically(
                manifestFile.toPath(), PERSIST_GSON.toJson(manifest), "manifest");
    }

    /**
     * Pool used to hash files during manifest generation. The threads are daemon threads so that a
     * pool that outlives its manifest (a cancelled sync abandons it mid-walk) cannot keep the JVM
     * alive after the last window closes.
     */
    static ExecutorService createHashExecutor(int poolSize) {
        return Executors.newFixedThreadPool(
                poolSize,
                runnable -> {
                    Thread thread = new Thread(runnable, "FileSync-Hash");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    private static void waitForHashes(List<Future<?>> hashTasks) throws IOException {
        for (Future<?> future : hashTasks) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Hash computation interrupted", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException ioException) {
                    throw ioException;
                }
                throw new IOException("Failed to compute file hash: " + cause, cause);
            }
        }
    }

    /**
     * Summary of files whose hash failed, for the {@code onWarning} callback. Lists the first
     * entries with their read-error reason; the rest are counted so one large report stays
     * readable.
     */
    private static String buildHashFailureWarning(List<String> hashFailures) {
        int detailed = Math.min(hashFailures.size(), 5);
        StringBuilder message =
                new StringBuilder(
                        "Could not read "
                                + hashFailures.size()
                                + " file(s) for hashing; they will be compared by size and"
                                + " timestamp only: ");
        for (int i = 0; i < detailed; i++) {
            if (i > 0) {
                message.append("; ");
            }
            message.append(hashFailures.get(i));
        }
        if (hashFailures.size() > detailed) {
            message.append("; ... and ").append(hashFailures.size() - detailed).append(" more");
        }
        return message.toString();
    }

    /** File manifest containing all file information for a directory */
    public static class FileManifest {
        /**
         * Persisted-manifest schema version. Bumped whenever the on-disk format or hash semantics
         * change (e.g. line-ending normalization). Manifests with a different (or missing) version
         * are discarded by {@link #loadPersistedManifest(File)} to avoid reusing stale,
         * incompatible hashes as a cache.
         *
         * <p>Not bumped for the additive {@code caseSensitive} field: it describes the folder, is
         * recomputed by every generation, and is never read back out of a persisted cache (only the
         * file entries are), so a cache written by the previous format stays valid.
         */
        public static final int CURRENT_VERSION = 2;

        private final Map<String, FileInfo> files;
        private final java.util.Set<String> emptyDirectories;
        private final int schemaVersion;

        /**
         * Root paths the root .filesyncignore excluded from this manifest: files verbatim, and a
         * skipped directory as the directory itself (its subtree was never walked). They ride along
         * so the peer can leave what this side ignores alone — chiefly, stop transferring into it —
         * instead of re-sending it on every sync.
         *
         * <p>Additive like {@code caseSensitive}: the persisted cache reads back only the file
         * entries, so no schema bump is needed, and a manifest deserialized without the fields
         * reports empty sets.
         */
        private final java.util.Set<String> ignoredFiles;

        private final java.util.Set<String> ignoredDirectories;

        /**
         * Whether the filesystem this manifest was generated on tells paths apart by letter case.
         *
         * <p>It travels with the manifest because the peer needs it to interpret this side's paths:
         * on a case-insensitive filesystem {@code Foo.txt} and {@code foo.txt} are one file, so a
         * path that only differs in case from one of ours is not missing here — and deleting it
         * here would delete the file the peer is currently writing. See {@link
         * FileChangeDetector#getFilesToDelete} and {@link FileChangeDetector#getChangedFiles}.
         *
         * <p>{@code false} is the fail-safe answer for an unknown filesystem, and it is what a
         * manifest built in memory or deserialized from a payload without the field reports.
         * Assuming case sensitivity instead would turn a case-only rename into a delete of live
         * data, while assuming case insensitivity merely leaves a path alone.
         */
        private final boolean caseSensitive;

        public FileManifest() {
            this(new HashMap<>(), new java.util.HashSet<>(), false);
        }

        public FileManifest(Map<String, FileInfo> files) {
            this(files, new java.util.HashSet<>(), false);
        }

        public FileManifest(Map<String, FileInfo> files, java.util.Set<String> emptyDirectories) {
            this(files, emptyDirectories, false);
        }

        public FileManifest(
                Map<String, FileInfo> files,
                java.util.Set<String> emptyDirectories,
                boolean caseSensitive) {
            this(files, emptyDirectories, caseSensitive, null, null);
        }

        public FileManifest(
                Map<String, FileInfo> files,
                java.util.Set<String> emptyDirectories,
                boolean caseSensitive,
                java.util.Set<String> ignoredFiles,
                java.util.Set<String> ignoredDirectories) {
            this.files = files;
            this.emptyDirectories =
                    emptyDirectories != null ? emptyDirectories : new java.util.HashSet<>();
            this.schemaVersion = CURRENT_VERSION;
            this.caseSensitive = caseSensitive;
            this.ignoredFiles = ignoredFiles != null ? ignoredFiles : new java.util.HashSet<>();
            this.ignoredDirectories =
                    ignoredDirectories != null ? ignoredDirectories : new java.util.HashSet<>();
        }

        public int getSchemaVersion() {
            return schemaVersion;
        }

        public boolean isCaseSensitive() {
            return caseSensitive;
        }

        public Map<String, FileInfo> getFiles() {
            return files;
        }

        public java.util.Set<String> getEmptyDirectories() {
            return emptyDirectories;
        }

        /**
         * Paths this side's root .filesyncignore excludes. Null-guarded because Gson instantiates
         * without running a constructor, so a payload predating the fields leaves them null.
         */
        public java.util.Set<String> getIgnoredFiles() {
            return ignoredFiles != null ? ignoredFiles : java.util.Set.of();
        }

        /**
         * Directory roots this side's root .filesyncignore skips whole; see {@link #ignoredFiles}.
         */
        public java.util.Set<String> getIgnoredDirectories() {
            return ignoredDirectories != null ? ignoredDirectories : java.util.Set.of();
        }

        public int getFileCount() {
            return files.size();
        }

        public int getEmptyDirectoryCount() {
            return emptyDirectories.size();
        }
    }

    /** Information about a single file */
    public static class FileInfo {
        private final String path;
        private final long size;
        private final long lastModified;
        private final String md5;

        public FileInfo(String path, long size, long lastModified, String md5) {
            this.path = path;
            this.size = size;
            this.lastModified = lastModified;
            this.md5 = md5;
        }

        public String getPath() {
            return path;
        }

        public long getSize() {
            return size;
        }

        public long getLastModified() {
            return lastModified;
        }

        public String getMd5() {
            return md5;
        }

        @Override
        public String toString() {
            return "FileInfo{"
                    + "path='"
                    + path
                    + '\''
                    + ", size="
                    + size
                    + ", md5='"
                    + md5
                    + '\''
                    + '}';
        }
    }

    /**
     * one rename/move detected between two manifests: {@code fromPath} exists only on the target,
     * {@code toPath} only on the source, and both carry the same manifest md5 (see {@link
     * #findRenames}). The size, timestamp and md5 describe the sender's file at {@code toPath} and
     * let the receiver verify the move before performing it.
     */
    public static class FileRename {
        private final String fromPath;
        private final String toPath;
        private final long size;
        private final long lastModified;
        private final String md5;

        public FileRename(
                String fromPath, String toPath, long size, long lastModified, String md5) {
            this.fromPath = fromPath;
            this.toPath = toPath;
            this.size = size;
            this.lastModified = lastModified;
            this.md5 = md5;
        }

        public String getFromPath() {
            return fromPath;
        }

        public String getToPath() {
            return toPath;
        }

        public long getSize() {
            return size;
        }

        public long getLastModified() {
            return lastModified;
        }

        public String getMd5() {
            return md5;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FileRename)) {
                return false;
            }
            FileRename other = (FileRename) o;
            return size == other.size
                    && lastModified == other.lastModified
                    && fromPath.equals(other.fromPath)
                    && toPath.equals(other.toPath)
                    && md5.equals(other.md5);
        }

        @Override
        public int hashCode() {
            int result = fromPath.hashCode();
            result = 31 * result + toPath.hashCode();
            result = 31 * result + Long.hashCode(size);
            result = 31 * result + Long.hashCode(lastModified);
            result = 31 * result + md5.hashCode();
            return result;
        }

        @Override
        public String toString() {
            return "FileRename{"
                    + "from='"
                    + fromPath
                    + '\''
                    + ", to='"
                    + toPath
                    + '\''
                    + ", size="
                    + size
                    + ", md5='"
                    + md5
                    + '\''
                    + '}';
        }
    }
}
