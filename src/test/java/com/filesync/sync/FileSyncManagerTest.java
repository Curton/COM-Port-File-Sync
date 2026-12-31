package com.filesync.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.protocol.BatchTransferSession;
import com.filesync.protocol.SyncProtocol;
import com.filesync.serial.XModemTransfer;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link FileSyncManager} connection-lifecycle and file-content routing behavior that is
 * otherwise unreachable by the service-level tests (which bypass the manager and exercise the
 * underlying services directly).
 *
 * <p>These tests drive the manager through a {@link ScriptedSerialPortManager} that feeds scripted
 * protocol frames into the listen loop and captures outbound writes. They cover:
 *
 * <ul>
 *   <li>The disconnect-on-loss policy: any unexpected link loss (remote DISCONNECT message,
 *       unplugged COM adapter, read failure) must tear down immediately without scheduling an
 *       automatic reconnect, so the UI returns straight to the initial disconnected state.
 *   <li>Manual disconnect sends a notification and tears down without reconnecting.
 *   <li>Incoming {@code CMD_FILE_CONTENT_REQ} for a small file is answered with base64 content;
 *       compressible content travels GZIP-compressed with the compression flag set.
 *   <li>Incoming {@code CMD_FILE_CONTENT_REQ} for a large incompressible file (&gt; 64 KB after
 *       compression) is answered with a {@code FILE_CONTENT_XFER} announcement carrying the exact
 *       payload size (index 0) and the compression flag (index 1).
 *   <li>Outgoing {@code fetchRemoteFileContent} decodes a base64 content response (small-file
 *       path), decompressing it when the compression flag is set.
 *   <li>Outgoing {@code fetchRemoteFileContent} parses the size from parameter index 0 and the
 *       compression flag from index 1 of a {@code FILE_CONTENT_XFER} announcement and receives the
 *       content via XMODEM — regression test for the parameter-index off-by-one that broke
 *       large-file conflict resolution.
 *   <li>Outgoing {@code cancelRemoteFetch} tells a streaming peer to stop and refreshes the sync
 *       controls, and stays silent when nothing is streaming.
 * </ul>
 */
class FileSyncManagerTest {

    @TempDir Path tempDir;

    // The manager routes manifest requests into the real coordinator, so any disk cache it
    // touches must land in the temp dir, never in the user's ~/.filesync.
    @BeforeEach
    void redirectDiskCaches() {
        CacheLocations.setOverrideForTest(tempDir.resolve("cache-dir").toFile());
    }

    @AfterEach
    void restoreDiskCaches() {
        CacheLocations.clearOverrideForTest();
    }

    @Test
    void remoteInitiatedDisconnect_tearsDownWithoutAutoReconnect() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            // Establish a live connection so a subsequent loss can trigger the lost callback.
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Remote side intentionally closes the link.
            serial.feedLine("[[SYNC:DISCONNECT]]");

