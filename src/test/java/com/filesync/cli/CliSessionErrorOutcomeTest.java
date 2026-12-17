package com.filesync.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.filesync.config.SettingsManager;
import com.filesync.protocol.SyncProtocol;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.TestCacheOverride;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Verifies that a {@code SyncEvent.ErrorEvent} arriving on a live link settles {@link
 * SessionOutcome} instead of hanging forever under the default {@code --timeout 0}.
 */
class CliSessionErrorOutcomeTest {

    @TempDir Path tempDir;

    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        TestCacheOverride.set(tempDir.resolve("cache").toFile());
        pool =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "cli-error-test");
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
    void errorEventOnLiveLinkExitsFailureWithoutTimeout() throws Exception {
        Path cliFolder = Files.createDirectories(tempDir.resolve("receiver"));
        Path peerFolder = Files.createDirectories(tempDir.resolve("sender"));

        Conduit cliToPeer = new Conduit();
        Conduit peerToCli = new Conduit();
        PipeSerialPortManager cliPort = new PipeSerialPortManager(peerToCli, cliToPeer);
        PipeSerialPortManager peerPort = new PipeSerialPortManager(cliToPeer, peerToCli);

        FileSyncManager peer = new FileSyncManager(peerPort, new SettingsManager(true));
        peer.setSyncFolder(peerFolder.toFile());
        peerPort.open("PIPE");
        peer.startListening("PIPE");
        peer.setIsSender(true);
        peer.notifyDirectionChange();

        try {
            // Default --timeout 0 (no timeout flag passed): waits indefinitely for a terminal
            // event.
            Future<Integer> cliResult =
                    pool.submit(
                            () ->
                                    CliMain.run(
                                            new String[] {
                                                "receive",
                                                "--port",
                                                "PIPE",
                                                "--folder",
                                                cliFolder.toString(),
                                                "--wait",
                                                "10"
                                            },
                                            new SettingsManager(true),
                                            cliPort));

            // Wait until the peer sees the CLI connected and roles settled.
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline
                    && (!peer.isConnectionAlive() || !peer.isRoleNegotiated())) {
                Thread.sleep(50);
            }
            // Keep sending real CMD_ERROR frames while the peer stays connected and heartbeating.
            // An ERROR before outcome.begin() is ignored by design (startup-noise guard), and the
            // peer observes the link as alive before CliSession finishes waiting for its heartbeat
            // response, so retrying makes the post-begin() delivery deterministic.
            SyncProtocol peerProtocol = new SyncProtocol(peerPort);
            long settleDeadline = System.currentTimeMillis() + 10_000;
            Integer exitCode = null;
            while (exitCode == null && System.currentTimeMillis() < settleDeadline) {
                peerProtocol.sendError("simulated remote failure");
                try {
                    exitCode = cliResult.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // Still starting up or waiting for an error that lands after begin().
                }
            }
            assertNotNull(exitCode, "CLI session did not settle on ErrorEvent");
            assertEquals(CliMain.EXIT_FAILURE, exitCode);
        } finally {
            peer.disconnect(true);
        }
    }
}
