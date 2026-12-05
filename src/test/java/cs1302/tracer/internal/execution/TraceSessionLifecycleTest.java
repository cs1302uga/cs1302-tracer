package cs1302.tracer.internal.execution;

import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import static org.assertj.core.api.Assertions.*;
import cs1302.tracer.internal.trace.ExecutionSnapshot;
import cs1302.tracer.internal.trace.OutputSlice;
import cs1302.tracer.internal.trace.StreamDrainer;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TraceSessionLifecycleTest {
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 })
    void rejectsEachNegativeBudget(int index) {
        long[] values = new long[11];
        values[index] = -1;
        assertThatThrownBy(() -> new TraceLimits(values[0], values[1], values[2], values[3], values[4], values[5],
                values[6], values[7], values[8], values[9], values[10])).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonnegative");
    }

    @Test
    void nestedSessionCannotReplaceItsOwner() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            assertThatThrownBy(() -> new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(TraceSession.current()).isSameAs(session);
        }
        assertThat(TraceSession.current()).isNull();
    }

    @Test
    void nestedEnumOptionsRestoreTheOuterSetting() throws Exception {
        var outer = TraceSession.withEvalEnumHash(false);
        try (outer) {
            var inner = TraceSession.withEvalEnumHash(true);
            try (inner) {
                assertThat(TraceSession.shouldEvalEnumHash()).isTrue();
            }
            assertThat(TraceSession.shouldEvalEnumHash()).isFalse();
        }
        assertThat(TraceSession.shouldEvalEnumHash()).isTrue();
    }

    @Test
    void interruptedOwnerCancelsWithoutClearingItsInterrupt() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            Thread.currentThread().interrupt();
            assertThatThrownBy(session::check).isInstanceOf(TraceSession.Stopped.class).hasMessage("cancelled");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void referenceBudgetsDeduplicateWithinButNotAcrossSnapshots() {
        var limits = new TraceLimits(0, 0, 0, 1, 0, 0, 0, 0);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            assertThat(session.encounter(10)).isTrue();
            assertThat(session.encounter(10)).isFalse();
            session.beginSnapshot();
            assertThat(session.encounter(20)).isTrue();
            assertThatThrownBy(() -> session.encounter(30)).hasMessage("heap_limit");
            session.cancel();
            assertThatThrownBy(session::check).hasMessage("heap_limit");
        }
    }

    @Test
    void exactBoundaryIsAllowedAndExcessStops() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.enforce(100, 100, "source_limit");
            session.enforce(1000, 0, "source_limit");
            assertThatThrownBy(() -> session.enforce(101, 100, "source_limit")).isInstanceOf(TraceSession.Stopped.class)
                    .hasMessage("source_limit");
        }
    }

    @Test
    void countsSnapshotsEvenIfPreviousOnesWereReplaced() {
        var limits = new TraceLimits(0, 1, 0, 0, 0, 0, 0, 0);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, false)) {
            session.beginSnapshot();
            var snapshot = new cs1302.tracer.internal.trace.ExecutionSnapshot(List.of(), List.of(), Map.of(), new byte[0],
                    new byte[0]);
            session.commit(snapshot);
            assertThatThrownBy(session::beginSnapshot).hasMessage("snapshot_limit");
            assertThat(session.snapshots()).containsExactly(snapshot);
        }
    }

    private static class GuestProcess extends Process {
        boolean alive = true;
        boolean waited;

        @Override
        public java.io.OutputStream getOutputStream() {
            return java.io.OutputStream.nullOutputStream();
        }

        @Override
        public java.io.InputStream getInputStream() {
            return java.io.InputStream.nullInputStream();
        }

        @Override
        public java.io.InputStream getErrorStream() {
            return java.io.InputStream.nullInputStream();
        }

        @Override
        public int waitFor() throws InterruptedException {
            waited = true;
            return 0;
        }

        @Override
        public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
            waited = true;
            if (Thread.interrupted())
                throw new InterruptedException();
            return true;
        }

        @Override
        public int exitValue() {
            if (alive)
                throw new IllegalThreadStateException();
            return 0;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void destroy() {
            alive = false;
        }

        @Override
        public Process destroyForcibly() {
            alive = false;
            return this;
        }
    }

    private static com.sun.jdi.VirtualMachine vm(GuestProcess process) {
        return (com.sun.jdi.VirtualMachine) java.lang.reflect.Proxy.newProxyInstance(
                com.sun.jdi.VirtualMachine.class.getClassLoader(), new Class<?>[] { com.sun.jdi.VirtualMachine.class },
                (self, method, args) -> method.getName().equals("process") ? process : null);
    }

    @Test
    void awaitingExitWithoutAGuestLeavesSessionUsable() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.awaitGuestExit();
            assertThat(session.isStopped()).isFalse();
            assertThat(TraceSession.current()).isSameAs(session);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void awaitingGuestExitPreservesInterrupt(boolean activeDeadline) {
        var process = new GuestProcess() {
            @Override
            public int waitFor() throws InterruptedException {
                assertThat(activeDeadline).isTrue();
                waited = true;
                throw new InterruptedException("guest wait interrupted");
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                assertThat(activeDeadline).isFalse();
                assertThat(timeout).isEqualTo(TraceSession.GUEST_EXIT_WAIT_MILLIS);
                assertThat(unit).isEqualTo(java.util.concurrent.TimeUnit.MILLISECONDS);
                waited = true;
                throw new InterruptedException("guest wait interrupted");
            }
        };
        var limits = new TraceLimits(activeDeadline ? 60_000 : 0, 0, 0, 0, 0, 0, 0, 0);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, true)) {
            session.attach(process, false);
            if (activeDeadline)
                session.phase("trace");
            try {
                session.awaitGuestExit();
            } finally {
                process.alive = false;
            }
            assertThat(process.waited).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(TraceSession.current()).isNull();
    }

    /**
     * A guest that exits on its own {@code exitAfterMillis} after its trace ends. Waits return at once instead of
     * sleeping: a bounded wait observes the exit only if it would have lasted that long. A forced kill of a live
     * guest reports 137, like SIGKILL on Unix.
     */
    private static class SlowExitProcess extends GuestProcess {
        final long exitAfterMillis;
        final int ownExitCode;
        int exitCode;
        long requestedWait = -1;

        SlowExitProcess(long exitAfterMillis, int ownExitCode) {
            this.exitAfterMillis = exitAfterMillis;
            this.ownExitCode = ownExitCode;
        }

        @Override
        public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
            waited = true;
            requestedWait = unit.toMillis(timeout);
            if (alive && requestedWait >= exitAfterMillis) {
                alive = false;
                exitCode = ownExitCode;
            }
            return !alive;
        }

        @Override
        public int exitValue() {
            super.exitValue();
            return exitCode;
        }

        @Override
        public Process destroyForcibly() {
            if (alive) {
                alive = false;
                exitCode = 137;
            }
            return this;
        }
    }

    @ParameterizedTest
    @CsvSource({ "7, 0, true", "0, 0, true", "7, 60000, false" })
    void exitWaitWithoutAnActiveDeadlineReportsTheGuestsOwnStatus(int code, long timeoutMillis, boolean traced) {
        // Regression for #73: the guest needs a second to exit, which the old 200 ms wait did not allow.
        var process = new SlowExitProcess(1_000, code);
        var limits = new TraceLimits(timeoutMillis, 0, 0, 0, 0, 0, 0, 0);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, true)) {
            if (traced)
                session.phase("trace");
            session.attach(process, true);
            session.awaitGuestExit();
            process.destroyForcibly(); // DebugTraceHelper.cleanupVm
            var result = session.result("modern", null, null);
            assertThat(result.counters()).containsEntry("guestExitCode", (long) code);
            assertThat(process.requestedWait).isEqualTo(TraceSession.GUEST_EXIT_WAIT_MILLIS);
            if (code == 0) {
                assertThat(result.status()).isEqualTo("completed");
                assertThat(result.complete()).isTrue();
            } else {
                assertThat(result.status()).isEqualTo("failed");
                assertThat(result.stopReason()).isEqualTo("guest_exit");
                assertThat(result.diagnostics()).contains("Guest process exited with code " + code);
            }
        }
    }

    @Test
    void guestStillRunningWhenTheExitWaitEndsHasNoReportedExitStatus() {
        var process = new SlowExitProcess(Long.MAX_VALUE, 7);
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.phase("trace");
            session.attach(process, true);
            session.awaitGuestExit();
            assertThat(process.requestedWait).isEqualTo(TraceSession.GUEST_EXIT_WAIT_MILLIS);
            process.destroyForcibly(); // DebugTraceHelper.cleanupVm
            assertThat(process.exitValue()).isEqualTo(137);
            var result = session.result("modern", null, null);
            assertThat(result.counters()).doesNotContainKey("guestExitCode");
            // The tracer terminated the guest, so the run is not reported as a success.
            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.stopReason()).isEqualTo("guest_exit");
            assertThat(result.complete()).isFalse();
            assertThat(result.diagnostics()).contains("Guest process did not exit within 30000 ms after "
                    + "tracing ended; its exit status is unknown.");
            assertThat(result.diagnostics()).noneMatch(message -> message.startsWith("Guest process exited"));
        }
    }

    @Test
    void earlierReasonOutranksAnUnobservedGuestExit() {
        var process = new SlowExitProcess(Long.MAX_VALUE, 0);
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.phase("trace");
            session.attach(process, true);
            session.guestException("java.lang.IllegalStateException at Main.java:3");
            session.awaitGuestExit();
            process.destroyForcibly(); // DebugTraceHelper.cleanupVm
            var result = session.result("modern", null, null);
            assertThat(result.stopReason()).isEqualTo("guest_exception");
            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.counters()).doesNotContainKey("guestExitCode");
            assertThat(result.diagnostics()).anyMatch(message -> message.contains("did not exit"));
        }
    }

    @Test
    void cancellationEndsTheExitWaitWithoutAnActiveDeadline() throws Exception {
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var killed = new java.util.concurrent.CountDownLatch(1);
        var process = new SlowExitProcess(Long.MAX_VALUE, 0) {
            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                requestedWait = unit.toMillis(timeout);
                waiting.countDown();
                return killed.await(10, java.util.concurrent.TimeUnit.SECONDS);
            }

            @Override
            public Process destroyForcibly() {
                super.destroyForcibly();
                killed.countDown();
                return this;
            }
        };
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.phase("trace");
            session.attach(process, true);
            Thread canceller = Thread.ofPlatform().start(() -> {
                try {
                    waiting.await();
                    session.cancel();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            session.awaitGuestExit();
            canceller.join();
            var result = session.result("modern", null, null);
            assertThat(process.requestedWait).isEqualTo(TraceSession.GUEST_EXIT_WAIT_MILLIS);
            assertThat(result.stopReason()).isEqualTo("cancelled");
            assertThat(result.status()).isEqualTo("stopped");
            assertThat(result.counters()).containsEntry("guestExitCode", 137L);
            assertThat(result.diagnostics()).noneMatch(message -> message.contains("did not exit"));
        }
    }

    @Test
    void deadlineExpiringDuringTheExitWaitReportsTimeout() throws Exception {
        var killed = new java.util.concurrent.CountDownLatch(1);
        var process = new SlowExitProcess(Long.MAX_VALUE, 0) {
            @Override
            public int waitFor() throws InterruptedException {
                waited = true;
                assertThat(killed.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                return exitValue();
            }

            @Override
            public Process destroyForcibly() {
                super.destroyForcibly();
                killed.countDown();
                return this;
            }
        };
        var limits = new TraceLimits(250, 0, 0, 0, 0, 0, 0, 0);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, true)) {
            // Attach first: attach() checks the deadline, which could already have passed on a stalled runner.
            session.attach(process, true);
            session.phase("trace");
            session.awaitGuestExit();
            var result = session.result("modern", null, null);
            assertThat(process.waited).isTrue();
            assertThat(process.requestedWait).isEqualTo(-1);
            assertThat(result.stopReason()).isEqualTo("timeout");
            assertThat(result.status()).isEqualTo("stopped");
            assertThat(result.counters()).containsEntry("guestExitCode", 137L);
            assertThat(result.diagnostics()).noneMatch(message -> message.contains("did not exit"));
        }
    }

    @Test
    void cancellationDuringLaunchTerminatesTheLateGuest() {
        var process = new GuestProcess();
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.cancel();
            assertThatThrownBy(() -> session.attach(vm(process))).hasMessage("cancelled");
            assertThat(process.alive).isFalse();
        }
    }

    @Test
    void closingLiveGuestWaitsForTerminationAndPreservesInterrupt() {
        for (boolean interrupted : List.of(false, true)) {
            var process = new GuestProcess();
            try {
                var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true);
                session.attach(vm(process));
                if (interrupted)
                    Thread.currentThread().interrupt();
                session.close();
                assertThat(process.alive).isFalse();
                assertThat(process.waited).isTrue();
                assertThat(Thread.currentThread().isInterrupted()).isEqualTo(interrupted);
                assertThat(TraceSession.current()).isNull();
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void inheritedEnumConfigurationIsCapturedBySession() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            try (var scope = TraceSession.withEvalEnumHash(enabled);
                    var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
                assertThat(scope).isNotNull();
                assertThat(TraceSession.current()).isSameAs(session);
                assertThat(TraceSession.shouldEvalEnumHash()).isEqualTo(enabled);
            }
        }
        JobOptions options = new JobOptions();
        new picocli.CommandLine(options).parseArgs("--no-eval-enum-hash=false");
        assertThat(options.evalEnumHash).isTrue();
    }

    @Test
    void stopWithDeadProcessDoesNotDestroyProcess() {
        var process = new GuestProcess();
        process.alive = false;
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.attach(vm(process));
            session.stop("dead_guest");
            assertThat(process.alive).isFalse();
        } // try
    }

    @Test
    void failuresAreClassifiedByPhaseWithoutRequiringAGuest() {
        for (String phase : List.of("source", "compile", "trace", "serialize")) {
            try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
                session.phase(phase);
                session.phase(phase);
                var result = session.result("modern", null, new IllegalArgumentException("bad input"));
                assertThat(result.status()).isEqualTo("failed");
                assertThat(result.stopReason()).isEqualTo(
                        phase.equals("source") || phase.equals("compile") ? "compile_error" : "tracer_error");
                assertThat(result.diagnostics()).anyMatch(message -> message.contains("bad input"));
            }
        }
    }

    @Test
    void resultDoesNotAskLiveProcessForExitValue() {
        var process = new GuestProcess();
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            session.attach(vm(process));
            assertThat(session.result("modern", null, null).counters()).doesNotContainKey("guestExitCode");
        }
    }

    @Test
    void finalOutputUpdatesOnlyTheLastRetainedLine() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, false)) {
            var first = snapshot(1);
            var last = snapshot(2);
            session.commit(first);
            session.finishOutput(); // no drainers yet
            session.commit(last);
            try (var err = new cs1302.tracer.internal.trace.StreamDrainer(java.io.InputStream.nullInputStream());
                    var out = new cs1302.tracer.internal.trace.StreamDrainer(
                            new java.io.ByteArrayInputStream(new byte[] { 65 }))) {
                err.waitForEof(1000);
                out.waitForEof(1000);
                session.finishOutput();
                assertThat(session.snapshots().getFirst()).isSameAs(first);
                assertThat(session.snapshots().getLast().stdout()).containsExactly((byte) 65);
                // Replacement must remove the updated snapshot, not the old identity.
                session.commit(snapshot(2));
                assertThat(session.snapshots()).hasSize(2);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void finalizedOutputPrefixesShareDetachedBuffers(boolean finishOutput) throws Exception {
        byte[] stdout = "abcdefghijklmnopqrstuvwxyz".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] stderr = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var out = new StreamDrainer(new java.io.ByteArrayInputStream(stdout));
                var err = new StreamDrainer(new java.io.ByteArrayInputStream(stderr));
                var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            out.waitForEof(1000);
            err.waitForEof(1000);
            for (int length = 1; length <= stdout.length; length++) {
                session.commit(new ExecutionSnapshot(List.of(), List.of(), Map.of(), OutputSlice.from(out, 0, length),
                        OutputSlice.from(err, 0, length), Optional.empty(), "", 0));
            }
            if (finishOutput) {
                session.finishOutput(OutputSlice.from(stdout), OutputSlice.from(stderr));
            } else {
                session.materializeSnapshots(stdout, stderr);
            }
            out.reset();
            err.reset();
            java.util.Arrays.fill(stdout, (byte) 0);
            java.util.Arrays.fill(stderr, (byte) 0);
            var backing = OutputSlice.class.getDeclaredField("directBytes");
            backing.setAccessible(true);
            var snapshots = session.snapshots();
            for (int i = 0; i < snapshots.size(); i++) {
                var snapshot = snapshots.get(i);
                assertThat(snapshot.stdoutSlice().asUtf8String())
                        .isEqualTo("abcdefghijklmnopqrstuvwxyz".substring(0, i + 1));
                assertThat(snapshot.stderrSlice().asUtf8String())
                        .isEqualTo("ABCDEFGHIJKLMNOPQRSTUVWXYZ".substring(0, i + 1));
                assertThat(backing.get(snapshot.stdoutSlice()))
                        .isSameAs(backing.get(snapshots.getFirst().stdoutSlice()));
                assertThat(backing.get(snapshot.stderrSlice()))
                        .isSameAs(backing.get(snapshots.getFirst().stderrSlice()));
            }
        }
    }

    @Test
    void sharedFinalStderrPreservesSanitizedSnapshotPrefixes() throws Exception {
        String banner = "Picked up JAVA_TOOL_OPTIONS: -Xmx64m\n" + "Picked up _JAVA_OPTIONS: -Xms16m\n";
        byte[] stderr = (banner + "errmore").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true);
                var err = new StreamDrainer(new java.io.ByteArrayInputStream(stderr));
                var out = new StreamDrainer(java.io.InputStream.nullInputStream())) {
            err.waitForEof(1000);
            out.waitForEof(1000);
            session.commit(new ExecutionSnapshot(List.of(), List.of(), Map.of(), OutputSlice.empty(),
                    OutputSlice.from(err, banner.length(), 3), Optional.empty(), "", 0));
            session.commit(new ExecutionSnapshot(List.of(), List.of(), Map.of(), OutputSlice.empty(),
                    OutputSlice.from(err, banner.length(), 4), Optional.empty(), "", 0));
            session.finishOutput();
            err.reset();
            assertThat(session.snapshots().getFirst().stderrSlice().asUtf8String()).isEqualTo("err");
            assertThat(session.snapshots().getLast().stderrSlice().asUtf8String()).isEqualTo("errmore");
        }
    }

    private static cs1302.tracer.internal.trace.ExecutionSnapshot snapshot(int line) {
        return new cs1302.tracer.internal.trace.ExecutionSnapshot(
                List.of(new cs1302.tracer.internal.trace.ExecutionSnapshot.StackSnapshot("main", line, List.of(),
                        java.util.Optional.empty())),
                List.of(), Map.of(), new byte[0], new byte[0]);
    }

    @Test
    void snapshotCounterHonorsWriterFlushAndCloseContract() throws Exception {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            Class<?> type = Class.forName("cs1302.tracer.internal.execution.SnapshotRetention$SnapshotCounter");
            var constructor = type.getDeclaredConstructor(SnapshotRetention.class);
            constructor.setAccessible(true);
            try (java.io.Writer writer = (java.io.Writer) constructor.newInstance(
                    new SnapshotRetention(TraceLimits.unlimited(), true, session::check))) {
                writer.write("hello");
                writer.flush();
                var bytes = type.getDeclaredField("bytes");
                bytes.setAccessible(true);
                assertThat(bytes.getLong(writer)).isEqualTo(15);
            }
        }
    }

    @Test
    void completedResultLetsWatchdogExitWithoutInterruption() throws Exception {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            session.phase("trace");
            assertThat(session.result("modern", null, null).complete()).isTrue();
            var field = TraceSession.class.getDeclaredField("watchdog");
            field.setAccessible(true);
            Thread watchdog = (Thread) field.get(session);
            watchdog.join(1000);
            assertThat(watchdog.isAlive()).isFalse();
            assertThat(watchdog.isInterrupted()).isFalse();
        }
    }

    @Test
    void outputSliceTypeAdapterSerializesAndDeserializes() throws Exception {
        Class<?> adapterClass = Class.forName("cs1302.tracer.internal.execution.SnapshotRetention$OutputSliceTypeAdapter");
        var constructor = adapterClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        @SuppressWarnings("unchecked")
        com.google.gson.TypeAdapter<cs1302.tracer.internal.trace.OutputSlice> adapter = (com.google.gson.TypeAdapter<cs1302.tracer.internal.trace.OutputSlice>) constructor
                .newInstance();

        // Test read null
        try (var stringReader = new java.io.StringReader("null");
                var jsonReader = new com.google.gson.stream.JsonReader(stringReader)) {
            assertThat(adapter.read(jsonReader)).isNull();
        }

        // Test read array into OutputSlice
        try (var stringReader = new java.io.StringReader("[65, 66]");
                var jsonReader = new com.google.gson.stream.JsonReader(stringReader)) {
            var slice = adapter.read(jsonReader);
            assertThat(slice).isNotNull();
            assertThat(slice.toByteArray()).containsExactly((byte) 65, (byte) 66);
        }

        // Test write null
        java.io.StringWriter nullWriter = new java.io.StringWriter();
        try (var jsonWriter = new com.google.gson.stream.JsonWriter(nullWriter)) {
            adapter.write(jsonWriter, null);
        }
        assertThat(nullWriter.toString()).isEqualTo("null");

        // Test write non-null OutputSlice
        java.io.StringWriter sliceWriter = new java.io.StringWriter();
        try (var jsonWriter = new com.google.gson.stream.JsonWriter(sliceWriter)) {
            cs1302.tracer.internal.trace.OutputSlice slice = cs1302.tracer.internal.trace.OutputSlice.from(new byte[] { 65, 66 });
            adapter.write(jsonWriter, slice);
        }
        assertThat(sliceWriter.toString()).isEqualTo("[65,66]");
    }

    @Test
    void testIsStoppedAndExplicitOutputCounts() throws Exception {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            assertThat(session.isStopped()).isFalse();
            session.phase("trace");
            session.setCapturedOutput("hello", "world", 5L, 5L);
            TraceResult result = session.result("modern", null, null);
            assertThat(result.complete()).isTrue();
            assertThat(result.counters().get("stdoutBytes")).isEqualTo(5L);
            assertThat(result.counters().get("stderrBytes")).isEqualTo(5L);
            assertThat(result.stdout()).isEqualTo("hello");
            assertThat(result.stderr()).isEqualTo("world");
        } // try
    } // testIsStoppedAndExplicitOutputCounts

    @Test
    void testFinishOutputBranches() throws Exception {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            cs1302.tracer.internal.trace.OutputSlice s1 = cs1302.tracer.internal.trace.OutputSlice.from(new byte[] { 65 });
            cs1302.tracer.internal.trace.OutputSlice s2 = cs1302.tracer.internal.trace.OutputSlice.from(new byte[] { 66 });
            // completed is empty
            session.finishOutput(s1, s2);

            // add snapshot
            ExecutionSnapshot snap = new ExecutionSnapshot(List.of(), List.of(), Map.of(),
                    cs1302.tracer.internal.trace.OutputSlice.empty(), cs1302.tracer.internal.trace.OutputSlice.empty(), Optional.empty(),
                    "", 0);
            session.commit(snap);

            // extra == 0
            session.finishOutput(cs1302.tracer.internal.trace.OutputSlice.empty(), cs1302.tracer.internal.trace.OutputSlice.empty());

            // stdout != null, stderr == null
            session.finishOutput(s1, null);
            assertThat(session.snapshots().getLast().stdoutSlice()).isEqualTo(s1);

            // stdout == null, stderr != null
            session.finishOutput(null, s2);
            assertThat(session.snapshots().getLast().stderrSlice()).isEqualTo(s2);
        } // try

        TraceLimits limitWithRoom = new TraceLimits(0, 0, 0, 0, 0, 10_000, 0, 0);
        try (var session = new TraceSession(limitWithRoom, InspectionPolicy.TRUSTED, true)) {
            ExecutionSnapshot snap = new ExecutionSnapshot(List.of(), List.of(), Map.of(),
                    cs1302.tracer.internal.trace.OutputSlice.empty(), cs1302.tracer.internal.trace.OutputSlice.empty(), Optional.empty(),
                    "", 0);
            session.commit(snap);
            session.finishOutput(cs1302.tracer.internal.trace.OutputSlice.from(new byte[] { 65 }),
                    cs1302.tracer.internal.trace.OutputSlice.empty());
            assertThat(session.isStopped()).isFalse();
        } // try

        TraceLimits limitExceeded = new TraceLimits(0, 0, 0, 0, 0, 350, 0, 0);
        try (var session = new TraceSession(limitExceeded, InspectionPolicy.TRUSTED, true)) {
            ExecutionSnapshot snap = new ExecutionSnapshot(List.of(), List.of(), Map.of(),
                    cs1302.tracer.internal.trace.OutputSlice.empty(), cs1302.tracer.internal.trace.OutputSlice.empty(), Optional.empty(),
                    "", 0);
            session.commit(snap);
            session.finishOutput(
                    cs1302.tracer.internal.trace.OutputSlice
                            .from("0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    cs1302.tracer.internal.trace.OutputSlice.empty());

            assertThat(session.isStopped()).isTrue();
            assertThat(session.stopReason()).isEqualTo("trace_limit");
            assertThat(session.snapshots().get(0).stdoutLength()).isEqualTo(0);
        } // try
    } // testFinishOutputBranches

    @Test
    void testFinishOutputChecksCancellationBeforeBuildingResult() throws Exception {
        try (var session = new TraceSession(new TraceLimits(1, 0, 0, 0, 0, 0, 0, 0), InspectionPolicy.TRUSTED, true)) {
            var started = TraceSession.class.getDeclaredField("started");
            started.setAccessible(true);
            started.setLong(session, System.nanoTime() - 5_000_000L);
            assertThatThrownBy(() -> session.finishOutput(cs1302.tracer.internal.trace.OutputSlice.from(new byte[] { 65 }),
                    cs1302.tracer.internal.trace.OutputSlice.empty())).isInstanceOf(TraceSession.Stopped.class)
                    .hasMessage("timeout");
        } // try
    } // testFinishOutputChecksCancellationBeforeBuildingResult

    @Test
    void testAttachDestroyOnCloseFlag() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean destroyed = new java.util.concurrent.atomic.AtomicBoolean(false);
        Process proc = new Process() {
            @Override
            public java.io.OutputStream getOutputStream() {
                return java.io.OutputStream.nullOutputStream();
            }

            @Override
            public java.io.InputStream getInputStream() {
                return java.io.InputStream.nullInputStream();
            }

            @Override
            public java.io.InputStream getErrorStream() {
                return java.io.InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public void destroy() {}

            @Override
            public Process destroyForcibly() {
                destroyed.set(true);
                return this;
            } // destroyForcibly

            @Override
            public boolean isAlive() {
                return true;
            }
        };

        // destroyOnClose = false, normal close
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            session.attach(proc, false);
        } // try
        assertThat(destroyed.get()).isFalse();

        // destroyOnClose = false, but stopped with reason
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            session.attach(proc, false);
            session.stop("timeout");
            assertThat(session.isStopped()).isTrue();
        } // try
        assertThat(destroyed.get()).isTrue();
    } // testAttachDestroyOnCloseFlag

    @Test
    void materializationDetachesOutputAndPreservesLatestSnapshotAccounting() throws Exception {
        try (var output = new StreamDrainer(new java.io.ByteArrayInputStream(new byte[] { 65, 66 }));
                var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, false)) {
            output.waitForEof(1000);
            session.materializeSnapshots();
            for (int line : new int[] { 1, 2 }) {
                var snap = snapshot(line);
                session.commit(new ExecutionSnapshot(snap.stack(), List.of(), Map.of(),
                        OutputSlice.from(output, 0, line), OutputSlice.empty(), Optional.empty(), "", 0));
            }
            session.materializeSnapshots();
            output.reset();
            assertThat(session.snapshots().getFirst().stdoutSlice().asUtf8String()).isEqualTo("A");
            assertThat(session.snapshots().getLast().stdoutSlice().asUtf8String()).isEqualTo("AB");
            var detached = session.snapshots();
            session.materializeSnapshots();
            assertThat(session.snapshots().getFirst()).isSameAs(detached.getFirst());
            session.commit(snapshot(1));
            assertThat(session.snapshots()).hasSize(2);
            assertThat(session.snapshots().getFirst()).isSameAs(detached.getLast());
            session.materializeSnapshots(new byte[] { 65, 66 }, new byte[0]);
            assertThat(session.snapshots().getLast().stdoutLength()).isZero();
        }
    }

    @Test
    void finalizingStdoutWithoutStderrKeepsCapturedErrors() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            session.commit(new ExecutionSnapshot(List.of(), List.of(), Map.of(), new byte[0], new byte[] { 66 }));
            session.finishOutput(OutputSlice.from(new byte[] { 65 }), null);
            assertThat(session.snapshots().getLast().stdout()).containsExactly((byte) 65);
            assertThat(session.snapshots().getLast().stderr()).containsExactly((byte) 66);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 100 })
    void trailingOutputRespectsThePerSnapshotBudget(int outputBytes) {
        var limits = new TraceLimits(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1000);
        try (var session = new TraceSession(limits, InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            session.commit(new ExecutionSnapshot(List.of(), List.of(), Map.of(), new byte[0], new byte[0]));
            session.finishOutput(OutputSlice.from(new byte[outputBytes]), OutputSlice.empty());
            if (outputBytes == 1) {
                assertThat(session.isStopped()).isFalse();
                assertThat(session.snapshots().getLast().stdoutLength()).isEqualTo(1);
            } else {
                assertThat(session.stopReason()).isEqualTo("snapshot_byte_limit");
                assertThat(session.snapshots().getLast().stdoutLength()).isZero();
            }
        }
    }

    @Test
    void traceLimitKeepsTargetedOutputAtItsCanonicalPrefixes() {
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
            var first = snapshot(1);
            var last = snapshot(2).withOutput(cs1302.tracer.internal.trace.OutputSlice.from(new byte[] {65}),
                    cs1302.tracer.internal.trace.OutputSlice.empty());
            session.commit(first);
            session.commit(last);
            assertThat(session.targetedSnapshots().getFirst().stdout()).containsExactly((byte) 65);
            assertThat(session.snapshots()).containsExactly(first, last);
            session.stop("trace_limit");
            assertThat(session.targetedSnapshots()).containsExactly(first, last);
        }
    }
}
