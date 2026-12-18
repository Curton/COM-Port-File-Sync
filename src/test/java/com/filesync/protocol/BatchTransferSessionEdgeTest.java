package com.filesync.protocol;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Edge-case tests for batch encoding limits and manifest md5 validation. */
class BatchTransferSessionEdgeTest {

    @TempDir Path tempDir;

    @Test
    void buildBatchRejectsFilesLargerThanIntMax() {
        File oversized =
                new File(tempDir.toFile(), "big.bin") {
                    @Override
                    public long length() {
                        return (long) Integer.MAX_VALUE + 1L;
                    }
                };
        List<Object[]> files = List.<Object[]>of(new Object[] {oversized, "big.bin"});
        IOException ex =
                assertThrows(
                        IOException.class, () -> BatchTransferSession.buildBatch(files, 65536));
        assertTrue(ex.getMessage().contains("File too large"));
    }

    @Test
    void buildBatchRejectsManifestMd5WithWrongLength() throws IOException {
        File file = Files.createFile(tempDir.resolve("a.txt")).toFile();
        List<Object[]> files = List.<Object[]>of(new Object[] {file, "a.txt", "abc"});
        IOException ex =
                assertThrows(
                        IOException.class, () -> BatchTransferSession.buildBatch(files, 65536));
        assertTrue(ex.getMessage().contains("Invalid manifest md5 length"));
    }

    @Test
    void buildBatchRejectsManifestMd5WithNonHexDigits() throws IOException {
        File file = Files.createFile(tempDir.resolve("b.txt")).toFile();
        String badHex = "z".repeat(32);
        List<Object[]> files = List.<Object[]>of(new Object[] {file, "b.txt", badHex});
        IOException ex =
                assertThrows(
                        IOException.class, () -> BatchTransferSession.buildBatch(files, 65536));
        assertTrue(ex.getMessage().contains("Invalid manifest md5 hex"));
    }

    @Test
    void decodeRejectsMd5MismatchWhenNoFailureHandlerIsProvided() throws IOException {
        File source = tempDir.resolve("c.txt").toFile();
        Files.writeString(source.toPath(), "content");
        List<Object[]> files =
                List.<Object[]>of(
                        new Object[] {source, "c.txt", "00000000000000000000000000000000"});
        byte[] batch = BatchTransferSession.buildBatch(files, 65536);
        Path out = Files.createDirectories(tempDir.resolve("out"));

        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                BatchTransferSession.decodeAndWriteBatch(
                                        out.toFile(), batch, 1, null, null, null));
        assertTrue(ex.getMessage().contains("Batch entry md5 mismatch"));
    }
}
