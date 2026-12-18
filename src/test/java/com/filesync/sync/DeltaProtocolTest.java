package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.delta.DeltaEncoder;
import com.filesync.delta.HashUtil;
import com.filesync.delta.SignatureUtil;
import com.filesync.protocol.SyncProtocol;
import com.filesync.protocol.TransferCancelledException;
import com.filesync.protocol.TransferRejectedException;
import com.filesync.serial.XModemTransfer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Integration tests for {@link SyncProtocol#receiveFileDelta}: a scripted single-block XMODEM
 * payload delivers a delta, which the protocol reconstructs against the existing local file, MD5
 * verifies, and writes. Covers the happy path, GZIP-compressed delta, MD5-mismatch rollback, and
 * the missing-base-file guard.
 */
class DeltaProtocolTest {

    private static final int BLOCK = 64;

    @TempDir Path tempDir;

    private byte[] randomBytes(int len, long seed) {
        Random rng = new Random(seed);
        byte[] b = new byte[len];
        rng.nextBytes(b);
        return b;
    }

    /**
     * Build a base (receiver's existing file) and a slightly-modified source, then delta-encode.
     */
    private byte[] buildDelta(byte[] base, byte[] source) throws IOException {
        return DeltaEncoder.encode(source, SignatureUtil.compute("big.bin", base, BLOCK));
    }

    @ParameterizedTest
    @MethodSource
    void receiveFileDelta_appliesDeltaAndWritesFile(
            boolean compressed, long lastModified, long seed) throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] base = randomBytes(BLOCK * 2, seed); // 2 full blocks
        byte[] source = base.clone();
        if (compressed) {
            for (int i = 0; i < 8; i++) source[BLOCK + i] = (byte) ~source[BLOCK + i];
        } else {
            source[10] = (byte) ~source[10]; // modify a few bytes inside block 0
            source[11] = (byte) ~source[11];
        }

        byte[] delta = buildDelta(base, source);
        byte[] payload = compressed ? CompressionUtil.compress(delta) : delta;
        assertTrue(
                payload.length <= 128,
                (compressed ? "compressed delta" : "delta") + " should fit one XMODEM block");

        Path existing = tempDir.resolve("big.bin");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(payload));

        protocol.receiveFileDelta(
                tempDir.toFile(),
                "big.bin",
                payload.length,
                compressed,
                lastModified,
                source.length,
                HashUtil.md5Hex(source),
                null);

        assertArrayEquals(
                source, Files.readAllBytes(existing), "file must match the sender's source");
    }

    static List<Arguments> receiveFileDelta_appliesDeltaAndWritesFile() {
        return List.of(Arguments.of(false, 12345L, 1L), Arguments.of(true, 0L, 2L));
    }

    @Test
    void receiveFileDelta_md5MismatchThrowsAndDoesNotCorruptFile() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);

        byte[] base = randomBytes(BLOCK * 2, 3);
        byte[] source = base.clone();
        source[5] = (byte) ~source[5];
        byte[] delta = buildDelta(base, source);

        Path existing = tempDir.resolve("big.bin");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

        // Pass a deliberately wrong MD5: reconstruction is correct but verification must fail.
        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileDelta(
                                        tempDir.toFile(),
                                        "big.bin",
                                        delta.length,
                                        false,
                                        0L,
                                        source.length,
                                        "00000000000000000000000000000000",
                                        null));

        assertTrue(
                thrown.getMessage().contains("verification failed"),
                "error must mention verification: " + thrown.getMessage());
        assertTrue(
                writeFailures.contains("big.bin"),
                "a rejected reconstruction must be reported as a write failure so the sender"
                        + " withdraws its optimistic confirmation");
        // The base file must be left intact (write happens only after verification).
        assertArrayEquals(base, Files.readAllBytes(existing));
        // The rejection must notify the sender (naming this receiver state) so it does not
        // repeat the same rejected delta on every sync.
        assertTrue(
                serial.getWrittenLines()
                        .contains(
                                "[[SYNC:BASE_STALE:big.bin:"
                                        + base.length
                                        + ":"
                                        + existing.toFile().lastModified()
                                        + ":"
                                        + HashUtil.md5Hex(base)
                                        + "]]"),
                "expected BASE_STALE notification, got: " + serial.getWrittenLines());
    }

    @Test
    void receiveFileDelta_missingExistingFileThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);

        byte[] base = randomBytes(BLOCK * 2, 4);
        byte[] source = base.clone();
        source[0] = (byte) ~source[0];
        byte[] delta = buildDelta(base, source);

        // No existing file on disk.
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileDelta(
                                        tempDir.toFile(),
                                        "missing.bin",
                                        delta.length,
                                        false,
                                        0L,
                                        source.length,
                                        HashUtil.md5Hex(source),
                                        null));

        assertTrue(
                thrown.getMessage().contains("existing file missing"),
                "error must mention missing base: " + thrown.getMessage());
        assertTrue(writeFailures.contains("missing.bin"));
    }

    @Test
    void receiveFileDelta_existingIsDirectoryThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] base = randomBytes(BLOCK * 2, 5);
        byte[] source = base.clone();
        source[0] = (byte) ~source[0];
        byte[] delta = buildDelta(base, source);

        // A directory at the target path passes !exists but fails !isFile.
        tempDir.resolve("dirlike.bin").toFile().mkdirs();
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileDelta(
                                        tempDir.toFile(),
                                        "dirlike.bin",
                                        delta.length,
                                        false,
                                        0L,
                                        source.length,
                                        HashUtil.md5Hex(source),
                                        null));
        assertTrue(thrown.getMessage().contains("existing file missing"));
    }

    @Test
    void receiveFileDelta_blankSourceMd5SkipsVerification() throws IOException {
        byte[] base = randomBytes(BLOCK * 2, 6);
        byte[] source = base.clone();
        source[0] = (byte) ~source[0];
        byte[] delta = buildDelta(base, source);

        // Both null and "" skip the verification branch (!isEmpty() short-circuit) and still
        // write the reconstructed file.
        Path existing = tempDir.resolve("big.bin");
        for (String blankMd5 : new String[] {null, ""}) {
            ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
            SyncProtocol protocol = new SyncProtocol(serial);
            Files.write(existing, base);
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

            protocol.receiveFileDelta(
                    tempDir.toFile(),
                    "big.bin",
                    delta.length,
                    false,
                    0L,
                    source.length,
                    blankMd5,
                    null);
            assertArrayEquals(source, Files.readAllBytes(existing), "sourceMd5=" + blankMd5);
        }
    }

    @Test
    void receiveFileDelta_senderCancelThrowsCancelled() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        // Feed CAN so xmodem.receive aborts as a deliberate sender cancel.
        serial.feedBytes(
                new byte[] {
                    XModemTransfer.CAN, XModemTransfer.CAN, XModemTransfer.CAN, XModemTransfer.CAN
                });
        SyncProtocol protocol = new SyncProtocol(serial);

        TransferCancelledException thrown =
                assertThrows(
                        TransferCancelledException.class,
                        () ->
                                protocol.receiveFileDelta(
                                        tempDir.toFile(),
                                        "big.bin",
                                        50,
                                        false,
                                        0L,
                                        100,
                                        "abc",
                                        null));
        assertTrue(
                thrown.getMessage().contains("cancelled by sender"),
                "cancel must be reported as such: " + thrown.getMessage());
        assertFalse(protocol.isXmodemInProgress());
    }

    @Test
    void receiveFileDelta_xmodemReceiveFailureThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        // Feed EOT with no data blocks: the receive completes short, which is a genuine failure
        // (not a cancel) and must stay a plain IOException.
        serial.feedBytes(new byte[] {XModemTransfer.EOT});
        SyncProtocol protocol = new SyncProtocol(serial);

        IOException thrown =
                assertThrows(
                        IOException.class,
                        () ->
                                protocol.receiveFileDelta(
                                        tempDir.toFile(),
                                        "big.bin",
                                        50,
                                        false,
                                        0L,
                                        100,
                                        "abc",
                                        null));
        assertFalse(
                thrown instanceof TransferCancelledException,
                "a short transfer is not a cancel: " + thrown.getMessage());
        assertTrue(
                thrown.getMessage().contains("Failed to receive file delta"),
                "error must mention receive failure: " + thrown.getMessage());
        assertFalse(protocol.isXmodemInProgress());
    }

    // ========== receiveFileAppend (append-only tail transfer) ==========

    /** Concatenate base and tail into the sender's expected full file. */
    private byte[] concat(byte[] base, byte[] tail) {
        byte[] full = new byte[base.length + tail.length];
        System.arraycopy(base, 0, full, 0, base.length);
        System.arraycopy(tail, 0, full, base.length, tail.length);
        return full;
    }

    @ParameterizedTest
    @MethodSource
    void receiveFileAppend_appliesTailAndWritesFile(
            byte[] base, byte[] tail, boolean compressed, long lastModified) throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] full = concat(base, tail);
        byte[] payload = compressed ? CompressionUtil.compress(tail) : tail;
        assertTrue(
                payload.length <= 128,
                (compressed ? "compressed tail" : "tail") + " should fit one XMODEM block");

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(payload));

        protocol.receiveFileAppend(
                tempDir.toFile(),
                "app.log",
                payload.length,
                compressed,
                lastModified,
                base.length,
                full.length,
                HashUtil.md5Hex(full),
                null);

        assertArrayEquals(full, Files.readAllBytes(existing), "file must be base + tail");
    }

    static List<Arguments> receiveFileAppend_appliesTailAndWritesFile() {
        byte[] randomBase = new byte[200];
        new Random(20).nextBytes(randomBase);
        byte[] randomTail = new byte[30];
        new Random(21).nextBytes(randomTail);
        byte[] textBase = new byte[200];
        new Random(22).nextBytes(textBase);
        byte[] textTail = "another log line\n".repeat(6).getBytes();
        return List.of(
                Arguments.of(randomBase, randomTail, false, 12345L),
                Arguments.of(textBase, textTail, true, 0L));
    }

    @Test
    void receiveFileAppend_md5MismatchThrowsAndDoesNotCorruptFile() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);

        byte[] base = randomBytes(200, 23);
        byte[] tail = randomBytes(30, 24);

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        // A wrong final MD5 simulates a receiver base that does not byte-match the sender's
        // prefix (e.g. a CRLF/LF variant): the append must be rejected before any write.
        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileAppend(
                                        tempDir.toFile(),
                                        "app.log",
                                        tail.length,
                                        false,
                                        0L,
                                        base.length,
                                        base.length + tail.length,
                                        "00000000000000000000000000000000",
                                        null));
        assertTrue(
                thrown.getMessage().contains("verification failed"),
                "error must mention verification: " + thrown.getMessage());
        assertTrue(
                writeFailures.contains("app.log"),
                "a rejected reconstruction must be reported as a write failure so the sender"
                        + " withdraws its optimistic confirmation");
        assertArrayEquals(base, Files.readAllBytes(existing), "base file must be left intact");
        // The rejection must notify the sender (naming this receiver state) so it does not
        // repeat the same rejected append on every sync.
        assertTrue(
                serial.getWrittenLines()
                        .contains(
                                "[[SYNC:BASE_STALE:app.log:"
                                        + base.length
                                        + ":"
                                        + existing.toFile().lastModified()
                                        + ":"
                                        + HashUtil.md5Hex(base)
                                        + "]]"),
                "expected BASE_STALE notification, got: " + serial.getWrittenLines());
    }

    @Test
    void receiveFileAppend_baseSizeDriftThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);

        byte[] base = randomBytes(200, 25);
        byte[] tail = randomBytes(30, 26);

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        // Announce a base size that does not match the on-disk file: the receiver state drifted
        // since the manifest exchange, so the append must not be applied.
        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileAppend(
                                        tempDir.toFile(),
                                        "app.log",
                                        tail.length,
                                        false,
                                        0L,
                                        base.length - 1,
                                        base.length - 1 + tail.length,
                                        HashUtil.md5Hex(concat(base, tail)),
                                        null));
        assertTrue(
                thrown.getMessage().contains("size drifted"),
                "error must mention the drift: " + thrown.getMessage());
        assertTrue(writeFailures.contains("app.log"));
        assertArrayEquals(base, Files.readAllBytes(existing));
    }

    @Test
    void receiveFileAppend_missingExistingFileThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);
        List<String> writeFailures = new ArrayList<>();
        protocol.setWriteFailedHandler(writeFailures::add);

        byte[] tail = randomBytes(30, 27);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileAppend(
                                        tempDir.toFile(),
                                        "missing.log",
                                        tail.length,
                                        false,
                                        0L,
                                        200,
                                        230,
                                        "abc",
                                        null));
        assertTrue(
                thrown.getMessage().contains("existing file missing"),
                "error must mention missing base: " + thrown.getMessage());
        assertTrue(writeFailures.contains("missing.log"));
    }

    @Test
    void receiveFileAppend_finalSizeArithmeticMismatchThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] base = randomBytes(200, 28);
        byte[] tail = randomBytes(30, 29);

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileAppend(
                                        tempDir.toFile(),
                                        "app.log",
                                        tail.length,
                                        false,
                                        0L,
                                        base.length,
                                        base.length + tail.length + 1,
                                        "abc",
                                        null));
        assertTrue(
                thrown.getMessage().contains("Append size mismatch"),
                "error must mention the size mismatch: " + thrown.getMessage());
        assertArrayEquals(base, Files.readAllBytes(existing));
    }

    @Test
    void receiveFileAppend_oversizedFinalSizeThrows() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] base = randomBytes(200, 30);
        byte[] tail = randomBytes(30, 31);

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        // A final size beyond the 2 GB in-memory reconstruction limit must be rejected before
        // the reconstruction buffer is allocated or anything is written.
        TransferRejectedException thrown =
                assertThrows(
                        TransferRejectedException.class,
                        () ->
                                protocol.receiveFileAppend(
                                        tempDir.toFile(),
                                        "app.log",
                                        tail.length,
                                        false,
                                        0L,
                                        base.length,
                                        Integer.MAX_VALUE + 1L,
                                        HashUtil.md5Hex(concat(base, tail)),
                                        null));
        assertTrue(
                thrown.getMessage().contains("too large"),
                "error must mention the oversized target: " + thrown.getMessage());
        assertArrayEquals(base, Files.readAllBytes(existing));
    }

    @Test
    void receiveFileAppend_nullFinalMd5SkipsVerification() throws IOException {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SyncProtocol protocol = new SyncProtocol(serial);

        byte[] base = randomBytes(200, 30);
        byte[] tail = randomBytes(30, 31);
        byte[] full = concat(base, tail);

        Path existing = tempDir.resolve("app.log");
        Files.write(existing, base);
        serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

        protocol.receiveFileAppend(
                tempDir.toFile(),
                "app.log",
                tail.length,
                false,
                0L,
                base.length,
                full.length,
                null,
                null);
        assertArrayEquals(full, Files.readAllBytes(existing));
    }
}
