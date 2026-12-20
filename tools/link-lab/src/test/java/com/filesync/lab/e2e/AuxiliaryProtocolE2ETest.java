package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.peer.RemotePeer;
import com.filesync.lab.port.DuplexLink;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.TimeSyncMarker;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Auxiliary-protocol regressions over the two-ended emulated link: the TIME-SYNC marker request
 * that precedes a remote-log fetch, and path-traversal frames injected straight at the receiver's
 * protocol layer (FILE_DATA / FILE_DELETE / FILE_RENAME / DROP_FILE) which must be rejected or
 * sanitized without writing, moving or deleting anything outside the intended directory.
 */
class AuxiliaryProtocolE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;

    private Trace trace;
    private File root;
    private RemotePeer app;
    private RemotePeer peer;
    private WireModel model;
    private DuplexLink link;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-aux-protocol").toFile();
        model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        app = RemotePeer.attach(trace, model, new File(root, "app"), link.sideA(), false);
        peer = RemotePeer.attach(trace, model, new File(root, "peer"), link.sideB(), false);
        await(
                "connection alive and role negotiated on both sides",
                () ->
                        app.isConnected()
                                && peer.isConnected()
                                && app.isRoleNegotiated()
                                && peer.isRoleNegotiated(),
                AWAIT_MS);
    }

    @AfterEach
    void tearDown() {
        closeQuietly(peer);
        closeQuietly(app);
        closeQuietly(link);
        deleteRecursively(root);
    }

    /**
     * The sender's fetchRemoteLogText must ask the receiver to log a TIME-SYNC marker first; the
     * marker must be in the receiver's log (and thus in the log snapshot sent back) with a
     * parseable epoch close to the current clock, and the session must remain healthy.
     */
    @Test
    @Timeout(120)
    void remoteLogFetchRequestsTimeSyncMarkerOverTheWire() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        long beforeEpoch = System.currentTimeMillis();
        int markersBefore = countMarkers(receiver.logLines());

        String remoteLog = sender.fetchAppLog();
        assertNotNull(remoteLog, "remote log fetch must succeed");
        assertEquals(
                markersBefore + 1,
                countMarkers(receiver.logLines()),
                "the receiver must log exactly one requested TIME-SYNC marker, log was: "
                        + receiver.logLines());
        List<String> markers =
                receiver.logLines().stream()
                        .filter(line -> line.startsWith(TimeSyncMarker.PREFIX))
                        .toList();
        assertFalse(markers.isEmpty(), "receiver log must contain a TIME-SYNC marker");
        String markerLine = markers.get(markers.size() - 1);
        assertTrue(
                remoteLog.contains(markerLine),
                "the marker must be written before the log snapshot is returned; marker="
                        + markerLine
                        + " log="
                        + remoteLog);
        Long epoch = TimeSyncMarker.parseEpochMs(markerLine);
        assertNotNull(epoch, "the marker must carry a parseable epoch: " + markerLine);
        assertTrue(
                epoch >= beforeEpoch - 1_000 && epoch <= System.currentTimeMillis() + 5_000,
                "the marker epoch must be the receiver's current clock: " + epoch);
        assertTrue(sender.isConnected() && receiver.isConnected(), "the fetch must keep the link");
    }

    /**
     * FILE_DATA frames carrying a traversal or absolute path are rejected before the ACK (so no
     * XMODEM payload is requested) and write nothing outside the receiver's sync folder; the
     * rejection is non-fatal for the session.
     */
    @Test
    @Timeout(120)
    void traversalFileDataFramesAreRejectedAndWriteNothingOutside() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        File outside = new File(root, "outside");
        assertTrue(outside.mkdirs(), "must create outside dir");
        String token = Long.toHexString(System.nanoTime());
        File relativeVictim = new File(outside, "data-relative-" + token + ".txt");
        File absoluteVictim = new File(outside, "data-absolute-" + token + ".txt");
        byte[] original = "outside data must survive\n".getBytes(StandardCharsets.UTF_8);
        Files.write(relativeVictim.toPath(), original);
        Files.write(absoluteVictim.toPath(), original);

        String relativePath = "../outside/" + relativeVictim.getName();
        receiver.injectTowardPeer(frame("FILE_DATA", relativePath, "5", "false", "0", ""));
        await(
                "receiver rejects traversal FILE_DATA",
                () ->
                        receiver.logLines().stream()
                                .anyMatch(
                                        line ->
                                                line.contains("Invalid path rejected")
                                                        && line.contains(relativePath)),
                AWAIT_MS);
        assertArrayEquals(
                original,
                Files.readAllBytes(relativeVictim.toPath()),
                "a traversal FILE_DATA must not write outside the sync folder");

        String absolutePath = absoluteVictim.getAbsolutePath();
        receiver.injectTowardPeer(frame("FILE_DATA", absolutePath, "5", "false", "0", ""));
        await(
                "receiver rejects absolute FILE_DATA",
                () -> countLinesContaining(receiver.logLines(), "Invalid path rejected") >= 2,
                AWAIT_MS);
        assertArrayEquals(
                original,
                Files.readAllBytes(absoluteVictim.toPath()),
                "an absolute FILE_DATA path must not write outside the sync folder");
        assertTrue(
                sender.isConnected() && receiver.isConnected(),
                "rejected FILE_DATA frames must keep the session alive");
    }

    /**
     * FILE_DELETE frames with a traversal or absolute path are rejected before touching the target
     * outside the workspace; the rejection is reported as a non-fatal error and the session stays
     * alive, so a second bad frame is still rejected on the same link.
     */
    @Test
    @Timeout(120)
    void traversalFileDeleteFramesAreNonFatalAndDeleteNothingOutside() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        File outside = new File(root, "outside");
        assertTrue(outside.mkdirs(), "must create outside dir");
        String token = Long.toHexString(System.nanoTime());
        File victim = new File(outside, "delete-victim-" + token + ".txt");
        File absoluteVictim = new File(outside, "delete-absolute-" + token + ".txt");
        byte[] original = "delete victim\n".getBytes(StandardCharsets.UTF_8);
        Files.write(victim.toPath(), original);
        Files.write(absoluteVictim.toPath(), original);
        byte[] insideContent = "inside file must stay\n".getBytes(StandardCharsets.UTF_8);
        writeFile(receiver.workspace(), "inside-keep.txt", insideContent);

        String relativePath = "../outside/" + victim.getName();
        receiver.injectTowardPeer(frame("FILE_DELETE", relativePath));
        await(
                "receiver rejects traversal FILE_DELETE",
                () ->
                        receiver.logLines().stream()
                                .anyMatch(
                                        line ->
                                                line.contains("Invalid path")
                                                        && line.contains(victim.getName())),
                AWAIT_MS);
        assertTrue(victim.isFile(), "a traversal FILE_DELETE must not delete outside the folder");
        assertArrayEquals(original, Files.readAllBytes(victim.toPath()));
        assertTrue(
                new File(receiver.workspace(), "inside-keep.txt").isFile(),
                "an unrelated file inside the sync folder must stay");
        assertTrue(
                sender.isConnected() && receiver.isConnected(),
                "rejecting a traversal FILE_DELETE must keep the session alive");
        assertTrue(
                receiver.logLines().stream()
                        .noneMatch(line -> line.contains("Communication error")),
                "a bad delete path must not surface as a link communication error");

        String absolutePath = absoluteVictim.getAbsolutePath();
        receiver.injectTowardPeer(frame("FILE_DELETE", absolutePath));
        await(
                "receiver rejects absolute FILE_DELETE",
                () -> countLinesContaining(receiver.logLines(), "Invalid path") >= 2,
                AWAIT_MS);
        assertTrue(absoluteVictim.isFile(), "an absolute FILE_DELETE must not delete outside");
        assertArrayEquals(original, Files.readAllBytes(absoluteVictim.toPath()));
        assertTrue(
                sender.isConnected() && receiver.isConnected(),
                "multiple rejected delete frames must not tear down the link");
    }

    /**
     * FILE_RENAME rejects both a traversal target (which would move an inside file out) and a
     * traversal source (which would move an outside file in); both answers are the normal
     * RENAME_REJECTED reply and leave every file in place on both sides of the boundary.
     */
    @Test
    @Timeout(120)
    void traversalFileRenameFramesAreRejectedAndMoveNothing() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        File outside = new File(root, "outside");
        assertTrue(outside.mkdirs(), "must create outside dir");
        String token = Long.toHexString(System.nanoTime());
        File outsideVictim = new File(outside, "rename-victim-" + token + ".txt");
        byte[] victimContent = "outside rename victim\n".getBytes(StandardCharsets.UTF_8);
        Files.write(outsideVictim.toPath(), victimContent);

        String insideName = "rename-source-" + token + ".txt";
        byte[] insideContent = "inside rename source\n".getBytes(StandardCharsets.UTF_8);
        writeFile(receiver.workspace(), insideName, insideContent);

        int rejectionsBefore = countLinesContaining(sender.logLines(), "Remote rejected a rename");
        String escapedName = "escaped-rename-" + token + ".txt";
        receiver.injectTowardPeer(
                frame(
                        "FILE_RENAME",
                        insideName,
                        "../outside/" + escapedName,
                        String.valueOf(insideContent.length),
                        "0",
                        ""));
        await(
                "sender logs the first rename rejection",
                () ->
                        countLinesContaining(sender.logLines(), "Remote rejected a rename")
                                >= rejectionsBefore + 1,
                AWAIT_MS);
        assertFalse(
                new File(outside, escapedName).exists(),
                "a traversal rename target must not create a file outside the sync folder");
        assertTrue(new File(receiver.workspace(), insideName).isFile(), "inside source must stay");
        assertArrayEquals(
                insideContent,
                Files.readAllBytes(new File(receiver.workspace(), insideName).toPath()));

        String escapedSource = "../outside/" + outsideVictim.getName();
        String targetName = "stolen-" + token + ".txt";
        receiver.injectTowardPeer(
                frame(
                        "FILE_RENAME",
                        escapedSource,
                        targetName,
                        String.valueOf(victimContent.length),
                        "0",
                        ""));
        await(
                "sender logs the second rename rejection",
                () ->
                        countLinesContaining(sender.logLines(), "Remote rejected a rename")
                                >= rejectionsBefore + 2,
                AWAIT_MS);
        assertTrue(outsideVictim.isFile(), "a traversal rename source must not move outside file");
        assertArrayEquals(victimContent, Files.readAllBytes(outsideVictim.toPath()));
        assertFalse(
                new File(receiver.workspace(), targetName).exists(),
                "nothing may be moved into the workspace from outside");
        assertTrue(
                sender.isConnected() && receiver.isConnected(),
                "rename rejections must keep the session alive");
    }

    /**
     * DROP_FILE declared names carrying traversal or an absolute path are sanitized by the receiver
     * to their basename, so a successful drop lands inside Downloads only and never at the declared
     * outside location.
     */
    @Test
    @Timeout(120)
    void traversalDropFileDeclaredNamesAreSanitizedInsideDownloads() throws Exception {
        RemotePeer sender = sender();
        RemotePeer receiver = receiver();
        File outside = new File(root, "outside");
        assertTrue(outside.mkdirs(), "must create outside dir");
        String token = Long.toHexString(System.nanoTime());

        String relativeBase = "drop-relative-" + token + ".bin";
        File relativeEscape = new File(outside, relativeBase);
        byte[] firstPayload = randomBytes(2_000, 31);
        int beforeFirst = receiver.receivedFiles().size();
        sendDeclaredDropFile(sender, "../outside/" + relativeBase, firstPayload);
        await(
                "sanitized relative drop arrives",
                () -> receiver.receivedFiles().size() > beforeFirst,
                AWAIT_MS);
        File firstSaved = new File(receiver.receivedFiles().get(beforeFirst));
        try {
            assertTrue(firstSaved.isFile(), "the drop must save a real file: " + firstSaved);
            assertEquals(
                    relativeBase,
                    firstSaved.getName(),
                    "the receiver must strip the traversal prefix from the drop name");
            assertArrayEquals(firstPayload, Files.readAllBytes(firstSaved.toPath()));
            assertFalse(
                    relativeEscape.exists(),
                    "the declared traversal target must never be written outside Downloads");
        } finally {
            Files.deleteIfExists(firstSaved.toPath());
        }
        await(
                "both ends transfer-idle after the first drop",
                () -> !sender.manager().isTransferBusy() && !receiver.manager().isTransferBusy(),
                15_000);

        String absoluteBase = "drop-absolute-" + token + ".bin";
        File absoluteEscape = new File(outside, absoluteBase);
        byte[] secondPayload = randomBytes(1_500, 32);
        int beforeSecond = receiver.receivedFiles().size();
        sendDeclaredDropFile(sender, absoluteEscape.getAbsolutePath(), secondPayload);
        await(
                "sanitized absolute drop arrives",
                () -> receiver.receivedFiles().size() > beforeSecond,
                AWAIT_MS);
        File secondSaved = new File(receiver.receivedFiles().get(beforeSecond));
        try {
            assertTrue(secondSaved.isFile(), "the second drop must save a real file");
            assertEquals(
                    absoluteBase,
                    secondSaved.getName(),
                    "the receiver must strip the absolute path prefix from the drop name");
            assertArrayEquals(secondPayload, Files.readAllBytes(secondSaved.toPath()));
            assertFalse(
                    absoluteEscape.exists(),
                    "the declared absolute target must never be written outside Downloads");
        } finally {
            Files.deleteIfExists(secondSaved.toPath());
        }
    }

    /**
     * Sends a DROP_FILE command with the declared name exactly as supplied (the sender-side
     * sanitizer is skipped) over the production protocol, including its XMODEM payload, so the
     * receiver's own sanitizer and containment are what the test exercises.
     */
    private static void sendDeclaredDropFile(RemotePeer sender, String declaredName, byte[] payload)
            throws Exception {
        try {
            Field protocolField = FileSyncManager.class.getDeclaredField("protocol");
            protocolField.setAccessible(true);
            SyncProtocol protocol = (SyncProtocol) protocolField.get(sender.manager());
            Method beginXmodemSession = SyncProtocol.class.getDeclaredMethod("beginXmodemSession");
            beginXmodemSession.setAccessible(true);
            Method endXmodemSession = SyncProtocol.class.getDeclaredMethod("endXmodemSession");
            endXmodemSession.setAccessible(true);
            Method sendXmodemPayload =
                    SyncProtocol.class.getDeclaredMethod(
                            "sendXmodemPayload", byte[].class, String.class, String.class);
            sendXmodemPayload.setAccessible(true);

            // Keep the sender's listener paused across the command -> ACK -> XMODEM handoff:
            // waitForCommand clears its awaiting flag as it returns, leaving a tiny window where
            // the listener could read the receiver's handshake byte as a stray command line.
            beginXmodemSession.invoke(protocol);
            try {
                protocol.sendCommand(
                        SyncProtocol.CMD_DROP_FILE,
                        declaredName,
                        String.valueOf(payload.length),
                        "false",
                        "false");
                protocol.waitForCommand(SyncProtocol.CMD_ACK);
                sendXmodemPayload.invoke(
                        protocol,
                        payload,
                        "Dropped file transfer cancelled by receiver",
                        "Failed to send dropped file");
            } finally {
                endXmodemSession.invoke(protocol);
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new AssertionError("XMODEM drop send failed", cause);
        }
    }

    private static String frame(String command, String... params) {
        StringBuilder sb = new StringBuilder("[[SYNC:").append(command);
        for (String param : params) {
            sb.append(':').append(escapeParam(param));
        }
        return sb.append("]]").toString();
    }

    private static String escapeParam(String param) {
        return param.replace("\\", "\\\\")
                .replace(":", "\\:")
                .replace("\n", " ")
                .replace("]]", "\\]]");
    }

    private static int countMarkers(List<String> lines) {
        return countLinesContaining(lines, TimeSyncMarker.PREFIX);
    }

    private static int countLinesContaining(List<String> lines, String needle) {
        int count = 0;
        for (String line : lines) {
            if (line.contains(needle)) {
                count++;
            }
        }
        return count;
    }

    private byte[] randomBytes(int length, long seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private RemotePeer sender() {
        return app.isSender() ? app : peer;
    }

    private RemotePeer receiver() {
        return app.isSender() ? peer : app;
    }

    private void await(String what, BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(25);
        }
        throw new AssertionError("timed out after " + timeoutMs + "ms waiting for: " + what);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void writeFile(File dir, String relativePath, byte[] data) throws IOException {
        File target = new File(dir, relativePath);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs(), "must create " + parent);
        }
        Files.write(target.toPath(), data);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Teardown must not mask a test failure.
        }
    }

    private static void deleteRecursively(File dir) {
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
