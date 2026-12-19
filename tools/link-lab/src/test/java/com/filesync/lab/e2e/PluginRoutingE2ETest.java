package com.filesync.lab.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.lab.Trace;
import com.filesync.lab.link.WireModel;
import com.filesync.lab.port.DuplexLink;
import com.filesync.lab.port.LinkSerialPortManager;
import com.filesync.plugin.LinkEndpoint;
import com.filesync.plugin.LinkPlugin;
import com.filesync.plugin.LinkPluginRegistry;
import com.filesync.serial.RoutingPortManager;
import com.filesync.serial.SerialPortManager;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.SyncPreviewPlan;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end test exercising the {@link LinkPlugin} + {@link LinkPluginRegistry} + {@link
 * RoutingPortManager} stack: both peers open custom plugin endpoints ({@code labplugin:A} / {@code
 * labplugin:B}) through {@link RoutingPortManager}, complete heartbeat + role negotiation, perform
 * full preview and sync (transfers, empty dirs, strict deletions), gracefully disconnect, and
 * reconnect through the same routing managers.
 */
class PluginRoutingE2ETest {

    private static final int BAUD = 460_800;
    private static final long AWAIT_MS = 60_000;
    private static final String ENDPOINT_A = "labplugin:A";
    private static final String ENDPOINT_B = "labplugin:B";

    private Trace trace;
    private File root;
    private DuplexLink link;
    private RoutingPortManager routingA;
    private RoutingPortManager routingB;
    private FileSyncManager managerA;
    private FileSyncManager managerB;

    @BeforeEach
    void setUp() throws Exception {
        trace = new Trace(true, (File) null);
        root = Files.createTempDirectory("link-lab-plugin-routing").toFile();
        redirectDiskCaches(new File(root, "cache"));
    }

    @AfterEach
    void tearDown() {
        stopQuietly(managerA);
        stopQuietly(managerB);
        closePortQuietly(routingA);
        closePortQuietly(routingB);
        closeQuietly(link);
        deleteRecursively(root);
    }

