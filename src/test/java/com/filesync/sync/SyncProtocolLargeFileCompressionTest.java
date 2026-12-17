package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.protocol.ManifestMismatchException;
import com.filesync.protocol.SyncProtocol;
import com.filesync.serial.SerialPortManager;
import com.filesync.serial.XModemTransfer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for compressible payloads larger than {@code CompressionUtil}'s 100 MB
 * decompression cap, and for the {@code .filesync-part} staging file left behind when a staged
 * receive fails to decode or verify.
 */
class SyncProtocolLargeFileCompressionTest {

    @TempDir java.nio.file.Path tempDir;

    @Test
    void compressibleContentOverDecompressLimit_isLeftUncompressed() throws IOException {
        byte[] line =
                "2026-12-17 14:00:00 INFO repeated log line for compression testing\n"
                        .getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[120 * 1024 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = line[i % line.length];
        }

        CompressionUtil.CompressedData compressed =
                CompressionUtil.compressIfBeneficial("app.log", payload);
        assertFalse(
                compressed.isCompressed(),
                "The sender must not compress content the receiver cannot decompress");
        assertSame(payload, compressed.getData(), "Uncompressed content must be sent as-is");
    }

    @Test
    void compressedSizeOfFileOverDecompressLimit_matchesRawLength() throws IOException {
        File huge =
                new File(tempDir.toFile(), "huge.log") {
                    @Override
                    public long length() {
                        return CompressionUtil.MAX_DECOMPRESSED_SIZE + 1L;
                    }
                };
        assertEquals(
                CompressionUtil.MAX_DECOMPRESSED_SIZE + 1L,
                CompressionUtil.compressedSizeIfBeneficial("huge.log", huge),
                "The file path must report raw wire size above the decompression cap");
    }

    @Test
    void stagedCompressedReceive_overDecompressLimit_dropsStageFile() throws IOException {
        // 5 MiB of incompressible content keeps the compressed wire payload above the 4 MiB
        // staging threshold, followed by 100 MiB of zeros so the decoded output exceeds the
        // decompression cap.
        ByteArrayOutputStream compressedBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(compressedBytes)) {
            byte[] randomChunk = pseudoRandomPayload(1024 * 1024);
            for (int i = 0; i < 5; i++) {
                gz.write(randomChunk);
            }
            byte[] zeros = new byte[64 * 1024];
            for (int i = 0; i < 1600; i++) {
                gz.write(zeros);
            }
        }
        byte[] compressed = compressedBytes.toByteArray();
        assertTrue(
                compressed.length > SyncProtocol.PARTIAL_DISK_WRITE_THRESHOLD_BYTES,
                "Test precondition: compressed payload must take the staged receive path");

        File baseDir = tempDir.toFile();
        SyncProtocol protocol =
                new SyncProtocol(new ByteStreamSerialPortManager(buildXmodemFrame(compressed)));

        IOException thrown =
                assertThrows(
                        IOException.class,
                        () ->
                                protocol.receiveFile(
                                        baseDir, "big.log", compressed.length, true, 12345L, null));
        assertTrue(
                thrown.getMessage().contains("exceeds limit"),
                "Test precondition: this payload fails the receiver's decompression cap");
        assertFalse(
                new File(baseDir, ".big.log" + SyncProtocol.PARTIAL_SUFFIX).exists(),
                "A staged receive that fails to decode must delete its .filesync-part stage: "
                        + thrown.getMessage());
        assertFalse(
                new File(baseDir, "big.log").exists(),
                "A failed staged decode must not write the target");
    }

    @Test
    void stagedReceiveVerificationMismatch_dropsStageFile() throws IOException {
        byte[] payload = patternedPayload(4 * 1024 * 1024 + 1024);
        File baseDir = tempDir.toFile();
        SyncProtocol protocol =
                new SyncProtocol(new ByteStreamSerialPortManager(buildXmodemFrame(payload)));

        assertThrows(
                ManifestMismatchException.class,
                () ->
                        protocol.receiveFile(
                                baseDir,
                                "big.bin",
                                payload.length,
                                false,
                                12345L,
                                "00000000000000000000000000000000"));

        assertFalse(
                new File(baseDir, ".big.bin" + SyncProtocol.PARTIAL_SUFFIX).exists(),
                "A staged receive that fails verification must delete its .filesync-part stage");
        assertFalse(
                new File(baseDir, "big.bin").exists(),
                "A mismatched staged receive must not write the target");
    }

    // ========== helpers ==========

    private static byte[] patternedPayload(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + (i >>> 8)) & 0xFF);
        }
        return data;
    }

    private static byte[] pseudoRandomPayload(int size) {
        byte[] data = new byte[size];
        int state = 0x1234567;
        for (int i = 0; i < size; i++) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            data[i] = (byte) (state & 0xFF);
        }
        return data;
    }

    private static byte[] buildXmodemFrame(byte[] payload) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        int offset = 0;
        int blockNumber = 1;
        while (offset < payload.length) {
            int remaining = payload.length - offset;
            int blockSize;
            byte header;
            if (remaining >= 4096) {
                blockSize = 4096;
                header = XModemTransfer.STX4K;
            } else if (remaining >= 1024 || remaining > 128) {
                blockSize = 1024;
                header = XModemTransfer.STX;
            } else {
                blockSize = 128;
                header = XModemTransfer.SOH;
            }
            byte[] block = new byte[blockSize];
            int toCopy = Math.min(remaining, blockSize);
            System.arraycopy(payload, offset, block, 0, toCopy);
            Arrays.fill(block, toCopy, blockSize, (byte) 0x1A);

            int crc = XModemTransfer.calculateCRC16(block);
            stream.write(header);
            stream.write(blockNumber & 0xFF);
            stream.write(255 - (blockNumber & 0xFF));
            stream.writeBytes(block);
            stream.write((crc >> 8) & 0xFF);
            stream.write(crc & 0xFF);

            offset += toCopy;
            blockNumber++;
        }
        stream.write(XModemTransfer.EOT);
        return stream.toByteArray();
    }

    private static final class ByteStreamSerialPortManager extends SerialPortManager {
        private final ByteArrayInputStream inputStream;

        private ByteStreamSerialPortManager(byte[] input) {
            this.inputStream = new ByteArrayInputStream(input);
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public int available() {
            return inputStream.available();
        }

        @Override
        public int read() throws IOException {
            return inputStream.read();
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            byte[] data = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = inputStream.read(data, bytesRead, length - bytesRead);
                if (read < 0) {
                    throw new IOException(
                            "Unexpected end of stream while reading " + length + " bytes");
                }
                bytesRead += read;
            }
            return data;
        }

        @Override
        public void write(int b) throws IOException {
            // Outbound handshake bytes are ignored by the scripted peer.
        }

        @Override
        public void write(byte[] data) throws IOException {
            // Outbound handshake bytes are ignored by the scripted peer.
        }

        @Override
        public void clearInputBuffer() throws IOException {
            // No-op: no real input stream to drain.
        }
    }
}
