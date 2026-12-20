package com.filesync.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.filesync.config.SettingsManager;
import com.filesync.serial.SerialPortManager;
import com.filesync.sync.ConflictInfo;
import com.filesync.sync.FileChangeDetector;
import com.filesync.sync.FileSyncManager;
import com.filesync.sync.SyncEvent;
import com.filesync.sync.SyncPreviewPlan;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the console mapping, plan printing, guards and outcome branches of CliSession. */
class CliSessionInternalTest {

    @TempDir Path tempDir;

    private CliSpec spec(String... extraArgs) throws Exception {
        Path folder = Files.createDirectories(tempDir.resolve("folder"));
        String[] base = {"send", "--port", "COM1", "--folder", folder.toString()};
        String[] args = new String[base.length + extraArgs.length];
        System.arraycopy(base, 0, args, 0, base.length);
        System.arraycopy(extraArgs, 0, args, base.length, extraArgs.length);
        return CliSpec.parse(args, new SettingsManager(true));
    }

    private CliSession session(CliSpec spec) {
        return new CliSession(spec, new SettingsManager(true), null);
    }

    private static void onEvent(CliSession session, SyncEvent event) throws Exception {
        Method m = CliSession.class.getDeclaredMethod("onEvent", SyncEvent.class);
        m.setAccessible(true);
        m.invoke(session, event);
    }

