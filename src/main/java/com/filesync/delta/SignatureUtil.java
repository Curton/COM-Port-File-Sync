package com.filesync.delta;

import com.filesync.util.IoUtil;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Computes {@link FileSignatures} for a file by splitting it into fixed-size blocks and hashing
 * each with the rolling weak checksum plus an MD5 strong hash. The block size is chosen adaptively
 * from the file size (clamped to {@code [512, 8192]}) so signature overhead stays roughly
 * proportional.
 *
 * <p>File contents are consumed as a stream one block at a time: the heap footprint of computing
 * signatures is bounded by the block size ({@value #MAX_BLOCK_SIZE} bytes) plus the resulting
 * signature list, never by the file size.
 */
public final class SignatureUtil {

    private SignatureUtil() {}

    /** Minimum adaptive block size. */
    public static final int MIN_BLOCK_SIZE = 512;

    /** Maximum adaptive block size. */
    public static final int MAX_BLOCK_SIZE = 8192;

    /**
     * Choose a block size for the given file length: {@code clamp(round(sqrt(size)), 512, 8192)}.
     * Small files get 512-byte blocks; large files cap at 8192 to bound per-block strong-hash cost.
     */
    public static int chooseBlockSize(long fileSize) {
        if (fileSize <= 0) {
            return MIN_BLOCK_SIZE;
        }
        long sqrt = Math.round(Math.sqrt(fileSize));
        int size = (int) Math.max(MIN_BLOCK_SIZE, Math.min(MAX_BLOCK_SIZE, sqrt));
        return size;
    }

    /**
     * Compute signatures for a file using the {@link #chooseBlockSize adaptive} block size. The
     * file is read sequentially through a single reusable block-sized buffer, so memory use does
     * not scale with the file length. Only the {@code floor(length / blockSize)} full blocks are
     * hashed; the trailing partial block is left out, matching the encoder's matchable window.
     *
     * @param path the relative path to record in the result
     * @param file the existing file on the receiver
     * @throws IOException if the file cannot be read or shrinks before the announced length is
     *     consumed (the caller skips the file and the sender falls back to a full transfer)
     */
    public static FileSignatures compute(String path, File file) throws IOException {
        long len = file.length();
        int blockSize = chooseBlockSize(len);
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            return compute(path, in, len, blockSize);
        }
    }

    /**
     * Compute signatures for a stream that delivers exactly {@code sourceSize} bytes, hashing
     * {@code floor(sourceSize / blockSize)} full blocks from a reusable block-sized buffer. The
     * stream is read sequentially and only those full blocks are consumed; trailing bytes below
     * {@code blockSize} are not read and the caller owns closing the stream.
     *
     * @throws IOException if reading fails or the stream ends before the expected full blocks
     */
    public static FileSignatures compute(
            String path, InputStream in, long sourceSize, int blockSize) throws IOException {
        if (blockSize <= 0) {
            throw new IllegalArgumentException("blockSize must be positive: " + blockSize);
        }
        if (sourceSize < 0) {
            throw new IllegalArgumentException("sourceSize must be non-negative: " + sourceSize);
        }
        long fullBlocks = sourceSize / blockSize;
        if (fullBlocks > Integer.MAX_VALUE) {
            throw new IOException("File too large for block signatures: " + sourceSize + " bytes");
        }
        int blockCount = (int) fullBlocks;
        List<BlockSignature> sigs = new ArrayList<>(blockCount);
        MessageDigest md5 = Md5.newDigest();
        byte[] buf = new byte[blockSize];
        for (int i = 0; i < blockCount; i++) {
            IoUtil.readFullyOrThrow(
                    in, buf, 0, blockSize, "File ended early while computing block signatures");
            sigs.add(hashBlock(i, buf, 0, blockSize, md5));
        }
        return new FileSignatures(path, blockSize, blockCount, sourceSize, sigs);
    }

    /** Compute signatures for in-memory bytes with an explicit block size. */
    public static FileSignatures compute(String path, byte[] data, int blockSize)
            throws IOException {
        if (blockSize <= 0) {
            throw new IllegalArgumentException("blockSize must be positive: " + blockSize);
        }
        int blockCount = data.length / blockSize;
        List<BlockSignature> sigs = new ArrayList<>(blockCount);
        MessageDigest md5 = Md5.newDigest();
        for (int i = 0; i < blockCount; i++) {
            sigs.add(hashBlock(i, data, i * blockSize, blockSize, md5));
        }
        return new FileSignatures(path, blockSize, blockCount, data.length, sigs);
    }

    /** Hash one full block at {@code data[off..off+blockSize)} with the weak and strong hashes. */
    private static BlockSignature hashBlock(
            int index, byte[] data, int off, int blockSize, MessageDigest md5) {
        int weak = RollingHash.weakChecksum(data, off, blockSize);
        md5.reset();
        md5.update(data, off, blockSize);
        byte[] strong = md5.digest();
        return new BlockSignature(
                index, weak, Arrays.copyOf(strong, BlockSignature.STRONG_HASH_LENGTH));
    }
}