    @Test
    @Timeout(240)
    void customLinkPluginAndRoutingPortManagerCompleteHandshakeSyncDisconnectAndReconnect()
            throws Exception {
        WireModel model = new WireModel().baud(BAUD).latencyMillis(1).jitterMillis(1);
        link = new DuplexLink(trace, model);
        DuplexLinkPlugin plugin = new DuplexLinkPlugin(link);
        LinkPluginRegistry registry = new LinkPluginRegistry(List.of(plugin));

        assertTrue(registry.isPluginPort(ENDPOINT_A));
        assertTrue(registry.isPluginPort(ENDPOINT_B));
        assertFalse(registry.isPluginPort("COM3"));

        routingA = new RoutingPortManager(new SerialPortManager(), registry);
        routingB = new RoutingPortManager(new SerialPortManager(), registry);

        File folderA = new File(root, "sideA");
        File folderB = new File(root, "sideB");
        assertTrue(folderA.mkdirs() && folderB.mkdirs());

        managerA = new FileSyncManager(routingA, new SettingsManager(true));
        managerB = new FileSyncManager(routingB, new SettingsManager(true));
        managerA.setSyncFolder(folderA);
        managerB.setSyncFolder(folderB);
        managerA.setStrictSyncMode(true);
        managerB.setStrictSyncMode(true);

        assertTrue(routingA.open(ENDPOINT_A), "routingA must open plugin endpoint A");
        assertTrue(routingB.open(ENDPOINT_B), "routingB must open plugin endpoint B");
        assertEquals(ENDPOINT_A, routingA.getPortName());
        assertEquals(ENDPOINT_B, routingB.getPortName());
        assertEquals(2, plugin.createdManagers.get(), "registry must delegate both endpoints");

        managerA.startListening(ENDPOINT_A);
        managerB.startListening(ENDPOINT_B);
        await(
                "handshake and role negotiation over RoutingPortManager",
                () ->
                        managerA.isConnectionAlive()
                                && managerB.isConnectionAlive()
                                && managerA.isRoleNegotiated()
                                && managerB.isRoleNegotiated(),
                AWAIT_MS);

        FileSyncManager sender = managerA.isSender() ? managerA : managerB;
        FileSyncManager receiver = managerA.isSender() ? managerB : managerA;
        File senderDir = sender.getSyncFolder();
        File receiverDir = receiver.getSyncFolder();

        byte[] textBytes = "routed through custom LinkPlugin\n".getBytes(StandardCharsets.UTF_8);
        byte[] binBytes = randomBytes(77, 16 * 1024);
        writeFile(senderDir, "readme.txt", textBytes);
        writeFile(senderDir, "sub/payload.bin", binBytes);
        assertTrue(new File(senderDir, "empty-dir").mkdirs());
        writeFile(receiverDir, "stale.txt", "delete me".getBytes(StandardCharsets.UTF_8));

        SyncPreviewPlan plan = sender.previewSync();
        assertEquals(2, plan.getFilesToTransfer().size());
        assertEquals(List.of("stale.txt"), plan.getFilesToDelete());
        assertEquals(List.of("empty-dir"), plan.getEmptyDirectoriesToCreate());

        sender.initiateSync(plan);
        awaitFileContent(receiverDir, "readme.txt", textBytes);
        awaitFileContent(receiverDir, "sub/payload.bin", binBytes);
        await(
                "strict deletion and empty dir synced over plugin link",
                () ->
                        !new File(receiverDir, "stale.txt").exists()
                                && new File(receiverDir, "empty-dir").isDirectory(),
                AWAIT_MS);
        await(
                "sync idle on both routed managers",
                () -> !managerA.isSyncing() && !managerB.isSyncing(),
                AWAIT_MS);

        // Graceful disconnect through RoutingPortManager must notify peer and close both delegates.
        sender.disconnect(true);
        await(
                "both peers disconnected and routing ports closed",
                () ->
                        !managerA.isConnectionAlive()
                                && !managerB.isConnectionAlive()
                                && !routingA.isOpen()
                                && !routingB.isOpen(),
                AWAIT_MS);
        assertNull(routingA.getPortName());
        assertNull(routingB.getPortName());

        // Reconnect through the same RoutingPortManager instances and verify a second sync works.
        link.replug();
        assertTrue(routingA.open(ENDPOINT_A));
        assertTrue(routingB.open(ENDPOINT_B));
        managerA.startListening(ENDPOINT_A);
        managerB.startListening(ENDPOINT_B);
        await(
                "reconnected over RoutingPortManager",
                () ->
                        managerA.isConnectionAlive()
                                && managerB.isConnectionAlive()
                                && managerA.isRoleNegotiated()
                                && managerB.isRoleNegotiated(),
                AWAIT_MS);

        FileSyncManager sender2 = managerA.isSender() ? managerA : managerB;
        FileSyncManager receiver2 = managerA.isSender() ? managerB : managerA;
        byte[] secondPayload = "second session over plugin\n".getBytes(StandardCharsets.UTF_8);
        writeFile(sender2.getSyncFolder(), "second.txt", secondPayload);
        SyncPreviewPlan plan2 = sender2.previewSync();
        sender2.initiateSync(plan2);
        awaitFileContent(receiver2.getSyncFolder(), "second.txt", secondPayload);
        await("second sync idle", () -> !managerA.isSyncing() && !managerB.isSyncing(), AWAIT_MS);
    }

    /**
     * Custom LinkPlugin exposing DuplexLink's two sides as {@code labplugin:A} / {@code
     * labplugin:B}.
     */
    private static final class DuplexLinkPlugin implements LinkPlugin {

        private final DuplexLink link;
        final AtomicInteger createdManagers = new AtomicInteger();

        DuplexLinkPlugin(DuplexLink link) {
            this.link = link;
        }

        @Override
        public String name() {
            return "labplugin";
        }

        @Override
        public List<LinkEndpoint> discoverEndpoints() {
            return List.of(
                    LinkEndpoint.of(ENDPOINT_A, "Lab Plugin Side A"),
                    LinkEndpoint.of(ENDPOINT_B, "Lab Plugin Side B"));
        }

        @Override
        public Set<String> hiddenSystemPorts() {
            return Set.of();
        }

        @Override
        public boolean owns(String endpointId) {
            return ENDPOINT_A.equals(endpointId) || ENDPOINT_B.equals(endpointId);
        }

