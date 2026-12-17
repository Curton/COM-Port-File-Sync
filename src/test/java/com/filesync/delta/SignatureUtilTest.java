package com.filesync.delta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Verifies the streaming file signature path matches the in-memory reference implementation. */
class SignatureUtilTest {

    @TempDir Path tempDir;

    private static byte[] randomBytes(int len, long seed) {
        byte[] b = new byte[len];
        new Random(seed).nextBytes(b);
        return b;
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 511, 512, 513, 1000, 8192, 10_240, 65_537, 1_048_579})
    void computeFromFile_matchesInMemoryComputation(int size) throws IOException {
        byte[] data = randomBytes(size, 42 + size);
        File file = tempDir.resolve("f-" + size + ".bin").toFile();
        Files.write(file.toPath(), data);

        FileSignatures streamed = SignatureUtil.compute("f.bin", file);
        FileSignatures expected =
                SignatureUtil.compute("f.bin", data, SignatureUtil.chooseBlockSize(size));

        assertEquals(expected.getPath(), streamed.getPath());
        assertEquals(expected.getBlockSize(), streamed.getBlockSize());
        assertEquals(expected.getBlockCount(), streamed.getBlockCount());
        assertEquals(expected.getSourceSize(), streamed.getSourceSize());
        assertEquals(expected.getSignatures(), streamed.getSignatures());
    }

    @Test
    void computeFromFile_excludesTrailingPartialBlock() throws IOException {
        int size = 1000; // blockSize 512 -> one full block, 488 trailing bytes excluded
        byte[] data = randomBytes(size, 7);
        File file = tempDir.resolve("partial.bin").toFile();
        Files.write(file.toPath(), data);

        FileSignatures sigs = SignatureUtil.compute("partial.bin", file);

        assertEquals(512, sigs.getBlockSize());
        assertEquals(1, sigs.getBlockCount());
        assertEquals(size, sigs.getSourceSize());
        FileSignatures expected = SignatureUtil.compute("partial.bin", data, 512);
        assertEquals(expected.getBlockSize(), sigs.getBlockSize());
        assertEquals(expected.getBlockCount(), sigs.getBlockCount());
        assertEquals(expected.getSourceSize(), sigs.getSourceSize());
        assertEquals(expected.getSignatures(), sigs.getSignatures());
    }

    @Test
    void computeFromStream_endedEarlyThrowsIOException() {
        byte[] truncated = new byte[1024];
        InputStream in = new ByteArrayInputStream(truncated);

        IOException ex =
                assertThrows(
                        IOException.class, () -> SignatureUtil.compute("short.bin", in, 4096, 512));
        assertTrue(
                ex.getMessage().contains("ended early"),
                "message should explain the truncated read: " + ex.getMessage());
    }

    @Test
    void computeFromStream_rejectsInvalidArguments() {
        assertThrows(
                IllegalArgumentException.class,
                () -> SignatureUtil.compute("a.bin", InputStream.nullInputStream(), 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> SignatureUtil.compute("a.bin", InputStream.nullInputStream(), -1, 512));
        // One byte beyond the maximum representable block count.
        assertThrows(
                IOException.class,
                () ->
                        SignatureUtil.compute(
                                "huge.bin",
                                InputStream.nullInputStream(),
                                ((long) Integer.MAX_VALUE + 1) * 512,
                                512));
    }
}