            // markLost posts the reason log after onConnectionLost runs (which tears down).
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Connection closed by remote")),
                    Duration.ofSeconds(10));

            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.ConnectionEvent ce
                                                    && !ce.isConnected()),
                    "A disconnected ConnectionEvent should be posted");
            assertFalse(fsm.isRunning(), "Listen loop should be stopped after remote disconnect");
            assertFalse(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.LogEvent le
                                                    && le.getMessage()
                                                            .toLowerCase()
                                                            .contains("reconnect")),
                    "No reconnect log should be emitted for a remote-initiated disconnect");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void communicationLoss_tearsDownImmediatelyWithoutReconnect() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Simulate an unplugged COM adapter: the listen loop catches the IOException and
            // reports a communication failure, which must tear down immediately with no
            // reconnect attempt so the UI can return to the initial disconnected state.
            serial.causeReadLineFailure();

            // The disconnect event is posted after the teardown flips isRunning, so wait for the
            // event itself rather than asserting on it the moment the loop stops.
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ConnectionEvent ce
                                                            && !ce.isConnected()),
                    Duration.ofSeconds(10));

            assertFalse(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.LogEvent le
                                                    && le.getMessage()
                                                            .toLowerCase()
                                                            .contains("reconnect")),
                    "No reconnect log should be emitted when the link is lost");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void manualDisconnect_sendsNotificationAndTearsDownWithoutReconnect() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        try {
            fsm.startListening("TEST");

            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            fsm.disconnect(true); // notifyRemote = true

            assertFalse(fsm.isRunning(), "Listen loop should be stopped after manual disconnect");
            assertTrue(
                    serial.getWrittenLines().stream()
                            .anyMatch(line -> line.equals("[[SYNC:DISCONNECT]]")),
                    "Manual disconnect with notifyRemote should send a DISCONNECT notification");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequest_smallFile_respondsWithBase64Content() throws Exception {
        File folder = tempDir.resolve("content").toFile();
        folder.mkdirs();
        File doc = new File(folder, "doc.txt");
        Files.writeString(doc.toPath(), "hello");

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");

            String encodedPath = SyncProtocol.encodePathForProtocol("doc.txt");
            serial.feedLine("[[SYNC:FILE_CONTENT_REQ:" + encodedPath + "]]");

            String expectedContentB64 =
                    Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_DATA")),
                    Duration.ofSeconds(5));

            String dataLine =
                    serial.getWrittenLines().stream()
                            .filter(line -> line.contains("FILE_CONTENT_DATA"))
                            .findFirst()
                            .orElseThrow();
            // Five bytes ("hello") do not shrink under GZIP, so the response stays raw and the
            // compression flag at the end of the frame is false.
            assertEquals(
                    "[[SYNC:FILE_CONTENT_DATA:"
                            + encodedPath
                            + ":"
                            + expectedContentB64
                            + ":false]]",
                    dataLine,
                    "Response should carry the base64-encoded raw content with compressed=false");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequest_compressibleFile_respondsWithCompressedInlineContent()
            throws Exception {
        File folder = tempDir.resolve("content-compressed").toFile();
        folder.mkdirs();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            text.append("line ").append(i).append(" of a compressible preview document\n");
        }
        byte[] original = text.toString().getBytes(StandardCharsets.UTF_8);
        File doc = new File(folder, "notes.txt");
        Files.write(doc.toPath(), original);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");

            String encodedPath = SyncProtocol.encodePathForProtocol("notes.txt");
            serial.feedLine("[[SYNC:FILE_CONTENT_REQ:" + encodedPath + "]]");

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_DATA")),
                    Duration.ofSeconds(5));

            String dataLine =
                    serial.getWrittenLines().stream()
                            .filter(line -> line.contains("FILE_CONTENT_DATA"))
                            .findFirst()
                            .orElseThrow();
            String prefix = "[[SYNC:FILE_CONTENT_DATA:" + encodedPath + ":";
            assertTrue(dataLine.startsWith(prefix), "Unexpected frame layout: " + dataLine);
            assertTrue(
                    dataLine.endsWith(":true]]"),
                    "A compressible response must be flagged compressed: " + dataLine);
            String base64 =
                    dataLine.substring(prefix.length(), dataLine.length() - ":true]]".length());
            assertTrue(
                    base64.length() < original.length,
                    "The compressed base64 payload should be smaller than the raw file");
            assertArrayEquals(
                    original,
                    CompressionUtil.decompress(Base64.getDecoder().decode(base64)),
                    "Decompressing the response must recover the file content");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequest_largeCompressibleFile_compressesBelowXmodemThreshold()
            throws Exception {
        File folder = tempDir.resolve("content-large-compressed").toFile();
        folder.mkdirs();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            text.append("2026-12-18 12:00:00 INFO repeated log line ").append(i).append('\n');
        }
        byte[] original = text.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(
                original.length > 64 * 1024,
                "Test precondition: the raw file is larger than the XMODEM threshold");
        File log = new File(folder, "app.log");
        Files.write(log.toPath(), original);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");

            String encodedPath = SyncProtocol.encodePathForProtocol("app.log");
            serial.feedLine("[[SYNC:FILE_CONTENT_REQ:" + encodedPath + "]]");

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_DATA")),
                    Duration.ofSeconds(5));

            // Compressed well below the threshold, so the response fits in one inline frame
            // instead of an XMODEM session.
            assertFalse(
                    serial.getWrittenLines().stream()
                            .anyMatch(line -> line.contains("FILE_CONTENT_XFER")),
                    "A compressible file whose compressed size fits the threshold must go inline");
            String dataLine =
                    serial.getWrittenLines().stream()
                            .filter(line -> line.contains("FILE_CONTENT_DATA"))
                            .findFirst()
                            .orElseThrow();
            String prefix = "[[SYNC:FILE_CONTENT_DATA:" + encodedPath + ":";
            assertTrue(dataLine.startsWith(prefix), "Unexpected frame layout: " + dataLine);
            assertTrue(
                    dataLine.endsWith(":true]]"),
                    "A compressible response must be flagged compressed: " + dataLine);
            String base64 =
                    dataLine.substring(prefix.length(), dataLine.length() - ":true]]".length());
            assertArrayEquals(
                    original,
                    CompressionUtil.decompress(Base64.getDecoder().decode(base64)),
                    "Decompressing the response must recover the file content");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_smallFileResponse_returnsDecodedBytes() throws Exception {
        File folder = tempDir.resolve("root").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            startConnectedAsSender(fsm, serial);

            byte[] expected = "remote-content".getBytes(StandardCharsets.UTF_8);
            String encodedPath = SyncProtocol.encodePathForProtocol("remote.txt");
            String encodedContent = Base64.getEncoder().encodeToString(expected);

            // fetchRemoteFileContent runs synchronously on this thread and waits for a response.
            // Feed the response from a helper thread once the request has been sent (at which point
            // senderBlockingProtocolExchange is already set, so the listen loop cannot steal it).
            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_DATA:"
                                                + encodedPath
                                                + ":"
                                                + encodedContent
                                                + ":false]]");
                            },
                            "fsm-test-feeder");
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("remote.txt");
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertTrue(result != null, "fetchRemoteFileContent should return decoded content");
            assertTrue(
                    java.util.Arrays.equals(result, expected),
                    "Decoded remote content should match the scripted response");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_compressedInlineResponse_decompresses() throws Exception {
        File folder = tempDir.resolve("root-compressed-inline").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            startConnectedAsSender(fsm, serial);

            byte[] expected =
                    "compressible remote content for preview\n"
                            .repeat(300)
                            .getBytes(StandardCharsets.UTF_8);
            byte[] compressed = CompressionUtil.compress(expected);
            String encodedPath = SyncProtocol.encodePathForProtocol("remote.txt");
            String encodedContent = Base64.getEncoder().encodeToString(compressed);

            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_DATA:"
                                                + encodedPath
                                                + ":"
                                                + encodedContent
                                                + ":true]]");
                            },
                            "fsm-test-feeder-compressed-inline");
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("remote.txt");
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertArrayEquals(
                    expected,
                    result,
                    "A response flagged compressed must be decompressed before it is returned");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_concurrentFetches_waitForTheirTurnOnTheWire() throws Exception {
        File folder = tempDir.resolve("root-concurrent").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            startConnectedAsSender(fsm, serial);

            byte[] contentA = "content-a".getBytes(StandardCharsets.UTF_8);
            byte[] contentB = "content-b".getBytes(StandardCharsets.UTF_8);
            String encodedPathA = SyncProtocol.encodePathForProtocol("a.txt");
            String encodedPathB = SyncProtocol.encodePathForProtocol("b.txt");

            // The conflict dialog starts one fetch per card view on SwingWorker's shared pool, so
            // two fetches can be in flight while the user pages through cards. The first fetch
            // parks in its receive loop here: its request is on the wire, but no response is fed.
            AtomicReference<byte[]> resultA = new AtomicReference<>();
            AtomicReference<byte[]> resultB = new AtomicReference<>();
            CountDownLatch aDone = new CountDownLatch(1);
            CountDownLatch bDone = new CountDownLatch(1);
            Thread fetchA =
                    new Thread(
                            () -> {
                                resultA.set(fsm.fetchRemoteFileContent("a.txt"));
                                aDone.countDown();
                            },
                            "fsm-test-fetch-a");
            fetchA.start();
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("FILE_CONTENT_REQ:" + encodedPathA)),
                    Duration.ofSeconds(5));

            Thread fetchB =
                    new Thread(
                            () -> {
                                resultB.set(fsm.fetchRemoteFileContent("b.txt"));
                                bDone.countDown();
                            },
                            "fsm-test-fetch-b");
            fetchB.start();

            // While the first exchange is unanswered, the second fetch must not put its own
            // request on the wire: frames name no request they answer, so two in-flight requests
            // would let either caller consume the other's response (wrong content, silently).
            Thread.sleep(1500);
            assertFalse(
                    serial.getWrittenLines().stream()
                            .anyMatch(l -> l.contains("FILE_CONTENT_REQ:" + encodedPathB)),
                    "a second fetch must not send while the first exchange is still in flight");

            // Answering the first exchange releases the wire; only then may the second request go
            // out, and each fetch must receive its own content.
            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_DATA:"
                            + encodedPathA
                            + ":"
                            + Base64.getEncoder().encodeToString(contentA)
                            + ":false]]");
            assertTrue(
                    aDone.await(5, TimeUnit.SECONDS), "the first fetch must finish once answered");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("FILE_CONTENT_REQ:" + encodedPathB)),
                    Duration.ofSeconds(5));
            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_DATA:"
                            + encodedPathB
                            + ":"
                            + Base64.getEncoder().encodeToString(contentB)
                            + ":false]]");
            assertTrue(
                    bDone.await(5, TimeUnit.SECONDS), "the second fetch must finish once answered");

            assertArrayEquals(contentA, resultA.get(), "the first fetch must get its own content");
            assertArrayEquals(contentB, resultB.get(), "the second fetch must get its own content");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequest_largeFile_announcesXmodemTransferWithExactSize()
            throws Exception {
        File folder = tempDir.resolve("large-content").toFile();
        folder.mkdirs();
        // Just above XMODEM_CONTENT_THRESHOLD (64 KB) and incompressible, so the responder picks
        // the XMODEM path and the wire payload stays at its raw length.
        byte[] bigContent = incompressibleBytes(64 * 1024 + 1);
        File big = new File(folder, "big.bin");
        Files.write(big.toPath(), bigContent);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            String encodedPath = SyncProtocol.encodePathForProtocol("big.bin");
            serial.feedLine("[[SYNC:FILE_CONTENT_REQ:" + encodedPath + "]]");

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_XFER")),
                    Duration.ofSeconds(5));

            // The requester (fetchRemoteFileContent) parses the size from parameter index 0 and the
            // compression flag from index 1.
            assertTrue(
                    serial.getWrittenLines()
                            .contains("[[SYNC:FILE_CONTENT_XFER:" + bigContent.length + ":false]]"),
                    "Large incompressible response must announce FILE_CONTENT_XFER with the exact"
                            + " payload size (index 0) and compressed=false (index 1)");

            // Let the responder unwind: ACK the announcement, then fail the byte-level XMODEM
            // handshake read so the listen loop is not stuck in send retries during teardown.
            serial.failByteReads();
            serial.feedLine("[[SYNC:ACK]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Failed to send file content")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: a peer cancel that aborts a content XMODEM send arrives as the CAN pair followed
     * by a control-plane CMD_CANCEL. The handler catches the cancel as a TransferCancelledException,
     * and the trailing CMD_CANCEL must then be absorbed by the cancel-suppression branch — not run
     * the full "remote cancelled sync" reset, whose clearInputBuffer() swallows a follow-up content
     * request the requester pipelined right behind the cancel (observed on a slow CI runner after
     * cancelling a large preview fetch and immediately fetching a small file).
     */
    @Test
    void peerCancelledContentXmodem_absorbsTheTrailingCancelWithoutClearingPipelinedRequests()
            throws Exception {
        File folder = tempDir.resolve("content-cancel-followup").toFile();
        folder.mkdirs();
        byte[] bigContent = incompressibleBytes(64 * 1024 + 1);
        Files.write(new File(folder, "big.bin").toPath(), bigContent);
        byte[] smallContent = "follow-up content\n".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(folder, "small.txt").toPath(), smallContent);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_REQ:"
                            + SyncProtocol.encodePathForProtocol("big.bin")
                            + "]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_XFER")),
                    Duration.ofSeconds(5));

            // The peer ACKs the announcement, offers classic CRC mode ('C'), then cancels the
            // transfer with the CAN pair.
            serial.feedLine("[[SYNC:ACK]]");
            serial.feedBytes(new byte[] {XModemTransfer.C, XModemTransfer.CAN, XModemTransfer.CAN});
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Failed to send file content")),
                    Duration.ofSeconds(5));

            int clearsBeforeCancel = serial.getClearCalls();
            // The peer's control-plane cancel arrives together with its next pipelined request.
            serial.feedLine("[[SYNC:CANCEL]]");
            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_REQ:"
                            + SyncProtocol.encodePathForProtocol("small.txt")
                            + "]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(line -> line.contains("FILE_CONTENT_DATA")),
                    Duration.ofSeconds(5));

            assertEquals(
                    clearsBeforeCancel,
                    serial.getClearCalls(),
                    "the trailing CMD_CANCEL after a peer-cancelled XMODEM send must be absorbed,"
                            + " not run the input-clearing reset that swallows pipelined"
                            + " requests");
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.LogEvent le
                                                    && le.getMessage()
                                                            .equals("Remote cancelled transfer")),
                    "The trailing cancel should take the suppressed branch, got: " + events);
            assertFalse(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.LogEvent le
                                                    && le.getMessage()
                                                            .contains("Remote cancelled sync")),
                    "The trailing cancel must not trigger the remote-cancelled reset: " + events);
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_xmodemXferResponse_parsesSizeFromFirstParamAndReceivesBytes()
            throws Exception {
        File folder = tempDir.resolve("root-xfer").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);

            byte[] expected = new byte[100];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = (byte) i;
            }

            // Mirror the responder's sendFileContentViaXmodem: the announcement carries the size
            // as parameter index 0 and the compression flag as index 1, followed by the XMODEM
            // byte stream.
            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_XFER:" + expected.length + ":false]]");
                                serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(expected));
                            },
                            "fsm-test-feeder-xfer");
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("big.bin");
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertTrue(result != null, "fetchRemoteFileContent should return XMODEM content");
            assertTrue(
                    Arrays.equals(result, expected),
                    "Bytes received via XMODEM should match the scripted payload");
            assertTrue(
                    events.stream().anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    "A SyncControlRefreshEvent must be posted after the XMODEM content transfer"
                            + " completes");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_compressedXmodemResponse_decompresses() throws Exception {
        File folder = tempDir.resolve("root-xfer-compressed").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            startConnectedAsSender(fsm, serial);

            StringBuilder text = new StringBuilder();
            for (int i = 0; i < 1000; i++) {
                text.append("row ").append(i).append(" value-").append(i * 37).append('\n');
            }
            byte[] expected = text.toString().getBytes(StandardCharsets.UTF_8);
            byte[] compressed = CompressionUtil.compress(expected);

            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_XFER:"
                                                + compressed.length
                                                + ":true]]");
                                serial.feedBytes(buildSohBlocks(compressed));
                            },
                            "fsm-test-feeder-xfer-compressed");
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("big.txt");
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertArrayEquals(
                    expected,
                    result,
                    "A payload flagged compressed must be decompressed after the XMODEM receive");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void cancelRemoteFetch_whileThePeerIsStreaming_stopsItAndRefreshesTheControls()
            throws Exception {
        File folder = tempDir.resolve("root-cancel-fetch").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);

            // The announcement switches the fetch to XMODEM, but no block is fed: the peer is
            // streaming, which is the state a dismissed preview dialog finds it in. It goes out
            // only once the request is on the wire, so the listen loop (paused behind the fetch's
            // exchange flag) cannot consume the announcement first.
            AtomicReference<byte[]> fetched = new AtomicReference<>();
            CountDownLatch fetchDone = new CountDownLatch(1);
            Thread fetch =
                    new Thread(
                            () -> {
                                fetched.set(fsm.fetchRemoteFileContent("big.bin"));
                                fetchDone.countDown();
                            },
                            "fsm-test-fetch-cancel");
            fetch.start();
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("FILE_CONTENT_REQ")),
                    Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:FILE_CONTENT_XFER:4096:false]]");

            // Wait for the XMODEM session itself to start: isTransferBusy is already true during
            // the preceding command exchange because senderBlockingProtocolExchange is active.
            waitUntil(fsm::isXmodemTransferInProgress, Duration.ofSeconds(5));

            fsm.cancelRemoteFetch();

            assertTrue(
                    serial.getWrittenLines().contains("[[SYNC:CANCEL]]"),
                    "the peer must be told to stop streaming the blocks it is still sending");
            assertTrue(
                    events.stream().anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    "the transfer's progress events disabled the sync controls; they must be"
                            + " refreshed once the transfer is abandoned");

            // Let the abandoned receive unwind instead of waiting out its handshake window.
            serial.failByteReads();
            assertTrue(fetchDone.await(10, TimeUnit.SECONDS), "the fetch must unwind");
            // The latch counts down inside the fetch, before its thread finishes unwinding.
            fetch.join(5_000);
            assertFalse(fetch.isAlive(), "the fetch thread must not outlive its transfer");
            assertNull(fetched.get(), "an abandoned fetch reports no content");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void cancelRemoteFetch_withNothingStreaming_writesNothingToTheLine() throws Exception {
        File folder = tempDir.resolve("root-cancel-idle").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);

            fsm.cancelRemoteFetch();

            assertFalse(
                    serial.getWrittenLines().contains("[[SYNC:CANCEL]]"),
                    "a cancel signal on an idle line is a stray byte the peer has to make sense of");
            assertFalse(
                    events.stream().anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    "nothing ran, so there is no control state to refresh");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequest_largeFile_xmodemSend_postsSyncControlRefresh()
            throws Exception {
        File folder = tempDir.resolve("large-content-refresh").toFile();
        folder.mkdirs();
        // Just above XMODEM_CONTENT_THRESHOLD (64 KB) and incompressible, so the responder picks
        // the XMODEM path.
        byte[] bigContent = incompressibleBytes(64 * 1024 + 1);
        File big = new File(folder, "big.bin");
        Files.write(big.toPath(), bigContent);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            // Scripted peer: request the large file, ACK the FILE_CONTENT_XFER announcement, then
            // play the XMODEM receiver role — 'C' handshake plus a generous surplus of ACKs so
            // every 4K/128-byte block (and the final EOT) is acknowledged.
            String encodedPath = SyncProtocol.encodePathForProtocol("big.bin");
            serial.feedLine("[[SYNC:FILE_CONTENT_REQ:" + encodedPath + "]]");
            serial.feedLine("[[SYNC:ACK]]");
            byte[] peerBytes = new byte[1 + 60];
            peerBytes[0] = XModemTransfer.C;
            Arrays.fill(peerBytes, 1, peerBytes.length, XModemTransfer.ACK);
            serial.feedBytes(peerBytes);

            // The refresh event is the regression guard: XMODEM progress events disable the sync
            // controls while the transfer is in flight, and the refresh must restore them once it
            // completes (fix for buttons staying gray after cancelling conflict resolution).
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    Duration.ofSeconds(10));

            assertTrue(
                    serial.getWrittenLines()
                            .contains("[[SYNC:FILE_CONTENT_XFER:" + bigContent.length + ":false]]"),
                    "Large incompressible response must announce FILE_CONTENT_XFER with the exact"
                            + " payload size (index 0) and compressed=false (index 1)");
            assertFalse(
                    fsm.isTransferBusy(),
                    "isTransferBusy must be false after the XMODEM content transfer completes");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingSharedTextData_xmodemReceive_postsSyncControlRefresh() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            // Scripted peer: announce a large shared text (asking for the local clipboard copy),
            // then play the XMODEM sender role — a single SOH block carrying the payload, followed
            // by EOT.
            byte[] payload = "shared text body".getBytes(StandardCharsets.UTF_8);
            serial.feedLine("[[SYNC:SHARED_TEXT_DATA:12345:false:" + payload.length + ":true]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(payload));

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e
                                                                    instanceof
                                                                    SyncEvent
                                                                                    .SharedTextReceivedEvent
                                                                            ste
                                                            && ste.getText()
                                                                    .equals("shared text" + " body")
                                                            && ste.isAutoCopyToClipboard()),
                    Duration.ofSeconds(10));
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    Duration.ofSeconds(10));

            assertFalse(
                    fsm.isTransferBusy(),
                    "isTransferBusy must be false after the shared-text transfer settles");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteLogText_peerCancelledXmodem_postsSyncControlRefresh() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);

            // Scripted peer: ACK the TIME-SYNC marker request, announce a LOG_XFER transfer
            // once this side asks for the log, then abort it with CAN before any block.
            Thread feeder =
                    new Thread(
                            () -> {
                                serial.feedLine("[[SYNC:ACK]]");
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l -> l.equals("[[SYNC:LOG_REQ]]")),
                                        Duration.ofSeconds(5));
                                serial.feedLine("[[SYNC:LOG_XFER:2048]]");
                                serial.feedBytes(
                                        new byte[] {XModemTransfer.CAN, XModemTransfer.CAN});
                            },
                            "fsm-test-feeder-log-cancel");
            feeder.start();

            String remoteLog = fsm.fetchRemoteLogText();
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertNull(remoteLog, "A peer-cancelled log transfer must return null");
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.LogEvent le
                                                    && le.getMessage()
                                                            .contains("cancelled by sender")),
                    "The peer cancel should be logged benignly, got: " + events);
            assertTrue(
                    events.stream().anyMatch(e -> e instanceof SyncEvent.SyncControlRefreshEvent),
                    "A peer-cancelled XMODEM log transfer must still post a"
                            + " SyncControlRefreshEvent, or the sync controls stay disabled");
            assertFalse(
                    fsm.isTransferBusy(),
                    "isTransferBusy must be false after the cancelled transfer settles");
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression test for stale session state surviving a serial disconnect/reconnect: a log fetch
     * whose blocking exchange is in flight when the link is torn down must unwind quietly, leave no
     * stuck transfer-busy flags, and not interfere with a fresh session started on the same
     * manager. Before the fix, flags cleared only in worker finally-blocks stayed set for seconds
     * after the teardown, so the reconnected session could neither sync nor fetch the combined log.
     */
    @Test
    void midExchangeDisconnect_clearsSessionStateAndAllowsFreshReconnect() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        try {
            startConnectedAsSender(fsm, serial);

            // Park a fetch mid-exchange: the marker request on the wire proves the blocking
            // exchange is active and the fetch thread is waiting for the peer's marker ACK.
            AtomicReference<String> fetchResult = new AtomicReference<>("not-set");
            Thread fetcher =
                    new Thread(
                            () -> fetchResult.set(fsm.fetchRemoteLogText(20_000)),
                            "fsm-test-fetch-disconnect");
            fetcher.start();
            waitUntil(
                    () -> serial.getWrittenLines().contains("[[SYNC:LOG_MARKER_REQ]]"),
                    Duration.ofSeconds(5));

            // Teardown path (resetSessionScopedState + port close / epoch bump), the same one a
            // link loss or the user's disconnect takes.
            fsm.disconnect(false);

            fetcher.join(5_000);
            assertFalse(
                    fetcher.isAlive(),
                    "The in-flight fetch thread must terminate after disconnect");
            assertNull(fetchResult.get(), "A fetch aborted by teardown must yield null");
            assertFalse(
                    fsm.isTransferBusy(),
                    "Teardown must force-clear transfer-busy state instead of waiting for the"
                            + " aborted worker's finally block");
            assertFalse(fsm.isRunning(), "Listen loop should be stopped after disconnect");

            // The fresh session must come up cleanly on the same manager: no leftover flag from
            // the aborted exchange may park the new listener loop or freeze liveness detection.
            // The reconnect flow reopens the port (bumping the epoch again) before listening.
            serial.open("TEST");
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    // ========== Fetch progress ==========

    @Test
    void transferPercent_mapsBlockCountsOntoAPercent() {
        assertEquals(0, FileSyncManager.transferPercent(0, 10));
        assertEquals(33, FileSyncManager.transferPercent(1, 3));
        assertEquals(50, FileSyncManager.transferPercent(5, 10));
        assertEquals(100, FileSyncManager.transferPercent(10, 10));
        // A payload whose size the sender never announced has no known total, so nothing is
        // reported rather than a misleading 0%.
        assertEquals(-1, FileSyncManager.transferPercent(1, -1));
        assertEquals(-1, FileSyncManager.transferPercent(0, 0));
    }

    @Test
    void fetchRemoteFileContent_xmodemXferResponse_reportsTheTransferPercent() throws Exception {
        File folder = tempDir.resolve("root-percent").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);

            // Three 128-byte blocks, so the transfer reports 33% / 66% / 100% as blocks complete.
            byte[] payload = new byte[3 * 128];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) i;
            }
            List<Integer> percents = new CopyOnWriteArrayList<>();

            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_XFER:" + payload.length + ":false]]");
                                serial.feedBytes(buildSohBlocks(payload));
                            },
                            "fsm-test-feeder-percent");
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("percent.bin", percents::add);
            feeder.join(5_000);

            assertFalse(feeder.isAlive(), "Feeder thread should have completed");
            assertTrue(
                    Arrays.equals(result, payload),
                    "Bytes received via XMODEM should match the" + " scripted payload");
            // Only an XMODEM transfer reports: the percent is derived from the block count, so a
            // single-block payload would report only 100%.
            assertEquals(
                    List.of(33, 66, 100),
                    percents,
                    "Each completed block reports the transfer" + " percent");
        } finally {
            stopQuietly(fsm);
        }
    }

    /** Pseudo-random (high-entropy) bytes that GZIP cannot shrink. */
    private static byte[] incompressibleBytes(int size) {
        byte[] data = new byte[size];
        new java.util.Random(20261218L).nextBytes(data);
        return data;
    }

    /** Split a payload into 128-byte SOH blocks with block numbers and CRC, ending with EOT. */
    private static byte[] buildSohBlocks(byte[] payload) {
        java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
        int offset = 0;
        int blockNumber = 1;
        while (offset < payload.length) {
            int length = Math.min(128, payload.length - offset);
            byte[] block = new byte[128];
            Arrays.fill(block, (byte) 0x1A);
            System.arraycopy(payload, offset, block, 0, length);
            int crc = XModemTransfer.calculateCRC16(block);
            stream.write(XModemTransfer.SOH);
            stream.write(blockNumber);
            stream.write(255 - blockNumber);
            stream.writeBytes(block);
            stream.write((crc >> 8) & 0xFF);
            stream.write(crc & 0xFF);
            offset += length;
            blockNumber++;
        }
        stream.write(XModemTransfer.EOT);
        return stream.toByteArray();
    }

    /**
     * Connect (HEARTBEAT) and wait until the manager reports the connection alive, then settle the
     * session as a negotiated sender. The fetch guards require a completed role negotiation on top
     * of liveness (a stale pre-disconnect role must not run an exchange after a reconnect), so the
     * scripted session has to look like a negotiated one: {@code setIsSender(true)} sets isSender
     * and roleNegotiated synchronously, exactly the state a successful ROLE_NEGOTIATE exchange
     * leaves behind.
     */
    private static void startConnectedAsSender(
            FileSyncManager fsm, ScriptedSerialPortManager serial) throws Exception {
        fsm.startListening("TEST");
        serial.feedLine("[[SYNC:HEARTBEAT]]");
        waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
        fsm.setIsSender(true);
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        try {
            while (System.currentTimeMillis() < deadline) {
                if (condition.getAsBoolean()) {
                    return;
                }
                Thread.sleep(20);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new AssertionError("Timed out waiting for condition");
    }

    // ========== Locked received files (pending writes) ==========

    @Test
    void batchWithLockedFile_isQueuedForUserDecision_transfersContinue_retryAndSkipAllWork()
            throws Exception {
        File syncFolder = tempDir.resolve("sync").toFile();
        syncFolder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(syncFolder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");

            // Batch 1: "a.txt" is locked (a directory blocks the write), "b.txt" is writable.
            new File(syncFolder, "a.txt").mkdirs();
            byte[] batch1 =
                    buildBatch(
                            new String[] {"a.txt", "b.txt"},
                            new String[] {"A content", "B content"});
            serial.feedLine("[[SYNC:BATCH_DATA:" + batch1.length + "]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(batch1));

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "waiting for user decision")),
                    Duration.ofSeconds(10));

            assertTrue(
                    events.stream()
                            .noneMatch(
                                    e ->
                                            e instanceof SyncEvent.ErrorEvent ee
                                                    && ee.getMessage()
                                                            .contains("Batch receive failed")),
                    "A locked file must not abort the batch with 'Batch receive failed'");
            SyncEvent.PendingWriteEvent pendingEvent =
                    events.stream()
                            .filter(e -> e instanceof SyncEvent.PendingWriteEvent)
                            .map(e -> (SyncEvent.PendingWriteEvent) e)
                            .findFirst()
                            .orElseThrow();
            assertTrue(
                    pendingEvent.getPendingPaths().contains("a.txt"),
                    "The locked file must be announced to the UI for a user decision");
            assertTrue(
                    new File(syncFolder, "b.txt").isFile(),
                    "Other files in the same batch must still be written");
            assertEquals("B content", Files.readString(new File(syncFolder, "b.txt").toPath()));

            // A subsequent batch must still be received and written normally (transfer not
            // stalled).
            byte[] batch2 = buildBatch(new String[] {"c.txt"}, new String[] {"C content"});
            serial.feedLine("[[SYNC:BATCH_DATA:" + batch2.length + "]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(batch2));
            waitUntil(() -> new File(syncFolder, "c.txt").isFile(), Duration.ofSeconds(10));
            assertEquals("C content", Files.readString(new File(syncFolder, "c.txt").toPath()));

            // User releases the lock (closes the program) and clicks Retry -> the file is written.
            new File(syncFolder, "a.txt").delete();
            fsm.retryPendingWrites(List.of("a.txt"));
            waitUntil(() -> new File(syncFolder, "a.txt").isFile(), Duration.ofSeconds(10));
            assertEquals("A content", Files.readString(new File(syncFolder, "a.txt").toPath()));

            // Batch 3: "d.txt" is locked again; "Skip All" clears the queue.
            new File(syncFolder, "d.txt").mkdirs();
            byte[] batch3 = buildBatch(new String[] {"d.txt"}, new String[] {"D content"});
            serial.feedLine("[[SYNC:BATCH_DATA:" + batch3.length + "]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(batch3));
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.PendingWriteEvent pe
                                                            && pe.getPendingPaths()
                                                                    .contains("d.txt")),
                    Duration.ofSeconds(10));

            fsm.skipAllPendingWrites();
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.PendingWriteEvent pe
                                                            && pe.getPendingPaths().isEmpty()),
                    Duration.ofSeconds(10));
            assertFalse(
                    new File(syncFolder, "d.txt").isFile(),
                    "A skipped file must not be written (it will be re-synced later)");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingDeltaSigRequest_respondsWithSignatureData() throws Exception {
        File folder = tempDir.resolve("sig").toFile();
        folder.mkdirs();
        Files.writeString(new File(folder, "doc.txt").toPath(), "hello");

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Manager computes signatures and announces DELTA_SIG_DATA, then waits for an ACK and
            // the XMODEM send handshake. The ACK is fed (read by the handler), not written.
            serial.feedLine("[[SYNC:DELTA_SIG_REQ:doc.txt]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("DELTA_SIG_DATA")),
                    Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:ACK]]");
            serial.feedBytes(
                    new byte[] {
                        XModemTransfer.C,
                        XModemTransfer.ACK,
                        XModemTransfer.ACK,
                        XModemTransfer.ACK,
                        XModemTransfer.ACK
                    });
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingBaseStale_isRoutedToCoordinator() throws Exception {
        File folder = tempDir.resolve("stale").toFile();
        folder.mkdirs();

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // A malformed BASE_STALE (missing the md5 param) must be routed to the coordinator,
            // which logs and ignores it — chosen so the test records no cache file in the real
            // user-home .filesync directory.
            serial.feedLine("[[SYNC:BASE_STALE:doc.txt:100:42]]");

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "malformed BASE_STALE")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileDelta_reconstructsAndWritesFile() throws Exception {
        File folder = tempDir.resolve("delta").toFile();
        folder.mkdirs();
        File doc = new File(folder, "doc.txt");
        Files.write(doc.toPath(), "hello".getBytes(StandardCharsets.UTF_8));

        byte[] source = "world".getBytes(StandardCharsets.UTF_8);
        // All-literal delta (no matchable blocks): header + LITERAL("world").
        byte[] delta =
                com.filesync.delta.DeltaEncoder.encode(
                        source,
                        new com.filesync.delta.FileSignatures(
                                "doc.txt", 64, 0, source.length, List.of()));
        String sourceMd5 = com.filesync.delta.HashUtil.md5Hex(source);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // sendFileDelta sends the path raw (escaped, not base64), so the frame uses the raw
            // path.
            serial.feedLine(
                    "[[SYNC:FILE_DELTA:doc.txt:" + delta.length + ":false:0:5:" + sourceMd5 + "]]");
            // The receiver ACKs the announcement, then receives the delta via XMODEM.
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

            waitUntil(
                    () -> serial.getWrittenLines().stream().anyMatch(l -> l.equals("[[SYNC:ACK]]")),
                    Duration.ofSeconds(5));
            // The ACK only proves the announcement was routed: it is written before the XMODEM
            // transfer starts. Wait for the reconstruction itself, or a slow transfer lets the
            // assertion race ahead of the write and read the unmodified base file.
            waitUntil(
                    () -> {
                        try {
                            return "world".contentEquals(Files.readString(doc.toPath()));
                        } catch (IOException e) {
                            return false;
                        }
                    },
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression test for the preview read-timeout deadlock: when the peer stops answering the
     * manifest round-trip, {@code previewSync} must surface the timeout and report it as a link
     * failure without waiting for the heartbeat scheduler, so reconnect recovery starts. The wait
     * is idle-bounded (the receiver keeps sending heartbeats while it generates, so silence means a
     * dead peer): the test shrinks the grace window to keep the run fast; production runs the 30 s
     * default.
     */
    @Test
    void previewSync_readTimeout_failsConnectionWithinIdleBound() throws Exception {
        long productionIdleMs = SyncCoordinator.MANIFEST_WAIT_IDLE_MS;
        SyncCoordinator.MANIFEST_WAIT_IDLE_MS = 300;
        try {
            File folder = tempDir.resolve("preview-timeout").toFile();
            folder.mkdirs();
            Files.writeString(new File(folder, "a.txt").toPath(), "content");

            ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
            FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
            fsm.setSyncFolder(folder);
            List<SyncEvent> events = new CopyOnWriteArrayList<>();
            fsm.getEventBus().register(events::add);
            try {
                fsm.startListening("TEST");

                serial.feedLine("[[SYNC:HEARTBEAT]]");
                waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
                // Remote priority 1 is far below this machine's, so negotiation settles us as
                // Sender.
                serial.feedLine("[[SYNC:ROLE_NEGOTIATE:1:1]]");
                waitUntil(
                        () ->
                                events.stream()
                                        .anyMatch(
                                                e ->
                                                        e instanceof SyncEvent.LogEvent le
                                                                && le.getMessage()
                                                                        .startsWith(
                                                                                "Role negotiated:")),
                        Duration.ofSeconds(5));

                // Once the manifest request goes out, make every read time out like a dead peer.
                Thread feeder =
                        new Thread(
                                () -> {
                                    waitUntil(
                                            () ->
                                                    serial.getWrittenLines().stream()
                                                            .anyMatch(
                                                                    l ->
                                                                            l.contains(
                                                                                    "MANIFEST_REQ")),
                                            Duration.ofSeconds(5));
                                    serial.causeReadTimeout();
                                },
                                "fsm-test-timeout-feeder");
                feeder.start();

                RuntimeException thrown =
                        assertThrows(RuntimeException.class, () -> fsm.previewSync());
                feeder.join(5_000);
                assertFalse(feeder.isAlive(), "Feeder thread should have completed");
                assertTrue(
                        thrown.getMessage().contains("Timeout waiting for command"),
                        "previewSync should surface the idle-bounded manifest timeout: "
                                + thrown.getMessage());
                assertTrue(
                        thrown.getMessage().contains("peer silent"),
                        "the timeout names the liveness failure: " + thrown.getMessage());

                // The idle-bounded timeout must tear the connection down without waiting for the
                // heartbeat scheduler to declare the loss on its next check.
                waitUntil(() -> !fsm.isConnectionAlive(), Duration.ofSeconds(5));
                assertTrue(
                        events.stream()
                                        .filter(e -> e instanceof SyncEvent.LogEvent le)
                                        .map(
                                                e ->
                                                        ((SyncEvent.LogEvent) e)
                                                                .getMessage()
                                                                .toLowerCase())
                                        .anyMatch(m -> m.contains("timeout"))
                                || events.stream()
                                        .anyMatch(
                                                e ->
                                                        e instanceof SyncEvent.ConnectionEvent ce
                                                                && !ce.isConnected()),
                        "The link loss should be logged or posted: " + events);
            } finally {
                stopQuietly(fsm);
            }
        } finally {
            SyncCoordinator.MANIFEST_WAIT_IDLE_MS = productionIdleMs;
        }
    }

    /**
     * Regression: a sender-side cancel (CAN during an incoming file transfer) is an expected
     * outcome. The listen loop must log it benignly and keep the connection up instead of reporting
     * a communication error and tearing the link down.
     */
    @Test
    void incomingTransferCancelledByRemote_keepsConnectionUp() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(tempDir.toFile());
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Feed a FILE_DATA command; the listener thread ACKs and blocks in xmodem.receive.
            serial.feedLine("[[SYNC:FILE_DATA:incoming.bin:50:false:0]]");
            waitUntil(
                    () -> serial.getWrittenLines().contains("[[SYNC:ACK]]"), Duration.ofSeconds(5));
            // The sender cancels: XMODEM CAN followed by the control-plane CMD_CANCEL.
            serial.feedBytes(new byte[] {XModemTransfer.CAN, XModemTransfer.CAN});
            serial.feedLine("[[SYNC:CANCEL]]");

            // The cancel is logged as a benign event...
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "cancelled by sender")),
                    Duration.ofSeconds(10));

            // ...no ERROR is raised anywhere...
            assertTrue(
                    events.stream().noneMatch(e -> e instanceof SyncEvent.ErrorEvent),
                    "A peer cancel must not surface as an ERROR: "
                            + events.stream()
                                    .filter(e -> e instanceof SyncEvent.ErrorEvent)
                                    .toList());

            // ...and the connection survives the cancel.
            assertTrue(fsm.isRunning(), "Listen loop must keep running after a cancelled transfer");
            assertTrue(
                    fsm.isConnectionAlive(),
                    "Connection must stay alive after a cancelled transfer");
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: a recoverable receiver-side rejection of a delta (e.g. MD5 mismatch against a
     * stale base) sends {@code CMD_BASE_STALE} and logs an error, but must keep the listen loop and
     * connection alive instead of escalating to a communication failure and tearing down the link.
     * The rejected path must also appear in the end-of-session {@code CMD_WRITE_FAILURES} report so
     * the sender withdraws its optimistic confirmation of the delivery.
     */
    @Test
    void incomingDeltaMd5Mismatch_sendsBaseStaleAndKeepsConnectionAlive() throws Exception {
        File folder = tempDir.resolve("delta-mismatch").toFile();
        folder.mkdirs();
        File doc = new File(folder, "doc.txt");
        Files.writeString(doc.toPath(), "hello", StandardCharsets.UTF_8);

        byte[] newBytes = "world".getBytes(StandardCharsets.UTF_8);
        com.filesync.delta.FileSignatures sigs =
                com.filesync.delta.SignatureUtil.compute("doc.txt", doc);
        byte[] delta = com.filesync.delta.DeltaEncoder.encode(newBytes, sigs);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Announce a mismatched sourceMd5 so delta verification rejects the transfer.
            serial.feedLine(
                    "[[SYNC:FILE_DELTA:doc.txt:"
                            + delta.length
                            + ":false:0:"
                            + newBytes.length
                            + ":00000000000000000000000000000000]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(delta));

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.startsWith("[[SYNC:BASE_STALE:doc.txt:")),
                    Duration.ofSeconds(5));
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent err
                                                            && err.getMessage()
                                                                    .contains(
                                                                            "verification failed")),
                    Duration.ofSeconds(5));

            // The link must stay up so the sender can receive BASE_STALE and continue the session.
            assertTrue(fsm.isRunning(), "Listen loop must stay running after delta MD5 rejection");
            assertTrue(
                    fsm.isConnectionAlive(),
                    "Connection must stay alive after delta MD5 rejection");
            assertEquals("hello", Files.readString(doc.toPath(), StandardCharsets.UTF_8));

            // Subsequent frames (heartbeat) are still processed on the live connection.
            int acksBefore =
                    (int)
                            serial.getWrittenLines().stream()
                                    .filter(l -> l.equals("[[SYNC:HEARTBEAT_ACK]]"))
                                    .count();
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                            .filter(l -> l.equals("[[SYNC:HEARTBEAT_ACK]]"))
                                            .count()
                                    > acksBefore,
                    Duration.ofSeconds(5));
            assertTrue(fsm.isConnectionAlive());

            serial.feedLine("[[SYNC:SYNC_COMPLETE]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(
                                            l ->
                                                    l.contains("WRITE_FAILURES")
                                                            && l.contains("doc.txt")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: a recoverable receiver-side rejection of an append (e.g. drifted base size) must
     * keep the connection alive and report the path in {@code CMD_WRITE_FAILURES} when the session
     * completes.
     */
    @Test
    void incomingAppendBaseDrift_keepsConnectionAliveAndReportsWriteFailure() throws Exception {
        File folder = tempDir.resolve("append-drift").toFile();
        folder.mkdirs();
        File log = new File(folder, "app.log");
        Files.writeString(log.toPath(), "hello", StandardCharsets.UTF_8);

        byte[] tail = " world".getBytes(StandardCharsets.UTF_8);

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Announce baseSize=99 (actual is 5) so applyReceivedAppend rejects for size drift.
            serial.feedLine(
                    "[[SYNC:FILE_APPEND:app.log:"
                            + tail.length
                            + ":false:0:99:"
                            + (99 + tail.length)
                            + ":00000000000000000000000000000000]]");
            serial.feedBytes(ScriptedSerialPortManager.buildSohFrame(tail));

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent err
                                                            && err.getMessage()
                                                                    .contains("size drifted")),
                    Duration.ofSeconds(5));

            assertTrue(fsm.isRunning(), "Listen loop must stay running after append base drift");
            assertTrue(
                    fsm.isConnectionAlive(), "Connection must stay alive after append base drift");
            assertEquals("hello", Files.readString(log.toPath(), StandardCharsets.UTF_8));

            serial.feedLine("[[SYNC:SYNC_COMPLETE]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(
                                            l ->
                                                    l.contains("WRITE_FAILURES")
                                                            && l.contains("app.log")),
                    Duration.ofSeconds(5));
            assertTrue(fsm.isConnectionAlive());
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void cancellingWhileThePeerIsStillStreamingDoesNotPurgeTheInboundStream() throws Exception {
        // The receiving side has no sync worker to interrupt: its cancel is written from the
        // executor while the listener thread is parked inside xmodem.receive(). Draining the input
        // there tears the block the receive loop is midway through and desynchronizes the rest of
        // the stream into a "too many errors" abort - the field failure that ended with a dead
        // link. The terminal CAN the peer answers with is what stops the receive cleanly.
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(tempDir.toFile());
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // Announce a file and leave the transfer without data: the receive is parked mid-file.
            serial.feedLine("[[SYNC:FILE_DATA:incoming.bin:500:false:0]]");
            waitUntil(
                    () -> serial.getWrittenLines().contains("[[SYNC:ACK]]"), Duration.ofSeconds(5));
            waitUntil(fsm::isTransferBusy, Duration.ofSeconds(5));
            int clearsBeforeCancel = serial.getClearCalls();

            fsm.cancelSync();

            waitUntil(
                    () -> serial.getWrittenLines().contains("[[SYNC:CANCEL]]"),
                    Duration.ofSeconds(5));
            assertEquals(
                    clearsBeforeCancel,
                    serial.getClearCalls(),
                    "a cancel must not purge the inbound stream its own receive is reading");
            assertTrue(
                    events.stream().noneMatch(e -> e instanceof SyncEvent.ErrorEvent),
                    "cancelling a receive must not surface an ERROR: "
                            + events.stream()
                                    .filter(e -> e instanceof SyncEvent.ErrorEvent)
                                    .toList());
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingCancelFrameAtTheReceiveBoundary_abortsTheTransferBenignly() throws Exception {
        // The field shape: the sender's user cancels while blocks are in flight, and the only thing
        // that reaches this side cleanly is the control-plane [[SYNC:CANCEL]] frame - the raw CAN
        // bytes are indistinguishable from block data at the position they land. The receive used
        // to ACK the frame as a block-boundary interleave and keep waiting, so the transfer gate
        // stayed closed, heartbeats went unanswered, and the link was declared lost ~30 s later.
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(tempDir.toFile());
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // A FILE_DATA announcement puts the listener thread inside xmodem.receive().
            serial.feedLine("[[SYNC:FILE_DATA:incoming.bin:500:false:0]]");
            waitUntil(
                    () -> serial.getWrittenLines().contains("[[SYNC:ACK]]"), Duration.ofSeconds(5));

            // Only the framed cancel arrives: no raw CAN byte, which a sender that cancels at a
            // block boundary may legitimately never manage to place where this side reads it.
            serial.feedLine("[[SYNC:CANCEL]]");

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "cancelled by sender")),
                    Duration.ofSeconds(5));
            assertTrue(
                    events.stream().noneMatch(e -> e instanceof SyncEvent.ErrorEvent),
                    "a framed cancel must not surface as an ERROR: "
                            + events.stream()
                                    .filter(e -> e instanceof SyncEvent.ErrorEvent)
                                    .toList());

            // The gate is released, so liveness checks and the next exchange work again...
            assertFalse(
                    fsm.isTransferBusy(),
                    "the aborted receive must release the transfer gate immediately");
            assertTrue(fsm.isConnectionAlive(), "the link must survive the cancel");

            // ...and the listener answers heartbeats again instead of staying parked.
            long heartbeatAcksBefore =
                    serial.getWrittenLines().stream()
                            .filter(l -> l.contains("HEARTBEAT_ACK"))
                            .count();
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                            .filter(l -> l.contains("HEARTBEAT_ACK"))
                                            .count()
                                    > heartbeatAcksBefore,
                    Duration.ofSeconds(5));
            assertTrue(fsm.isConnectionAlive(), "the answered heartbeat must keep the link alive");
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: a bare "Read timeout" reaching the listen loop is not a dead link. It is what a
     * peer that stopped mid-frame looks like — e.g. an abandoned XMODEM payload still trickling in
     * after this side's own preview fetch gave up. The loop must log it as stray data and keep the
     * session up, instead of raising a communication error and tearing the link down.
     */
    @Test
    void readTimeoutInListenLoop_keepsConnectionUp() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            // With no synchronous exchange owning the stream, the loop reads the port itself; make
            // that read report the same timeout a stalled peer produces.
            serial.causeReadTimeout();

            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains("stray data")),
                    Duration.ofSeconds(10));

            // The timeout is reported as a plain log line, never an ERROR...
            assertTrue(
                    events.stream()
                            .noneMatch(
                                    e ->
                                            e instanceof SyncEvent.ErrorEvent ee
                                                    && ee.getMessage()
                                                            .contains("Communication error")),
                    "A read timeout must not surface as a communication ERROR: " + events);

            // ...and the link is left alone for the heartbeat to judge.
            assertTrue(fsm.isRunning(), "Listen loop must keep running after a read timeout");
            assertTrue(
                    fsm.isConnectionAlive(),
                    "Connection must stay alive after a read timeout with the port still open");
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: a silent peer during delta signature exchange must fail within
     * DELTA_SIG_WAIT_IDLE_MS, tear down the connection, and NOT fall back to sending
     * CMD_BATCH_DATA/CMD_FILE_DATA into a potentially desynchronized wire.
     */
    @Test
    void deltaSignatureRequest_silentPeer_failsWithinIdleBoundWithoutFallingBack()
            throws Exception {
        long productionIdleMs = SyncCoordinator.DELTA_SIG_WAIT_IDLE_MS;
        SyncCoordinator.DELTA_SIG_WAIT_IDLE_MS = 300;
        try {
            File folder = tempDir.resolve("delta-sig-timeout").toFile();
            folder.mkdirs();
            byte[] payload = new byte[16 * 1024];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (i * 31);
            }
            File localFile = new File(folder, "big.bin");
            Files.write(localFile.toPath(), payload);

            ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
            FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
            fsm.setSyncFolder(folder);
            List<SyncEvent> events = new CopyOnWriteArrayList<>();
            fsm.getEventBus().register(events::add);
            try {
                fsm.startListening("TEST");

                serial.feedLine("[[SYNC:HEARTBEAT]]");
                waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
                serial.feedLine("[[SYNC:ROLE_NEGOTIATE:1:1]]");
                waitUntil(
                        () ->
                                events.stream()
                                        .anyMatch(
                                                e ->
                                                        e instanceof SyncEvent.LogEvent le
                                                                && le.getMessage()
                                                                        .startsWith(
                                                                                "Role negotiated:")),
                        Duration.ofSeconds(5));

                // Once DELTA_SIG_REQ goes out, simulate a silent peer (read timeouts only).
                Thread feeder =
                        new Thread(
                                () -> {
                                    waitUntil(
                                            () ->
                                                    serial.getWrittenLines().stream()
                                                            .anyMatch(
                                                                    l ->
                                                                            l.contains(
                                                                                    "DELTA_SIG_REQ")),
                                            Duration.ofSeconds(5));
                                    serial.causeReadTimeout();
                                },
                                "fsm-test-delta-sig-timeout-feeder");
                feeder.start();

                FileChangeDetector.FileInfo localInfo =
                        new FileChangeDetector.FileInfo(
                                "big.bin", payload.length, localFile.lastModified(), "local-md5");
                SyncPreviewPlan plan =
                        new SyncPreviewPlan(
                                List.of(localInfo),
                                List.of(),
                                List.of(),
                                List.of(),
                                payload.length,
                                false,
                                List.of(),
                                java.util.Set.of("big.bin"));
                fsm.initiateSync(plan);

                waitUntil(
                        () ->
                                events.stream()
                                        .anyMatch(
                                                e ->
                                                        e instanceof SyncEvent.ErrorEvent ee
                                                                && ee.getMessage()
                                                                        .contains(
                                                                                "DELTA_SIG_DATA")),
                        Duration.ofSeconds(5));
                feeder.join(5_000);
                assertFalse(feeder.isAlive(), "Feeder thread should have completed");

                waitUntil(() -> !fsm.isConnectionAlive(), Duration.ofSeconds(5));
                assertTrue(
                        serial.getWrittenLines().stream()
                                .noneMatch(
                                        l -> l.contains("BATCH_DATA") || l.contains("FILE_DATA")),
                        "Sender must not fall back to full transfer after DELTA_SIG_DATA timeout: "
                                + serial.getWrittenLines());
            } finally {
                stopQuietly(fsm);
            }
        } finally {
            SyncCoordinator.DELTA_SIG_WAIT_IDLE_MS = productionIdleMs;
        }
    }

    /**
     * Regression: while previewSync() is waiting on CMD_MANIFEST_DATA,
     * senderBlockingProtocolExchange must gate both FileDropService and SharedTextService
     * (including oversized shared text that would otherwise call waitForCommand(ACK) and steal
     * commandLineOwner). Once preview settles, queued shared text must flush automatically.
     */
    @Test
    void previewSync_blocksDropAndQueuesSharedText_withoutStealingCommandLine() throws Exception {
        File folder = tempDir.resolve("preview-gate").toFile();
        folder.mkdirs();
        File dropFile = tempDir.resolve("dropped.txt").toFile();
        Files.writeString(dropFile.toPath(), "drop-payload");

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:ROLE_NEGOTIATE:1:1]]");
            waitUntil(fsm::isRoleNegotiated, Duration.ofSeconds(5));

            CountDownLatch previewFinished = new CountDownLatch(1);
            Thread previewThread =
                    new Thread(
                            () -> {
                                try {
                                    fsm.previewSync();
                                } catch (RuntimeException ignored) {
                                    // Cancelled intentionally below to unwind after verifying ACK.
                                } finally {
                                    previewFinished.countDown();
                                }
                            },
                            "fsm-test-preview-gate");
            previewThread.start();

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("MANIFEST_REQ")),
                    Duration.ofSeconds(5));
            assertTrue(
                    fsm.isTransferBusy(),
                    "isTransferBusy must be true during preview manifest exchange");

            // Drop file must be rejected instead of writing CMD_DROP_FILE / stealing the line.
            fsm.sendDropFile(dropFile);
            assertTrue(
                    serial.getWrittenLines().stream().noneMatch(l -> l.contains("DROP_FILE")),
                    "CMD_DROP_FILE must not be sent during preview: " + serial.getWrittenLines());
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof SyncEvent.ErrorEvent ee
                                                    && ee.getMessage().contains("blocked")),
                    "Drop attempt during preview should report blocked error: " + events);

            // Oversized shared text must queue instead of starting XMODEM / waitForCommand(ACK).
            fsm.sendSharedText("A".repeat(4096), false);
            assertTrue(
                    serial.getWrittenLines().stream()
                            .noneMatch(l -> l.contains("SHARED_TEXT_DATA")),
                    "Oversized shared text must not be sent during preview: "
                            + serial.getWrittenLines());

            // Replace pending slot with an inline shared text so we can observe automatic flush
            // after preview finishes without needing an XMODEM ACK responder.
            fsm.sendSharedText("after-preview", false);
            assertTrue(
                    serial.getWrittenLines().stream().noneMatch(l -> l.contains("SHARED_TEXT")),
                    "Inline shared text must stay queued during preview: "
                            + serial.getWrittenLines());

            // Preview thread still owns the command line: feeding CMD_CANCEL unwinds it cleanly.
            serial.feedLine("[[SYNC:CANCEL]]");
            assertTrue(
                    previewFinished.await(5, TimeUnit.SECONDS),
                    "Preview thread must unwind promptly on CMD_CANCEL");
            previewThread.join(5_000);

            // Once preview releases the protocol exchange gate, the queued shared text flushes.
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("SHARED_TEXT:")),
                    Duration.ofSeconds(5));
            assertFalse(
                    fsm.isTransferBusy(), "isTransferBusy must be false after preview finishes");
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: preflight (requestRemoteFolderContext) must gate concurrent drops and shared
     * text, receive its own FOLDER_CONTEXT_DATA cleanly, and flush queued shared text afterward.
     */
    @Test
    void preflightFolderContext_blocksDropAndFlushesQueuedSharedTextOnExit() throws Exception {
        File folder = tempDir.resolve("preflight-gate").toFile();
        folder.mkdirs();
        File dropFile = tempDir.resolve("preflight-drop.txt").toFile();
        Files.writeString(dropFile.toPath(), "drop-payload");

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:ROLE_NEGOTIATE:1:1]]");
            waitUntil(fsm::isRoleNegotiated, Duration.ofSeconds(5));

            AtomicReference<String> remoteFolder = new AtomicReference<>();
            CountDownLatch preflightDone = new CountDownLatch(1);
            Thread preflightThread =
                    new Thread(
                            () -> {
                                remoteFolder.set(fsm.requestRemoteFolderContext());
                                preflightDone.countDown();
                            },
                            "fsm-test-preflight-gate");
            preflightThread.start();

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("FOLDER_CONTEXT_REQ")),
                    Duration.ofSeconds(5));
            assertTrue(
                    fsm.isTransferBusy(),
                    "isTransferBusy must be true during folder-context preflight");

            fsm.sendDropFile(dropFile);
            fsm.sendSharedText("after-preflight", false);
            assertTrue(
                    serial.getWrittenLines().stream()
                            .noneMatch(l -> l.contains("DROP_FILE") || l.contains("SHARED_TEXT")),
                    "Drop and shared text must stay off the wire during preflight: "
                            + serial.getWrittenLines());

            String encodedRemote = SyncProtocol.encodePathForProtocol("/remote/project");
            serial.feedLine("[[SYNC:FOLDER_CONTEXT_DATA:" + encodedRemote + "]]");
            assertTrue(
                    preflightDone.await(5, TimeUnit.SECONDS),
                    "Preflight must receive its response cleanly");
            assertEquals("/remote/project", remoteFolder.get());

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("SHARED_TEXT:")),
                    Duration.ofSeconds(5));
            assertFalse(fsm.isTransferBusy());
        } finally {
            stopQuietly(fsm);
        }
    }

    /**
     * Regression: reverse mutual exclusion — while a drop transfer owns the wire, previewSync() and
     * requestRemoteFolderContext() must not enter a protocol exchange.
     */
    @Test
    void activeDropTransfer_blocksPreviewAndPreflight() throws Exception {
        File folder = tempDir.resolve("drop-blocks-preview").toFile();
        folder.mkdirs();
        File dropFile = tempDir.resolve("active-drop.txt").toFile();
        Files.writeString(dropFile.toPath(), "drop-payload");

        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:ROLE_NEGOTIATE:1:1]]");
            waitUntil(fsm::isRoleNegotiated, Duration.ofSeconds(5));

            CountDownLatch dropFinished = new CountDownLatch(1);
            Thread dropThread =
                    new Thread(
                            () -> {
                                fsm.sendDropFile(dropFile);
                                dropFinished.countDown();
                            },
                            "fsm-test-active-drop");
            dropThread.start();

            waitUntil(
                    () -> serial.getWrittenLines().stream().anyMatch(l -> l.contains("DROP_FILE")),
                    Duration.ofSeconds(5));
            assertTrue(fsm.isTransferBusy());

            assertThrows(
                    IllegalStateException.class,
                    fsm::previewSync,
                    "previewSync must be rejected while a drop transfer is active");
            assertEquals(
                    "",
                    fsm.requestRemoteFolderContext(),
                    "requestRemoteFolderContext must not run while a drop transfer is active");
            assertTrue(
                    serial.getWrittenLines().stream()
                            .noneMatch(
                                    l ->
                                            l.contains("MANIFEST_REQ")
                                                    || l.contains("FOLDER_CONTEXT_REQ")),
                    "Preview/preflight must not write to the wire during a drop transfer");

            serial.feedLine("[[SYNC:CANCEL]]");
            assertTrue(dropFinished.await(5, TimeUnit.SECONDS));
            assertFalse(fsm.isTransferBusy());
        } finally {
            stopQuietly(fsm);
        }
    }

    /** Build a single-frame batch from (relativePath, content) pairs, keeping the pair order. */
    private static byte[] buildBatch(String[] paths, String[] contents) throws Exception {
        List<Object[]> files = new ArrayList<>();
        for (int i = 0; i < paths.length; i++) {
            File staging = File.createTempFile("batch-src-", ".txt");
            Files.writeString(staging.toPath(), contents[i]);
            files.add(new Object[] {staging, paths[i]});
        }
        return BatchTransferSession.buildBatch(files, 65536);
    }

    @Test
    void incomingBatchData_whenSyncFolderNull_sendsErrorWithoutAck() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        try {
            fsm.startListening("TEST");

            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));
            serial.feedLine("[[SYNC:BATCH_DATA:100]]");

            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("[[SYNC:ERROR:")),
                    Duration.ofSeconds(5));
            assertTrue(
                    serial.getWrittenLines().stream().noneMatch(l -> l.contains("[[SYNC:ACK]]")),
                    "BATCH_DATA with null syncFolder must not be acknowledged");
        } finally {
            stopQuietly(fsm);
        }
    }

    // ========== additional coverage: accessors, guards, frames ==========

    @Test
    void stateAccessorsAndRoleConfirmation() {
        FileSyncManager fsm =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));

        assertFalse(fsm.isSyncing());
        assertFalse(fsm.wasManuallyDisconnected());
        assertTrue(fsm.confirmCurrentRoleIfNeeded(true));
        assertFalse(fsm.confirmCurrentRoleIfNeeded(false));
        assertTrue(fsm.isRoleNegotiated());
        assertTrue(fsm.isSender());
    }

    @Test
    void disconnectWithoutNotifyMarksManualAndStopListeningLogsPendingWrites() throws Exception {
        FileSyncManager fsm =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        PendingFileWriteService pending =
                (PendingFileWriteService) field(fsm, "pendingFileWriteService");
        pending.enqueue(tempDir.toFile(), "locked.txt", new byte[0], 0L, "in use");
        events.clear();

        fsm.disconnect(false);

        assertTrue(fsm.wasManuallyDisconnected());
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.LogEvent le
                                                && le.getMessage()
                                                        .contains("1 file(s) still locked")
                                                && le.getMessage().contains("locked.txt")),
                "pending writes are summarized on teardown, got: " + events);
    }

    @Test
    void interleavedFrameOnlyDispatchesInlineSharedText() throws Exception {
        FileSyncManager fsm =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        java.lang.reflect.Method dispatch =
                FileSyncManager.class.getDeclaredMethod(
                        "handleInterleavedFrameMessage", SyncProtocol.Message.class);
        dispatch.setAccessible(true);

        dispatch.invoke(fsm, new SyncProtocol.Message(SyncProtocol.CMD_HEARTBEAT, new String[0]));
        dispatch.invoke(
                fsm,
                new SyncProtocol.Message(
                        SyncProtocol.CMD_SHARED_TEXT, new String[] {"base64", "only-two"}));
        assertTrue(events.isEmpty(), "other commands and short frames are ignored");

        dispatch.invoke(
                fsm,
                new SyncProtocol.Message(
                        SyncProtocol.CMD_SHARED_TEXT,
                        new String[] {"9999999999999", "aGVsbG8=", "true"}));
        assertTrue(events.stream().anyMatch(e -> e instanceof SyncEvent.SharedTextReceivedEvent));

        // A malformed timestamp is swallowed without touching the event bus.
        int before = events.size();
        dispatch.invoke(
                fsm,
                new SyncProtocol.Message(
                        SyncProtocol.CMD_SHARED_TEXT, new String[] {"not-a-number", "aGVsbG8="}));
        assertEquals(before, events.size());
    }

    @Test
    void simpleDelegatesPostErrorsAndSkipPendingWrites() {
        FileSyncManager fsm =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);

        fsm.sendDropFiles(List.of());
        waitUntil(
                () ->
                        events.stream()
                                .anyMatch(
                                        e ->
                                                e instanceof SyncEvent.ErrorEvent er
                                                        && er.getMessage()
                                                                .contains("nothing to send")),
                Duration.ofSeconds(2));
        fsm.skipPendingWrites(List.of("not-pending"));
        fsm.initiateSync();
        assertTrue(
                events.stream()
                        .anyMatch(
                                e ->
                                        e instanceof SyncEvent.ErrorEvent er
                                                && er.getMessage().contains("disconnected")),
                "initiateSync without a connection reports an error, got: " + events);
        assertFalse(fsm.isRunning());
    }

    @Test
    void cancelSyncOnIdleManagerClearsLineAndEpochGuardsHold() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));

        fsm.cancelSync();

        assertTrue(serial.getClearCalls() >= 1, "idle cancel drains stale bytes");
        assertFalse(fsm.isTransferBusy());

        // sendCancelNotificationAndClear returns immediately when the port epoch moved on.
        int before = serial.getClearCalls();
        java.lang.reflect.Method send =
                FileSyncManager.class.getDeclaredMethod(
                        "sendCancelNotificationAndClear", long.class);
        send.setAccessible(true);
        send.invoke(fsm, serial.currentEpoch() - 1);
        assertEquals(before, serial.getClearCalls(), "stale epoch must not touch the new session");
    }

    @Test
    void previewSyncGuardsThrowBeforeAnyWireExchange() throws Exception {
        // Receiver: preview is sender-only.
        FileSyncManager receiver =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        receiver.confirmCurrentRoleIfNeeded(false);
        IllegalStateException asReceiver =
                assertThrows(IllegalStateException.class, receiver::previewSync);
        assertTrue(asReceiver.getMessage().contains("receiver"), asReceiver.getMessage());

        // Sender, disconnected.
        FileSyncManager disconnected =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        IllegalStateException offline =
                assertThrows(IllegalStateException.class, disconnected::previewSync);
        assertTrue(offline.getMessage().contains("disconnected"), offline.getMessage());

        // Connected but role not negotiated yet.
        FileSyncManager unnegotiated =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        ((ConnectionService) field(unnegotiated, "connectionService")).handleHeartbeat();
        IllegalStateException noRole =
                assertThrows(IllegalStateException.class, unnegotiated::previewSync);
        assertTrue(noRole.getMessage().contains("role negotiation"), noRole.getMessage());

        // Syncing already in progress.
        FileSyncManager busy =
                new FileSyncManager(new ScriptedSerialPortManager(), new SettingsManager(true));
        busy.confirmCurrentRoleIfNeeded(true);
        ((ConnectionService) field(busy, "connectionService")).handleHeartbeat();
        AtomicBoolean syncing = (AtomicBoolean) field(busy, "syncing");
        syncing.set(true);
        IllegalStateException inProgress =
                assertThrows(IllegalStateException.class, busy::previewSync);
        assertTrue(
                inProgress.getMessage().contains("already in progress"), inProgress.getMessage());
        syncing.set(false);

        // Connected, negotiated, idle, but no sync folder selected.
        IllegalStateException noFolder =
                assertThrows(IllegalStateException.class, busy::previewSync);
        assertTrue(noFolder.getMessage().contains("select a sync folder"), noFolder.getMessage());
    }

    @Test
    void notifyFolderChangeRespectsRoleConnectionAndMapping() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        SettingsManager settings = new SettingsManager(true);
        FileSyncManager fsm = new FileSyncManager(serial, settings);

        // Not connected yet: nothing is sent.
        fsm.notifyFolderChange("C:/sender");
        assertTrue(serial.getWrittenLines().isEmpty());

        serial.open("COM_TEST");
        ((ConnectionService) field(fsm, "connectionService")).handleHeartbeat();
        settings.setRememberedFolderMapping("COM_TEST", "C:/sender", "C:/receiver");
        fsm.notifyFolderChange("C:/sender");
        String encodedReceiver = SyncProtocol.encodePathForProtocol("C:/receiver");
        assertTrue(
                serial.getWrittenLines().stream()
                        .anyMatch(l -> l.contains("FOLDER_CHANGE") && l.contains(encodedReceiver)),
                "mapped folder change should reach the wire, got: " + serial.getWrittenLines());

        int count = serial.getWrittenLines().size();
        fsm.notifyFolderChange("C:/other");
        assertEquals(count, serial.getWrittenLines().size(), "unmapped sender sends nothing");

        // Null port name falls back to the default mapping context.
        ScriptedSerialPortManager unnamedSerial = new ScriptedSerialPortManager();
        SettingsManager unnamedSettings = new SettingsManager(true);
        unnamedSettings.setRememberedFolderMapping("", "C:/def-sender", "C:/def-receiver");
        FileSyncManager unnamedManager = new FileSyncManager(unnamedSerial, unnamedSettings);
        ((ConnectionService) field(unnamedManager, "connectionService")).handleHeartbeat();
        unnamedManager.notifyFolderChange("C:/def-sender");
        assertTrue(
                unnamedSerial.getWrittenLines().stream().anyMatch(l -> l.contains("FOLDER_CHANGE")),
                "null port name uses the default mapping context");

        // Receiver never sends folder change notifications.
        fsm.setIsSender(false);
        int afterReceiver = serial.getWrittenLines().size();
        fsm.notifyFolderChange("C:/sender");
        assertEquals(afterReceiver, serial.getWrittenLines().size());
    }

    @Test
    void folderContextRequestIsAnsweredWithEmptyOrNormalizedFolder() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            serial.feedLine("[[SYNC:FOLDER_CONTEXT_REQ]]");
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("FOLDER_CONTEXT_DATA")),
                    Duration.ofSeconds(5));

            File folder = tempDir.resolve("ctx-folder").toFile();
            folder.mkdirs();
            fsm.setSyncFolder(folder);
            String encoded =
                    SyncProtocol.encodePathForProtocol(
                            SettingsManager.normalizeFolderPath(folder.getAbsolutePath()));
            serial.feedLine("[[SYNC:FOLDER_CONTEXT_REQ]]");
            waitUntil(
                    () -> serial.getWrittenLines().stream().anyMatch(l -> l.contains(encoded)),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void folderChangeFramesAreHonoredOnlyByReceiverAndIdleLink() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        File target = tempDir.resolve("remote-folder").toFile();
        target.mkdirs();
        String encoded =
                SyncProtocol.encodePathForProtocol(
                        SettingsManager.normalizeFolderPath(target.getAbsolutePath()));
        try {
            startConnectedAsSender(fsm, serial);

            serial.feedLine("[[SYNC:FOLDER_CHANGE:" + encoded + "]]");
            Thread.sleep(200);
            assertTrue(
                    events.stream().noneMatch(e -> e instanceof SyncEvent.RemoteFolderChangedEvent),
                    "sender ignores folder changes");
            assertNull(fsm.getSyncFolder());

            serial.feedLine("[[SYNC:DIRECTION_CHANGE:true]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.DirectionEvent de
                                                            && !de.isSender()),
                    Duration.ofSeconds(5));
            assertFalse(fsm.isSender());

            serial.feedLine("[[SYNC:FOLDER_CHANGE:" + encoded + "]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(e -> e instanceof SyncEvent.RemoteFolderChangedEvent),
                    Duration.ofSeconds(5));
            assertEquals(target.getAbsoluteFile(), fsm.getSyncFolder().getAbsoluteFile());

            int before =
                    (int)
                            events.stream()
                                    .filter(e -> e instanceof SyncEvent.RemoteFolderChangedEvent)
                                    .count();
            serial.feedLine(
                    "[[SYNC:FOLDER_CHANGE:"
                            + SyncProtocol.encodePathForProtocol(
                                    tempDir.resolve("does-not-exist").toString())
                            + "]]");
            serial.feedLine("[[SYNC:FOLDER_CHANGE]]");
            Thread.sleep(200);
            assertEquals(
                    before,
                    (int)
                            events.stream()
                                    .filter(e -> e instanceof SyncEvent.RemoteFolderChangedEvent)
                                    .count(),
                    "missing and empty folder parameters are ignored");

            AtomicBoolean syncing = (AtomicBoolean) field(fsm, "syncing");
            syncing.set(true);
            serial.feedLine("[[SYNC:DIRECTION_CHANGE:false]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Ignoring direction"
                                                                                    + " change")),
                    Duration.ofSeconds(5));
            syncing.set(false);
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void versionedDirectionChangeDropsStaleEpochsAndAdoptsNewerOnes() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            // setIsSender(true) starts the local role at epoch 1; the user flip takes epoch 2.
            startConnectedAsSender(fsm, serial);
            assertTrue(fsm.isSender());
            fsm.setIsSender(false);
            assertFalse(fsm.isSender());
            events.clear();

            // A late handshake echo from the superseded epoch 1 says "the peer is receiver",
            // which under the old rule reverted the flip. It must be ignored now.
            serial.feedLine("[[SYNC:DIRECTION_CHANGE:false:1]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Ignoring stale"
                                                                                    + " direction"
                                                                                    + " change")),
                    Duration.ofSeconds(5));
            assertFalse(fsm.isSender(), "stale epoch must not revert the manual switch");
            assertTrue(
                    events.stream().noneMatch(e -> e instanceof SyncEvent.DirectionEvent),
                    "stale frame must not post a direction event");

            // A genuine switch announced at a newer epoch is adopted and becomes the shared
            // version: the peer is now the receiver (remoteSender=false → local sender).
            serial.feedLine("[[SYNC:DIRECTION_CHANGE:false:5]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.DirectionEvent de
                                                            && de.isSender()),
                    Duration.ofSeconds(5));
            assertTrue(fsm.isSender());
            assertEquals(5L, fsm.getRoleEpoch());

            // And the old epoch stays stale even after the newer state was adopted.
            events.clear();
            serial.feedLine("[[SYNC:DIRECTION_CHANGE:true:4]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Ignoring stale"
                                                                                    + " direction"
                                                                                    + " change")),
                    Duration.ofSeconds(5));
            assertTrue(fsm.isSender(), "epoch 4 must not override the adopted epoch 5");
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void malformedAndMiscFramesAreHandledByListener() throws Exception {
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        File folder = tempDir.resolve("frame-folder").toFile();
        folder.mkdirs();
        fsm.setSyncFolder(folder);
        try {
            startConnectedAsSender(fsm, serial);

            serial.feedLine("[[SYNC:RENAME_REJECTED:old.txt:new.txt:target exists]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Remote rejected a rename"
                                                                                    + " (old.txt ->"
                                                                                    + " new.txt):"
                                                                                    + " target"
                                                                                    + " exists")),
                    Duration.ofSeconds(5));

            String legacyEncoded =
                    Base64.getEncoder()
                            .encodeToString("legacy text".getBytes(StandardCharsets.UTF_8));
            serial.feedLine("[[SYNC:SHARED_TEXT:" + legacyEncoded + "]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.SharedTextReceivedEvent
                                                            && "legacy text"
                                                                    .equals(
                                                                            ((SyncEvent
                                                                                                    .SharedTextReceivedEvent)
                                                                                            e)
                                                                                    .getText())),
                    Duration.ofSeconds(5));

            String timestampedEncoded =
                    Base64.getEncoder()
                            .encodeToString("timestamped text".getBytes(StandardCharsets.UTF_8));
            serial.feedLine("[[SYNC:SHARED_TEXT:9999999999999:" + timestampedEncoded + ":true]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.SharedTextReceivedEvent
                                                            && "timestamped text"
                                                                    .equals(
                                                                            ((SyncEvent
                                                                                                    .SharedTextReceivedEvent)
                                                                                            e)
                                                                                    .getText())),
                    Duration.ofSeconds(5));

            serial.feedLine("[[SYNC:SHARED_TEXT_DATA:1:true]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent er
                                                            && er.getMessage()
                                                                    .equals(
                                                                            "Invalid shared text"
                                                                                    + " data"
                                                                                    + " message")),
                    Duration.ofSeconds(5));

            serial.feedLine("[[SYNC:ERROR:remote boom]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent er
                                                            && er.getMessage()
                                                                    .equals(
                                                                            "Remote error: remote boom")),
                    Duration.ofSeconds(5));

            serial.feedLine("[[SYNC:ROLE_NEGOTIATE:abc:def]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent er
                                                            && er.getMessage()
                                                                    .startsWith(
                                                                            "Protocol parse error")),
                    Duration.ofSeconds(5));
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(l -> l.contains("Protocol parse error")),
                    Duration.ofSeconds(5));

            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_REQ:"
                            + SyncProtocol.encodePathForProtocol("../evil.txt")
                            + "]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.ErrorEvent er
                                                            && er.getMessage()
                                                                    .startsWith(
                                                                            "Invalid path in"
                                                                                    + " content"
                                                                                    + " request")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void incomingFileContentRequestForOversizedFileIsRefused() throws Exception {
        File folder = tempDir.resolve("big-folder").toFile();
        folder.mkdirs();
        File big = new File(folder, "big.bin");
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(big, "rw")) {
            raf.setLength(50L * 1024 * 1024 + 1);
        }
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            fsm.startListening("TEST");
            serial.feedLine("[[SYNC:HEARTBEAT]]");
            waitUntil(fsm::isConnectionAlive, Duration.ofSeconds(5));

            serial.feedLine(
                    "[[SYNC:FILE_CONTENT_REQ:"
                            + SyncProtocol.encodePathForProtocol("big.bin")
                            + "]]");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "File too large for"
                                                                                    + " content request:"
                                                                                    + " big.bin")),
                    Duration.ofSeconds(5));
            waitUntil(
                    () ->
                            serial.getWrittenLines().stream()
                                    .anyMatch(
                                            l -> l.contains("File too large for content request")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    @Test
    void fetchRemoteFileContent_malformedCompressedPayloadReportsFailure() throws Exception {
        File folder = tempDir.resolve("bad-gzip").toFile();
        folder.mkdirs();
        ScriptedSerialPortManager serial = new ScriptedSerialPortManager();
        FileSyncManager fsm = new FileSyncManager(serial, new SettingsManager(true));
        fsm.setSyncFolder(folder);
        List<SyncEvent> events = new CopyOnWriteArrayList<>();
        fsm.getEventBus().register(events::add);
        try {
            startConnectedAsSender(fsm, serial);
            String encodedPath = SyncProtocol.encodePathForProtocol("remote.txt");
            String bad =
                    Base64.getEncoder()
                            .encodeToString("not gzip data".getBytes(StandardCharsets.UTF_8));
            Thread feeder =
                    new Thread(
                            () -> {
                                waitUntil(
                                        () ->
                                                serial.getWrittenLines().stream()
                                                        .anyMatch(
                                                                l ->
                                                                        l.contains(
                                                                                "FILE_CONTENT_REQ")),
                                        Duration.ofSeconds(5));
                                serial.feedLine(
                                        "[[SYNC:FILE_CONTENT_DATA:"
                                                + encodedPath
                                                + ":"
                                                + bad
                                                + ":true]]");
                            });
            feeder.start();

            byte[] result = fsm.fetchRemoteFileContent("remote.txt");
            feeder.join(5_000);

            assertNull(result, "a corrupt compressed payload yields null, not content");
            waitUntil(
                    () ->
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e instanceof SyncEvent.LogEvent le
                                                            && le.getMessage()
                                                                    .contains(
                                                                            "Failed to decompress file"
                                                                                    + " content for"
                                                                                    + " remote.txt")),
                    Duration.ofSeconds(5));
        } finally {
            stopQuietly(fsm);
        }
    }

    private static Object field(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void stopQuietly(FileSyncManager fsm) {
        try {
            fsm.disconnect(false);
        } catch (RuntimeException ignored) {
            // Best-effort teardown for test cleanup.
        }
    }
}