        @Override
        public SerialPortManager createPortManager(String endpointId) {
            if (!owns(endpointId)) {
                throw new IllegalArgumentException("Unknown endpoint: " + endpointId);
            }
            createdManagers.incrementAndGet();
            LinkSerialPortManager side =
                    ENDPOINT_A.equals(endpointId) ? link.sideA() : link.sideB();
            return new PluginPortAdapter(side, endpointId);
        }
    }

    /**
     * Thin adapter so {@link RoutingPortManager#open(String)} succeeds without touching jSerialComm
     * hardware while forwarding every I/O call to the underlying {@link LinkSerialPortManager}.
     */
    private static final class PluginPortAdapter extends SerialPortManager {

        private final LinkSerialPortManager delegate;
        private final String endpointId;
        private volatile boolean open;

        PluginPortAdapter(LinkSerialPortManager delegate, String endpointId) {
            this.delegate = delegate;
            this.endpointId = endpointId;
        }

        @Override
        public boolean open(String portName) {
            if (!endpointId.equals(portName) || !delegate.isOpen()) {
                return false;
            }
            open = true;
            bumpSessionEpoch();
            return true;
        }

        @Override
        public void close() {
            open = false;
            delegate.close();
            bumpSessionEpoch();
        }

        @Override
        public boolean isOpen() {
            return open && delegate.isOpen();
        }

        @Override
        public String getPortName() {
            return open ? endpointId : null;
        }

        @Override
        public int available() throws IOException {
            return delegate.available();
        }

        @Override
        public int read() throws IOException {
            return delegate.read();
        }

        @Override
        public int read(byte[] buffer) throws IOException {
            return delegate.read(buffer);
        }

        @Override
        public byte[] readExact(int length, int timeoutMs) throws IOException {
            return delegate.readExact(length, timeoutMs);
        }

        @Override
        public String readLine(int timeoutMs) throws IOException {
            return delegate.readLine(timeoutMs);
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
        }

        @Override
        public void write(byte[] data) throws IOException {
            delegate.write(data);
        }

        @Override
        public void clearInputBuffer() throws IOException {
            delegate.clearInputBuffer();
        }

        @Override
        public void setReadTimeout(int timeoutMs) {
            delegate.setReadTimeout(timeoutMs);
        }
    }

    // ------------------------------------------------------------------------------ helpers

    private static void redirectDiskCaches(File cacheDir) {
        try {
            Class<?> cacheLocations = Class.forName("com.filesync.sync.CacheLocations");
            Field override = cacheLocations.getDeclaredField("override");
            override.setAccessible(true);
            override.set(null, cacheDir.getAbsoluteFile());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot redirect disk caches: " + e);
        }
    }

    private void awaitFileContent(File dir, String relativePath, byte[] expected) {
        await(
                "file content " + relativePath,
                () -> fileMatches(dir, relativePath, expected),
                AWAIT_MS);
    }

    private static boolean fileMatches(File dir, String relativePath, byte[] expected) {
        try {
            File file = new File(dir, relativePath);
            return file.isFile()
                    && file.length() == expected.length
                    && Arrays.equals(expected, Files.readAllBytes(file.toPath()));
        } catch (IOException e) {
            return false;
        }
    }

    private static void await(String what, BooleanSupplier condition, long timeoutMs) {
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

    private static byte[] randomBytes(long seed, int length) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void writeFile(File dir, String relativePath, byte[] data) throws IOException {
        File target = new File(dir, relativePath);
        File parent = target.getParentFile();
        assertTrue(parent != null && (parent.mkdirs() || parent.isDirectory()));
        Files.write(target.toPath(), data);
    }

    private static void stopQuietly(FileSyncManager manager) {
        if (manager != null) {
            try {
                manager.stopListening();
            } catch (RuntimeException ignored) {
                // Teardown must not mask a test failure.
            }
        }
    }

    private static void closePortQuietly(SerialPortManager port) {
        if (port != null) {
            try {
                port.close();
            } catch (RuntimeException ignored) {
                // Teardown must not mask a test failure.
            }
        }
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
        dir.delete();
    }
}