    private static Object call(CliSession session, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = CliSession.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(session, args);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @Test
    void onEventMapsConsoleEventsAndFailureOutcome() throws Exception {
        CliSession session = session(spec("--debug", "--timeout", "1"));
        SessionOutcome outcome = (SessionOutcome) field(session, "outcome");

        onEvent(session, new SyncEvent.LogEvent("hello log"));
        onEvent(session, new SyncEvent.FileProgressEvent(1, 3, "a.txt"));
        onEvent(session, new SyncEvent.ManifestProgressEvent(-1, 0, ""));
        onEvent(session, new SyncEvent.ManifestProgressEvent(2, 5, "b.txt"));
        onEvent(session, new SyncEvent.TransferProgressEvent(1, 4, 128L, 256.0));
        onEvent(session, new SyncEvent.PendingWriteEvent(List.of("p1.txt", "p2.txt")));
        onEvent(session, new SyncEvent.TransferCompleteEvent()); // default branch
        onEvent(session, new SyncEvent.ErrorEvent("early noise")); // before begin: not terminal
        assertTrue(!outcome.isSettled(), "errors before begin are not terminal");

        outcome.begin();
        onEvent(session, new SyncEvent.ErrorEvent("boom"));
        onEvent(session, new SyncEvent.SyncCompleteEvent()); // first signal wins

        int code = (int) call(session, "awaitOutcome", new Class<?>[0]);
        assertEquals(CliMain.EXIT_FAILURE, code);
    }

    @Test
    void onEventDebugDisabledSkipsTransferProgress() throws Exception {
        CliSession session = session(spec());
        SessionOutcome outcome = (SessionOutcome) field(session, "outcome");

        onEvent(session, new SyncEvent.TransferProgressEvent(1, 4, 128L, 256.0));
        outcome.begin();
        outcome.connectionLost(); // failure with a failureMessage
        onEvent(session, new SyncEvent.ConnectionEvent(false));
        onEvent(session, new SyncEvent.ConnectionEvent(true)); // connected event is not terminal

        assertEquals(CliMain.EXIT_FAILURE, (int) call(session, "awaitOutcome", new Class<?>[0]));
    }

    @Test
    void onEventPartialAndCancelledAndSilentFailure() throws Exception {
        CliSession partial = session(spec());
        onEvent(partial, new SyncEvent.PendingWriteEvent(List.of("locked.txt")));
        onEvent(partial, new SyncEvent.SyncCompleteEvent());
        assertEquals(CliMain.EXIT_PARTIAL, (int) call(partial, "awaitOutcome", new Class<?>[0]));

        CliSession cancelled = session(spec());
        onEvent(cancelled, new SyncEvent.SyncCancelledEvent());
        assertEquals(
                CliMain.EXIT_CANCELLED, (int) call(cancelled, "awaitOutcome", new Class<?>[0]));

        // Failure without a failure message takes the plain-return branch.
        CliSession silent = session(spec());
        ((SessionOutcome) field(silent, "outcome")).begin();
        onEvent(silent, new SyncEvent.ErrorEvent(null));
        assertEquals(CliMain.EXIT_FAILURE, (int) call(silent, "awaitOutcome", new Class<?>[0]));
    }

    @Test
    void awaitOutcomeReportsTimeout() throws Exception {
        CliSession session = session(spec("--timeout", "1"));

        assertEquals(CliMain.EXIT_FAILURE, (int) call(session, "awaitOutcome", new Class<?>[0]));
    }

    @Test
    void roleGateReleasesWhenTheOutcomeSettledWhileTheConnectionWaitSlept() throws Exception {
        CliSession session = session(spec());
        setField(session, "manager", stubManager(CliSessionInternalTest::samplePlan));

        assertFalse(session.roleReadyForRun(), "unsettled role and outcome must keep the gate");

        // The peer connected, synced and hung up while waitForConnection's poll sleep ran: the
        // connection loss reset the negotiated role, but the outcome is already SUCCESS and must
        // release the gate so the run can report that result instead of "Role negotiation did
        // not complete".
        onEvent(session, new SyncEvent.SyncCompleteEvent());
        assertTrue(session.roleReadyForRun(), "a settled outcome must release the role gate");
    }

    @Test
    void printPlanAndWarnConflictsFormatEveryOperationKind() throws Exception {
        CliSession session = session(spec());
        SyncPreviewPlan plan = samplePlan();

        call(session, "warnConflicts", new Class<?>[] {SyncPreviewPlan.class}, plan);
        call(session, "printPlan", new Class<?>[] {SyncPreviewPlan.class}, plan);
    }

    @Test
    void buildPlanReturnsPlanOrNullOnFailure() throws Exception {
        CliSession session = session(spec());
        SyncPreviewPlan plan = samplePlan();
        setField(session, "manager", stubManager(() -> plan));
        assertSame(plan, call(session, "buildPlan", new Class<?>[0]));

        setField(
                session,
                "manager",
                stubManager(
                        () -> {
                            throw new IllegalStateException("preview broke");
                        }));
        assertNull(call(session, "buildPlan", new Class<?>[0]));

        setField(
                session,
                "manager",
                stubManager(
                        () -> {
                            throw new RuntimeException((String) null);
                        }));
        assertNull(call(session, "buildPlan", new Class<?>[0]));
    }

    @Test
    void runPreviewAndRunSendGuardOnNullPlan() throws Exception {
        CliSession session = session(spec());
        setField(
                session,
                "manager",
                stubManager(
                        () -> {
                            throw new IllegalStateException("no preview");
                        }));

        assertEquals(CliMain.EXIT_FAILURE, (int) call(session, "runPreview", new Class<?>[0]));
        assertEquals(CliMain.EXIT_FAILURE, (int) call(session, "runSend", new Class<?>[0]));
    }

    @Test
    void runPreviewAndRunSendUseTheBuiltPlan() throws Exception {
        CliSession previewSession = session(spec());
        setField(previewSession, "manager", stubManager(() -> samplePlan()));
        assertEquals(
                CliMain.EXIT_SUCCESS, (int) call(previewSession, "runPreview", new Class<?>[0]));

        CliSession sendSession = session(spec("--timeout", "1"));
        setField(sendSession, "manager", stubManager(() -> samplePlan()));
        assertEquals(CliMain.EXIT_FAILURE, (int) call(sendSession, "runSend", new Class<?>[0]));
    }

    @Test
    void runReceiveLingersOnlyAfterSuccessOrPartial() throws Exception {
        CliSession success = session(spec());
        ((CountDownLatch) field(success, "peerDisconnected")).countDown();
        ((SessionOutcome) field(success, "outcome")).complete();
        assertEquals(CliMain.EXIT_SUCCESS, (int) call(success, "runReceive", new Class<?>[0]));

        CliSession partial = session(spec());
        ((CountDownLatch) field(partial, "peerDisconnected")).countDown();
        SessionOutcome partialOutcome = (SessionOutcome) field(partial, "outcome");
        partialOutcome.notePendingWrites();
        partialOutcome.complete();
        assertEquals(CliMain.EXIT_PARTIAL, (int) call(partial, "runReceive", new Class<?>[0]));

        CliSession failed = session(spec());
        ((SessionOutcome) field(failed, "outcome")).begin();
        ((SessionOutcome) field(failed, "outcome")).failureSignal("failed early");
        assertEquals(CliMain.EXIT_FAILURE, (int) call(failed, "runReceive", new Class<?>[0]));
    }

    @Test
    void lingerForSenderGoodbyeRestoresInterruptWithoutFailing() throws Exception {
        CliSession session = session(spec());
        Thread.currentThread().interrupt();
        try {
            call(session, "lingerForSenderGoodbye", new Class<?>[0]);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void runReportsOpenFailureAndIsIdempotentlyTornDown() throws Exception {
        SerialPortManager failingOpen =
                new SerialPortManager() {
                    @Override
                    public boolean open(String portName) {
                        return false;
                    }
                };
        CliSession session = new CliSession(spec(), new SettingsManager(true), failingOpen);

        assertEquals(CliMain.EXIT_FAILURE, session.run());
        call(session, "teardown", new Class<?>[0]); // second call returns immediately
    }

    @Test
    void runReportsRuntimeFailureFromPortOpen() throws Exception {
        SerialPortManager throwingOpen =
                new SerialPortManager() {
                    @Override
                    public boolean open(String portName) {
                        throw new IllegalStateException("driver exploded");
                    }
                };
        CliSession session = new CliSession(spec(), new SettingsManager(true), throwingOpen);

        assertEquals(CliMain.EXIT_FAILURE, session.run());
    }

    @Test
    void runReportsInterruptionWhileWaitingForPeer() throws Exception {
        SerialPortManager idlePort =
                new SerialPortManager() {
                    @Override
                    public boolean open(String portName) {
                        return true;
                    }

                    @Override
                    public void write(byte[] data) {}

                    @Override
                    public void write(int b) {}

                    @Override
                    public void writeLine(String line) {}
                };
        CliSession session = new CliSession(spec(), new SettingsManager(true), idlePort);
        Thread.currentThread().interrupt();
        try {
            assertEquals(CliMain.EXIT_FAILURE, session.run());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void runWithoutPortOverrideUsesSpecSerialParameters() throws Exception {
        CliSession session =
                new CliSession(spec("--baud", "9600"), new SettingsManager(true), null);
        assertEquals(CliMain.EXIT_FAILURE, session.run());
    }

    @Test
    void awaitTruePollsAndReturnsFinalCondition() throws Exception {
        Method awaitTrue =
                CliSession.class.getDeclaredMethod(
                        "awaitTrue", java.util.function.BooleanSupplier.class, long.class);
        awaitTrue.setAccessible(true);
        assertTrue(
                (boolean)
                        awaitTrue.invoke(
                                null, (java.util.function.BooleanSupplier) () -> true, 100L));
        assertTrue(
                !(boolean)
                        awaitTrue.invoke(
                                null, (java.util.function.BooleanSupplier) () -> false, 10L));
    }

    private static FileSyncManager stubManager(java.util.function.Supplier<SyncPreviewPlan> preview)
            throws IOException {
        return new FileSyncManager(new SerialPortManager(), new SettingsManager(true)) {
            @Override
            public SyncPreviewPlan previewSync() {
                return preview.get();
            }

            @Override
            public void initiateSync(SyncPreviewPlan plan) {
                // The outcome is driven by the test, not by a real wire session.
            }
        };
    }

    private static SyncPreviewPlan samplePlan() {
        FileChangeDetector.FileInfo delta = new FileChangeDetector.FileInfo("d.bin", 10, 0, "m1");
        FileChangeDetector.FileInfo append = new FileChangeDetector.FileInfo("a.bin", 20, 0, "m2");
        FileChangeDetector.FileInfo plain = new FileChangeDetector.FileInfo("p.txt", 30, 0, "m3");
        FileChangeDetector.FileRename rename =
                new FileChangeDetector.FileRename("old.txt", "new.txt", 5, 0, "m4");
        ConflictInfo resolved = new ConflictInfo("c1.txt", delta, delta, false, "x".getBytes());
        resolved.setResolution(ConflictInfo.Resolution.KEEP_LOCAL);
        ConflictInfo unresolved = new ConflictInfo("c2.txt", delta, delta, false, "x".getBytes());
        return new SyncPreviewPlan(
                List.of(delta, append, plain),
                List.of("empty/new"),
                List.of("old.txt"),
                List.of("empty/old"),
                60L,
                false,
                List.of(resolved, unresolved),
                Set.of("d.bin"),
                Set.of("a.bin"),
                Set.of(),
                Map.of(),
                Map.of(),
                List.of(rename));
    }
}
