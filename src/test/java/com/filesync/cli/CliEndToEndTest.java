package com.filesync.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.plugin.LinkEndpoint;
import com.filesync.plugin.LinkPlugin;
import com.filesync.plugin.LinkPluginRegistry;
import com.filesync.protocol.SyncProtocol;
import com.filesync.serial.RoutingPortManager;
import com.filesync.serial.SerialPortManager;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.TestCacheOverride;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end CLI runs over an in-memory null-modem: both sides drive the full stack (heartbeat,
 * role settle, manifest round-trip, XMODEM transfer) exactly like two processes on a real cable.
 */
class CliEndToEndTest {

    private static final long RUN_TIMEOUT_SECONDS = 120;

    @TempDir Path tempDir;

    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        TestCacheOverride.set(tempDir.resolve("cache").toFile());
        pool =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "cli-e2e");
                            t.setDaemon(true);
                            return t;
                        });
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        TestCacheOverride.clear();
    }

    @Test
    void sendReceiveRoundTripExitsZero() throws Exception {
        Path senderFolder = tempDir.resolve("sender");
        Path receiverFolder = tempDir.resolve("receiver");
        Files.createDirectories(senderFolder.resolve("sub"));
        Files.createDirectories(receiverFolder);
        byte[] nested = new byte[8192];
        new Random(42).nextBytes(nested);
        Files.write(senderFolder.resolve("hello.txt"), "Hello from the CLI sender".getBytes(UTF_8));
        Files.write(senderFolder.resolve("sub").resolve("nested.bin"), nested);

        Wire wire = cross();
        Future<Integer> receiver = submit("receive", receiverFolder, wire.receiverPort);
        Future<Integer> sender = submit("send", senderFolder, wire.senderPort);

        assertEquals(CliMain.EXIT_SUCCESS, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, receiver.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertArrayEquals(
                "Hello from the CLI sender".getBytes(UTF_8),
                Files.readAllBytes(receiverFolder.resolve("hello.txt")));
        assertArrayEquals(
                nested, Files.readAllBytes(receiverFolder.resolve("sub").resolve("nested.bin")));
    }

    @Test
    void previewPrintsPlanAndTransfersNothing() throws Exception {
        Path senderFolder = tempDir.resolve("sender");
        Path receiverFolder = tempDir.resolve("receiver");
        Files.createDirectories(senderFolder);
        Files.createDirectories(receiverFolder);
        Files.write(senderFolder.resolve("hello.txt"), "preview me".getBytes(UTF_8));

        Wire wire = cross();
        Future<Integer> receiver = submit("receive", receiverFolder, wire.receiverPort);
        Future<Integer> sender = submit("preview", senderFolder, wire.senderPort);

        assertEquals(CliMain.EXIT_SUCCESS, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // The receiver waits for a session that never starts; when the preview side hangs up the
        // link drops, which a one-shot receive reports as a failure.
        assertEquals(CliMain.EXIT_FAILURE, receiver.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(Files.exists(receiverFolder.resolve("hello.txt")));
    }

    @Test
    void lockedReceiverFileExitsPartial() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-partial"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-partial"));
        byte[] oldLocked = "locked old content".getBytes(UTF_8);
        byte[] newLocked = "updated content that cannot overwrite".getBytes(UTF_8);
        byte[] okContent = "normal file content".getBytes(UTF_8);

        Files.write(senderFolder.resolve("locked.txt"), newLocked);
        Files.write(senderFolder.resolve("ok.txt"), okContent);
        Path receiverLocked = receiverFolder.resolve("locked.txt");
        Files.write(receiverLocked, oldLocked);
        File lockedFile = receiverLocked.toFile();
        assertTrue(lockedFile.setWritable(false), "test requires read-only target file");

        Wire wire = cross();
        FileSyncManager peerSender =
                new FileSyncManager(wire.senderPort, new SettingsManager(true));
        peerSender.setSyncFolder(senderFolder.toFile());
        wire.senderPort.open("PIPE");
        peerSender.startListening("PIPE");
        peerSender.setIsSender(true);
        peerSender.notifyDirectionChange();

        try {
            Future<Integer> receiver = submit("receive", receiverFolder, wire.receiverPort);

            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && (!peerSender.isConnectionAlive() || !peerSender.isRoleNegotiated())) {
                Thread.sleep(50);
            }
            assertTrue(peerSender.isConnectionAlive() && peerSender.isRoleNegotiated());
            // Allow CliSession's 500ms waitForConnection poll to return and enter runReceive().
            Thread.sleep(700);

            peerSender.initiateSync(peerSender.previewSync());
            long syncDeadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < syncDeadline && peerSender.isSyncing()) {
                Thread.sleep(25);
            }
            peerSender.disconnect(true);

            assertEquals(CliMain.EXIT_PARTIAL, receiver.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertArrayEquals(okContent, Files.readAllBytes(receiverFolder.resolve("ok.txt")));
            assertArrayEquals(oldLocked, Files.readAllBytes(receiverLocked));
        } finally {
            peerSender.stopListening();
            lockedFile.setWritable(true);
        }
    }

    @Test
    void peerCancelExitsCancelled() throws Exception {
        Path cliFolder = Files.createDirectories(tempDir.resolve("cli-cancel-receiver"));
        Path peerFolder = Files.createDirectories(tempDir.resolve("peer-cancel-sender"));

        Wire wire = cross();
        FileSyncManager peer = new FileSyncManager(wire.senderPort, new SettingsManager(true));
        peer.setSyncFolder(peerFolder.toFile());
        wire.senderPort.open("PIPE");
        peer.startListening("PIPE");
        peer.setIsSender(true);
        peer.notifyDirectionChange();

        try {
            Future<Integer> cliResult = submit("receive", cliFolder, wire.receiverPort);

            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && (!peer.isConnectionAlive() || !peer.isRoleNegotiated())) {
                Thread.sleep(50);
            }
            assertTrue(peer.isConnectionAlive() && peer.isRoleNegotiated());

            // Send CMD_CANCEL once the CLI session has settled into runReceive().
            SyncProtocol peerProtocol = new SyncProtocol(wire.senderPort);
            long settleDeadline = System.currentTimeMillis() + 10_000;
            Integer exitCode = null;
            while (exitCode == null && System.currentTimeMillis() < settleDeadline) {
                peerProtocol.sendCancelCommand();
                try {
                    exitCode = cliResult.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Retry until the cancel arrives after CliSession starts waiting.
                }
            }
            assertNotNull(exitCode, "CLI receive did not settle on peer cancel");
            assertEquals(CliMain.EXIT_CANCELLED, exitCode);
        } finally {
            peer.disconnect(true);
        }
    }

    @Test
    void connectTimeoutExitsFailure() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-timeout"));
        Wire wire = cross();
        Future<Integer> sender =
                submitWithArgs(
                        new String[] {
                            "send",
                            "--port",
                            "PIPE",
                            "--folder",
                            senderFolder.toString(),
                            "--wait",
                            "1"
                        },
                        wire.senderPort);

        assertEquals(CliMain.EXIT_FAILURE, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void midTransferLinkDropExitsFailure() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-drop"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-drop"));
        byte[] payload = new byte[256 * 1024];
        new Random(7).nextBytes(payload);
        Files.write(senderFolder.resolve("big.bin"), payload);

        Wire wire = cross();
        FileSyncManager peerReceiver =
                new FileSyncManager(wire.receiverPort, new SettingsManager(true));
        peerReceiver.setSyncFolder(receiverFolder.toFile());
        wire.receiverPort.open("PIPE");
        peerReceiver.startListening("PIPE");
        peerReceiver.setIsSender(false);
        peerReceiver.notifyDirectionChange();

        try {
            Future<Integer> sender = submit("send", senderFolder, wire.senderPort);

            // Wait until the transfer has actually begun, then sever the wire.
            long deadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deadline && !peerReceiver.isSyncing()) {
                Thread.sleep(10);
            }
            assertTrue(peerReceiver.isSyncing(), "receiver never entered active sync");
            wire.senderPort.close();
            wire.receiverPort.close();

            assertEquals(CliMain.EXIT_FAILURE, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            peerReceiver.stopListening();
        }
    }

    @Test
    void strictFlagControlsReceiverExtraFileDeletion() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-strict"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-strict"));
        Files.write(senderFolder.resolve("keep.txt"), "keep".getBytes(UTF_8));
        Files.write(receiverFolder.resolve("extra.txt"), "receiver extra".getBytes(UTF_8));

        // 1. --no-strict preserves receiver-side extras.
        Wire wire1 = cross();
        Future<Integer> rx1 = submit("receive", receiverFolder, wire1.receiverPort);
        Future<Integer> tx1 = submit("send", senderFolder, wire1.senderPort, "--no-strict");
        assertEquals(CliMain.EXIT_SUCCESS, tx1.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, rx1.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(
                Files.exists(receiverFolder.resolve("extra.txt")),
                "--no-strict must keep receiver-side extra file");

        // 2. --strict mirrors deletions and removes receiver-side extras.
        Wire wire2 = cross();
        Future<Integer> rx2 = submit("receive", receiverFolder, wire2.receiverPort);
        Future<Integer> tx2 = submit("send", senderFolder, wire2.senderPort, "--strict");
        assertEquals(CliMain.EXIT_SUCCESS, tx2.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, rx2.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(
                Files.exists(receiverFolder.resolve("extra.txt")),
                "--strict must delete receiver-side extra file");
    }

    @Test
    void gitignoreFlagExcludesIgnoredFilesAndDeletesRemovedManagedFiles() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-gitignore"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-gitignore"));
        Files.write(senderFolder.resolve(".gitignore"), "*.ignored\n".getBytes(UTF_8));
        Files.write(senderFolder.resolve("kept.txt"), "managed content".getBytes(UTF_8));
        Files.write(senderFolder.resolve("local.ignored"), "do not transfer".getBytes(UTF_8));
        Files.write(receiverFolder.resolve("stale-managed.txt"), "gone locally".getBytes(UTF_8));
        Files.write(receiverFolder.resolve("remote.ignored"), "stay ignored".getBytes(UTF_8));

        Wire wire = cross();
        Future<Integer> receiver = submit("receive", receiverFolder, wire.receiverPort);
        Future<Integer> sender =
                submit("send", senderFolder, wire.senderPort, "--gitignore", "--no-strict");

        assertEquals(CliMain.EXIT_SUCCESS, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, receiver.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertArrayEquals(
                "managed content".getBytes(UTF_8),
                Files.readAllBytes(receiverFolder.resolve("kept.txt")));
        assertFalse(
                Files.exists(receiverFolder.resolve("local.ignored")),
                "--gitignore must not transfer ignored files");
        assertFalse(
                Files.exists(receiverFolder.resolve("stale-managed.txt")),
                "--gitignore must delete managed files that are gone locally");
        assertTrue(
                Files.exists(receiverFolder.resolve("remote.ignored")),
                "--gitignore must preserve ignored files on receiver");
    }

    @Test
    void fastFlagSkipsBinaryHashingWhileNoFastDetectsContentChange() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-fast"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-fast"));

        byte[] senderBin = new byte[256];
        byte[] receiverBin = new byte[256];
        new Random(101).nextBytes(senderBin);
        new Random(202).nextBytes(receiverBin);

        Path senderFile = senderFolder.resolve("same-meta.bin");
        Path receiverFile = receiverFolder.resolve("same-meta.bin");
        Files.write(senderFile, senderBin);
        Files.write(receiverFile, receiverBin);
        long sharedTimestamp = 1_700_000_000_000L;
        assertTrue(senderFile.toFile().setLastModified(sharedTimestamp));
        assertTrue(receiverFile.toFile().setLastModified(sharedTimestamp));

        // Include a small marker file so the --fast run executes a full sync session and both
        // ends exit 0 while skipping the binary whose size + mtime match.
        byte[] marker = "fast-pass-marker".getBytes(UTF_8);
        Files.write(senderFolder.resolve("marker.txt"), marker);

        // 1. --fast skips hashing binaries; identical size + mtime means no transfer.
        Wire wire1 = cross();
        Future<Integer> rx1 = submit("receive", receiverFolder, wire1.receiverPort);
        Future<Integer> tx1 = submit("send", senderFolder, wire1.senderPort, "--fast");
        assertEquals(CliMain.EXIT_SUCCESS, tx1.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, rx1.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertArrayEquals(marker, Files.readAllBytes(receiverFolder.resolve("marker.txt")));
        assertArrayEquals(
                receiverBin,
                Files.readAllBytes(receiverFile),
                "--fast must skip binary with matching size and mtime");

        // 2. --no-fast hashes binaries and transfers the differing content.
        Wire wire2 = cross();
        Future<Integer> rx2 = submit("receive", receiverFolder, wire2.receiverPort);
        Future<Integer> tx2 = submit("send", senderFolder, wire2.senderPort, "--no-fast");
        assertEquals(CliMain.EXIT_SUCCESS, tx2.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, rx2.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertArrayEquals(
                senderBin,
                Files.readAllBytes(receiverFile),
                "--no-fast must hash binaries and overwrite differing receiver bytes");
    }

    @Test
    void pluginEndpointViaRoutingPortManagerCompletesCliRoundTrip() throws Exception {
        Path senderFolder = Files.createDirectories(tempDir.resolve("sender-plugin"));
        Path receiverFolder = Files.createDirectories(tempDir.resolve("receiver-plugin"));
        byte[] data = "cli plugin routing payload".getBytes(UTF_8);
        Files.write(senderFolder.resolve("routed.txt"), data);

        Wire wire = cross();
        String senderEndpoint = "mocklink:sender";
        String receiverEndpoint = "mocklink:receiver";
        LinkPlugin plugin =
                new LinkPlugin() {
                    @Override
                    public String name() {
                        return "mocklink";
                    }

                    @Override
                    public List<LinkEndpoint> discoverEndpoints() {
                        return List.of(
                                LinkEndpoint.of(senderEndpoint, "Mock Sender"),
                                LinkEndpoint.of(receiverEndpoint, "Mock Receiver"));
                    }

                    @Override
                    public Set<String> hiddenSystemPorts() {
                        return Set.of();
                    }

                    @Override
                    public boolean owns(String endpointId) {
                        return senderEndpoint.equals(endpointId)
                                || receiverEndpoint.equals(endpointId);
                    }

                    @Override
                    public SerialPortManager createPortManager(String endpointId) {
                        if (senderEndpoint.equals(endpointId)) {
                            return wire.senderPort;
                        }
                        if (receiverEndpoint.equals(endpointId)) {
                            return wire.receiverPort;
                        }
                        throw new IllegalArgumentException("Unknown endpoint: " + endpointId);
                    }
                };

        LinkPluginRegistry registry = new LinkPluginRegistry(List.of(plugin));
        SettingsManager rxSettings = new SettingsManager(true);
        SettingsManager txSettings = new SettingsManager(true);
        String[] rxArgs = {
            "receive",
            "--port",
            receiverEndpoint,
            "--folder",
            receiverFolder.toString(),
            "--wait",
            "30"
        };
        String[] txArgs = {
            "send", "--port", senderEndpoint, "--folder", senderFolder.toString(), "--wait", "30"
        };

        SerialPortManager rxRouting =
                CliMain.pluginRoutingPort(CliSpec.parse(rxArgs, rxSettings), registry);
        SerialPortManager txRouting =
                CliMain.pluginRoutingPort(CliSpec.parse(txArgs, txSettings), registry);
        assertInstanceOf(RoutingPortManager.class, rxRouting);
        assertInstanceOf(RoutingPortManager.class, txRouting);

        Future<Integer> receiver = pool.submit(() -> CliMain.run(rxArgs, rxSettings, rxRouting));
        Future<Integer> sender = pool.submit(() -> CliMain.run(txArgs, txSettings, txRouting));

        assertEquals(CliMain.EXIT_SUCCESS, sender.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(CliMain.EXIT_SUCCESS, receiver.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertArrayEquals(data, Files.readAllBytes(receiverFolder.resolve("routed.txt")));
        assertFalse(txRouting.isOpen(), "sender RoutingPortManager must close on CLI teardown");
        assertFalse(rxRouting.isOpen(), "receiver RoutingPortManager must close on CLI teardown");
    }

    /** The crossed conduit pair plus both port managers, built once per scenario. */
    private static final class Wire {
        final PipeSerialPortManager senderPort;
        final PipeSerialPortManager receiverPort;

        Wire(PipeSerialPortManager senderPort, PipeSerialPortManager receiverPort) {
            this.senderPort = senderPort;
            this.receiverPort = receiverPort;
        }
    }

    private static Wire cross() {
        Conduit senderToReceiver = new Conduit();
        Conduit receiverToSender = new Conduit();
        return new Wire(
                new PipeSerialPortManager(receiverToSender, senderToReceiver),
                new PipeSerialPortManager(senderToReceiver, receiverToSender));
    }

    private Future<Integer> submit(
            String mode, Path folder, PipeSerialPortManager port, String... extraArgs) {
        return submitWithArgs(args(mode, folder, extraArgs), port);
    }

    private Future<Integer> submitWithArgs(String[] cmdArgs, SerialPortManager port) {
        return pool.submit(() -> CliMain.run(cmdArgs, new SettingsManager(true), port));
    }

    private static String[] args(String mode, Path folder, String... extraArgs) {
        List<String> list =
                new ArrayList<>(
                        Arrays.asList(
                                mode,
                                "--port",
                                "PIPE",
                                "--folder",
                                folder.toString(),
                                "--wait",
                                "30"));
        list.addAll(Arrays.asList(extraArgs));
        return list.toArray(new String[0]);
    }
}
