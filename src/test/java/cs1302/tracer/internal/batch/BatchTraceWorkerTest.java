package cs1302.tracer.internal.batch;

import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.SlowGuestExit;
import cs1302.tracer.internal.model.modern.Trace;
import cs1302.tracer.internal.model.pytutor.PyTutorTrace;
import cs1302.tracer.internal.serialize.PyTutorSerializer;
import cs1302.tracer.internal.trace.PersistentGuestSession;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for BatchTraceWorker lifecycle and execution.
 */
class BatchTraceWorkerTest {

    @ParameterizedTest(name = "multithread={0}, objectIdLimit={1}")
    @CsvSource({ "false, 9223372036854775807", "true, 9223372036854775807", "false, 1" })
    @DisplayName("Batch worker launches a nested main by binary name across consecutive jobs (issue #87)")
    void nestedMainCompletesAcrossConsecutiveJobs(boolean multithread, long objectIdLimit) {
        String body = """

                public class Outer {
                    static class Inner {
                        public static void main(String[] args) {
                            int x = 5;
                            System.out.println(x);
                        }
                    }
                }
                """;
        try (var worker = new BatchTraceWorker(10, PersistentGuestSession::create, objectIdLimit)) {
            // Single-thread jobs share one reusable guest (or, with an object-ID limit of 1, get a new one per job) that runs both names in turn, so each job's main-exit
            // filter must use its own class. Multithread jobs each get a dedicated guest.
            for (String firstLine : List.of("package cs1302.demo;", "// default package", "package cs1302.demo;")) {
                var request = new BatchJobRequest("nested", firstLine + body, "modern", null, List.of(), false, false,
                        false, false, false, "fqn", TraceLimits.unlimited(), null, multithread);
                var result = worker.execute(request).result();
                assertThat(result.status()).as(String.valueOf(result.diagnostics())).isEqualTo("completed");
                assertThat(result.complete()).isTrue();
                assertThat(result.stdout()).isEqualTo("5" + System.lineSeparator());
                var steps = ((cs1302.tracer.internal.model.modern.Trace) result.trace()).steps();
                var exits = multithread ? steps.stream().filter(step -> step.event().equals("main_exit")).toList()
                        : steps;
                assertThat(exits).singleElement().satisfies(exit -> {
                    assertThat(exit.line()).isEqualTo(7);
                    assertThat(exit.method()).isEqualTo("main");
                    assertThat(exit.stdout()).isEqualTo("5" + System.lineSeparator());
                });
            } // for
        } // try
    } // nestedMainCompletesAcrossConsecutiveJobs

    @ParameterizedTest(name = "multithread={0}, objectIdLimit={1}")
    @CsvSource({ "false, 9223372036854775807", "true, 9223372036854775807", "false, 1" })
    void inputObservationIsIsolatedAcrossJobsAndCountsOnlyLogicalStandardInput(boolean multithread,
            long objectIdLimit) {
        String source = """
                public class InputJob {
                    public static void main(String[] args) throws Exception {
                        String unrelated = new java.util.Scanner("decoy").nextLine();
                        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                        String line = reader.readLine();
                        System.out.println(line);
                    }
                }
                """;
        try (var worker = new BatchTraceWorker(10, PersistentGuestSession::create, objectIdLimit)) {
            for (String prefix : List.of("éx\n", "猫\n")) {
                var request = new BatchJobRequest("input", source, "modern", prefix + "remaining", null,
                        true, false, false, false, false, "fqn", TraceLimits.unlimited(), null, multithread);
                var result = worker.execute(request).result();
                assertThat(result.status()).isEqualTo("completed");
                var trace = (cs1302.tracer.internal.model.modern.Trace) result.trace();
                assertThat(trace.steps()).isNotEmpty();
                assertThat(trace.steps().getFirst().stdinOffset()).isZero();
                assertThat(trace.steps().getLast().stdinConsumed()).isEqualTo(prefix);
                assertThat(trace.steps().getLast().stdinOffset()).isEqualTo(prefix.length());
                assertThat(trace.steps().stream().filter(step -> step.line() >= 3 && step.line() <= 5))
                        .isNotEmpty().allSatisfy(step -> assertThat(step.stdinOffset()).isZero());
            }
        }
    }

    private static final String MULTI_FILE_SOURCE = """
            // --- A.java ---
            public class A {
                public static int foo() {
                    int x = 1;
                    return x;
                }
            }
            // --- B.java ---
            public class B {
                public static void main(String[] args) {
                    int y = A.foo();
                    System.out.println(y);
                }
            }
            """;

    private static final String PACKAGE_SOURCE = """
            package com.example;
            public class Packaged {
                public static void main(String[] args) {
                    int val = 100;
                }
            }
            """;

    private static final String EXISTING_PACKAGE_SOURCE = """
            package cs1302.tracer.internal;
            public class DummyPackaged {
                public static void main(String[] args) {
                    int x = 42;
                }
            }
            """;

    private static final String SYSTEM_EXIT_SOURCE = """
            public class ExitProg {
                public static void main(String[] args) {
                    System.exit(0);
                }
            }
            """;

    private static final String LOOP_SOURCE = """
            public class LoopProg {
                public static void main(String[] args) {
                    for (int i = 0; i < 2; i++) {
                        int x = 42;
                    }
                }
            }
            """;

    private static final String BASIC_SOURCE = """
            public class BasicBatch {
                public static void main(String[] args) {
                    int val = 42;
                    String text = "test";
                    System.out.println(text + ":" + val);
                }
            }
            """;

    private static final String EXCEPTION_SOURCE = """
            public class BadBatch {
                public static void main(String[] args) {
                    int a = 1 / 0;
                }
            }
            """;

    private static final String INSTANCE_MAIN_WITHOUT_NOARG_CTOR = """
            public class NeedsCtorArg {
                private final int value;
                public NeedsCtorArg(int value) {
                    this.value = value;
                }
                void main() {
                    System.out.println(value);
                }
            }
            """;

    private static final String INVALID_SYNTAX = """
            public class BadSyntax {
                invalid syntax here
            }
            """;

    @Test
    @DisplayName("Worker executes valid job producing PyTutor trace")
    void testWorkerExecutesPyTutor() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-1", BASIC_SOURCE, "pytutor", null, List.of("5"), false,
                    false, false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-1");
            assertThat(resp.result().complete()).isTrue();
            assertThat(resp.result().status()).isEqualTo("completed");
            assertThat(resp.result().trace()).isNotNull();
        } // try
    } // testWorkerExecutesPyTutor

    @Test
    @DisplayName("Worker executes valid job with Modern format, all breakpoints, and flags")
    void testWorkerExecutesModernAllBreakpoints() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-2", BASIC_SOURCE, "modern", null, List.of("4", "5"), true,
                    false, true, true, true, "simple", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-2");
            assertThat(resp.result().complete()).isTrue();
            assertThat(resp.result().status()).isEqualTo("completed");
        } // try
    } // testWorkerExecutesModernAllBreakpoints

    @Test
    @DisplayName("Worker preserves completed snapshots when a snapshot limit stops tracing")
    void testWorkerPreservesPartialTraceAtSnapshotLimit() {
        TraceLimits limits = new TraceLimits(0, 1, 0, 0, 0, 0, 0, 0);
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-partial", LOOP_SOURCE, "modern", null, List.of("4", "5"),
                    true, false, false, false, false, "fqn", limits, null);
            BatchJobResponse resp = worker.execute(req);

            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().stopReason()).isEqualTo("snapshot_limit");
            assertThat(resp.result().trace()).isNotNull();
            assertThat(resp.result().counters().get("snapshotsRetained")).isEqualTo(1L);
        } // try
    } // testWorkerPreservesPartialTraceAtSnapshotLimit

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void targetedEnvelopesReduceInCaptureOrderOnSuccessAndFailure(String format) {
        String root = format.equals("modern") ? "steps" : "trace";
        String source = """
                public class RepeatedCalls {
                    static void visit(int i) {
                        int x = i;
                    }
                    public static void main(String[] args) {
                        for (int i = 0; i < 3; i++) {
                            visit(i);
                        }
                    }
                }
                """;
        try (BatchTraceWorker worker = new BatchTraceWorker(20)) {
            for (boolean accumulate : List.of(false, true)) {
                for (boolean limited : List.of(false, true)) {
                    TraceLimits limits = new TraceLimits(0, limited ? 4 : 0, 0, 0, 0, 0, 0, 0);
                    BatchJobResponse response = worker.execute(new BatchJobRequest("targeted", source, format, null,
                            List.of("3", "7"), false, accumulate, false, false, false, "fqn", limits, null));
                    assertThat(response.result().complete()).isEqualTo(!limited);
                    assertThat(response.result().stopReason()).isEqualTo(limited ? "snapshot_limit" : null);
                    var payload = PyTutorSerializer.getGson(false).toJsonTree(response.result().trace())
                            .getAsJsonObject();
                    assertThat(payload.has(root)).isTrue();
                    List<Integer> lines = new java.util.ArrayList<>();
                    payload.getAsJsonArray(root)
                            .forEach(step -> lines.add(step.getAsJsonObject().get("line").getAsInt()));
                    assertThat(lines).containsExactlyElementsOf(
                            accumulate ? (limited ? List.of(7, 3, 7, 3) : List.of(7, 3, 7, 3, 7, 3)) : List.of(7, 3));
                    if (!limited) {
                        assertThat(response.result().phase()).isEqualTo("serialize");
                    } // if
                } // for
            } // for
        } // try
    } // targetedEnvelopesReduceInCaptureOrderOnSuccessAndFailure

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void everyBatchModeUsesASequenceRoot(String format) {
        String root = format.equals("modern") ? "steps" : "trace";
        try (BatchTraceWorker worker = new BatchTraceWorker(10)) {
            for (boolean chronological : List.of(false, true)) {
                for (List<String> breakpoints : java.util.Arrays.asList(null, List.of("4", "5"))) {
                    BatchJobResponse response = worker.execute(new BatchJobRequest("schema", BASIC_SOURCE, format, null,
                            breakpoints, chronological, false, false, false, false, "fqn", null, null));
                    assertThat(response.result().complete()).isTrue();
                    assertThat(response.result().phase()).isEqualTo("serialize");
                    var payload = PyTutorSerializer.getGson(false).toJsonTree(response.result().trace())
                            .getAsJsonObject();
                    assertThat(payload.has(root)).isTrue();
                    assertThat(payload.getAsJsonArray(root).isEmpty()).isFalse();
                    if (!chronological) {
                        payload.getAsJsonArray(root)
                                .forEach(step -> assertThat(step.getAsJsonObject().get("stdout").getAsString())
                                        .isEqualTo("test:42\n"));
                    } // if
                } // for
            } // for
        } // try
    } // everyBatchModeUsesASequenceRoot

    @Test
    void closingGuestPrintStreamsDoesNotLoseLaterOutput() {
        String source = """
                public class CloseStreams {
                    public static void main(String[] args) {
                        System.out.print("before");
                        System.err.print("before");
                        System.out.close();
                        System.err.close();
                        System.out.print("after");
                        System.err.print("after");
                    }
                }
                """;
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            for (int job = 0; job < 2; job++) {
                BatchJobResponse response = worker.execute(new BatchJobRequest("close-" + job, source, "modern", null,
                        null, false, false, false, false, false, "fqn", null, null));
                assertThat(response.result().complete()).isTrue();
                assertThat(response.result().stdout()).isEqualTo("beforeafter");
                assertThat(response.result().stderr()).isEqualTo("beforeafter");
            } // for
        } // try
    } // closingGuestPrintStreamsDoesNotLoseLaterOutput

    @Test
    @DisplayName("Worker captures single main-exit snapshot when breakpoints empty and allBreakpoints false")
    void testWorkerEmptyBreakpointsCapturesMainExit() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-3", BASIC_SOURCE, "pytutor", null, List.of(), false, false,
                    false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-3");
            assertThat(resp.result().complete()).as("diagnostics=%s", resp.result().diagnostics()).isTrue();
            assertThat(resp.result().trace()).isInstanceOfSatisfying(PyTutorTrace.class, trace -> {
                assertThat(trace.trace()).singleElement().satisfies(step -> {
                    assertThat(step.line()).isEqualTo(6);
                    assertThat(step.funcName()).isEqualTo("main");
                    assertThat(step.stdout()).isEqualToNormalizingNewlines("test:42\n");
                });
            });
        } // try
    } // testWorkerEmptyBreakpointsCapturesMainExit

    @Test
    @DisplayName("Worker rejects empty source code")
    void testWorkerRejectsEmptySource() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            TraceLimits customLimits = TraceLimits.instructorDefaults();
            BatchJobRequest req = new BatchJobRequest("job-empty", "   ", "pytutor", null, List.of("1"), false, false,
                    false, false, false, "fqn", customLimits, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-empty");
            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().status()).isEqualTo("failed");
            assertThat(resp.result().phase()).isEqualTo("source");
            assertThat(resp.result().limits()).isEqualTo(customLimits);
        } // try
    } // testWorkerRejectsEmptySource

    @Test
    @DisplayName("Worker rejects null source code")
    void testWorkerRejectsNullSource() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            TraceLimits customLimits = TraceLimits.instructorDefaults();
            BatchJobRequest req = new BatchJobRequest("job-null", null, "pytutor", null, List.of("1"), false, false,
                    false, false, false, "fqn", customLimits, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-null");
            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().status()).isEqualTo("failed");
            assertThat(resp.result().phase()).isEqualTo("source");
            assertThat(resp.result().limits()).isEqualTo(customLimits);
        } // try
    } // testWorkerRejectsNullSource

    @Test
    @DisplayName("Worker handles compilation failure gracefully")
    void testWorkerCompilationFailure() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-bad", INVALID_SYNTAX, "pytutor", null, List.of("1"), false,
                    false, false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-bad");
            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().status()).isEqualTo("failed");
        } // try
    } // testWorkerCompilationFailure

    @Test
    @DisplayName("Worker recycles session when maxJobsPerWorker threshold is reached")
    void testWorkerRecycling() {
        try (BatchTraceWorker worker = new BatchTraceWorker(1)) {
            BatchJobRequest req1 = new BatchJobRequest("job-rec-1", BASIC_SOURCE, "pytutor", null, List.of("5"), false,
                    false, false, false, false, "fqn", null, null);
            BatchJobResponse resp1 = worker.execute(req1);
            assertThat(resp1.result().complete()).isTrue();

            BatchJobRequest req2 = new BatchJobRequest("job-rec-2", BASIC_SOURCE, "pytutor", null, List.of("5"), false,
                    false, false, false, false, "fqn", null, null);
            BatchJobResponse resp2 = worker.execute(req2);
            assertThat(resp2.result().complete()).isTrue();
        } // try
    } // testWorkerRecycling

    @Test
    @DisplayName("Worker handles guest program throwing unhandled exception")
    void testWorkerHandlesGuestException() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-ex", EXCEPTION_SOURCE, "pytutor", null, List.of("4"), false,
                    false, false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-ex");
            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().status()).isEqualTo("failed");
            assertThat(resp.result().stopReason()).isEqualTo("guest_exception");
        } // try
    } // testWorkerHandlesGuestException

    @Test
    @DisplayName("Worker handles packaged source and explicit inspection policy")
    void testWorkerPackagedAndInspection() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-pkg", PACKAGE_SOURCE, "pytutor", null, List.of("4"), false,
                    false, false, false, false, "fqn", null, cs1302.tracer.api.InspectionPolicy.FIELDS);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.result().complete()).isTrue();
        } // try
    } // testWorkerPackagedAndInspection

    @Test
    @DisplayName("Worker handles explicit TRUSTED inspection policy")
    void testWorkerTrustedInspection() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-trusted", BASIC_SOURCE, "pytutor", null, List.of("5"), false,
                    false, false, false, false, "fqn", null, cs1302.tracer.api.InspectionPolicy.TRUSTED);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.result().complete()).isTrue();
        } // try
    } // testWorkerTrustedInspection

    @Test
    @DisplayName("Worker handles case where no snapshots are captured without throwing NoSuchElementException")
    void testWorkerEmptySnapshots() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-empty-snap", BASIC_SOURCE, "pytutor", null, List.of("999"),
                    false, false, false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.id()).isEqualTo("job-empty-snap");
            assertThat(resp.result().complete()).isTrue();
        } // try
    } // testWorkerEmptySnapshots

    @Test
    @DisplayName("Worker handles packaged source with default TRUSTED inspection policy")
    void testWorkerPackagedTrusted() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-pkg-trusted", EXISTING_PACKAGE_SOURCE, "pytutor", null,
                    List.of("4"), false, false, false, false, false, "fqn", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.result().complete()).isTrue();
        } // try
    } // testWorkerPackagedTrusted

    @Test
    @DisplayName("Worker handles InterruptedException during execution")
    void testWorkerInterrupted() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-int", BASIC_SOURCE, "pytutor", null, List.of("5"), false,
                    false, false, false, false, "fqn", null, null);
            Thread.currentThread().interrupt();
            BatchJobResponse resp = worker.execute(req);
            assertThat(Thread.interrupted()).isTrue();
            assertThat(resp.result().complete()).isFalse();
        } // try
    } // testWorkerInterrupted

    @Test
    @DisplayName("restoreInterruptIfInterrupted correctly restores interrupt for interruption exceptions")
    void testRestoreInterruptIfInterrupted() {
        BatchTraceWorker.restoreInterruptIfInterrupted(new InterruptedException());
        assertThat(Thread.interrupted()).isTrue();

        BatchTraceWorker.restoreInterruptIfInterrupted(new java.io.InterruptedIOException());
        assertThat(Thread.interrupted()).isTrue();

        BatchTraceWorker.restoreInterruptIfInterrupted(new RuntimeException());
        assertThat(Thread.interrupted()).isFalse();
    } // testRestoreInterruptIfInterrupted

    @Test
    @DisplayName("execute rejects null request")
    void testExecuteNullRequest() {
        try (var worker = new BatchTraceWorker(10)) {
            assertThatThrownBy(() -> worker.execute(null)).isInstanceOf(IllegalArgumentException.class);
        } // try
    } // testExecuteNullRequest

    @Test
    @DisplayName("Worker returns validation failure response for invalid format or typeStyle")
    void testWorkerValidationFailure() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest badFmtReq = new BatchJobRequest("bad-fmt", BASIC_SOURCE, "invalid_fmt", null, List.of("5"),
                    false, false, false, false, false, "fqn", null, null);
            BatchJobResponse resp1 = worker.execute(badFmtReq);
            assertThat(resp1.result().status()).isEqualTo("failed");
            assertThat(resp1.result().phase()).isEqualTo("validation");
            assertThat(resp1.result().limits()).isEqualTo(TraceLimits.unlimited());

            BatchJobRequest badTsReq = new BatchJobRequest("bad-ts", BASIC_SOURCE, "modern", null, List.of("5"), false,
                    false, false, false, false, "invalid_ts", null, null);
            BatchJobResponse resp2 = worker.execute(badTsReq);
            assertThat(resp2.result().status()).isEqualTo("failed");
            assertThat(resp2.result().phase()).isEqualTo("validation");
            assertThat(resp2.result().format()).isEqualTo("modern");
            assertThat(resp2.result().limits()).isEqualTo(TraceLimits.unlimited());
        } // try
    } // testWorkerValidationFailure

    @Test
    @DisplayName("Worker preserves snapshot list when multiple files hit the same line")
    void testWorkerMultiFileSameLinePreserved() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            // Modern format
            BatchJobRequest reqMod = new BatchJobRequest("mf-mod", MULTI_FILE_SOURCE, "modern", null, List.of("4"),
                    false, false, false, false, false, "simple", null, null);
            BatchJobResponse respMod = worker.execute(reqMod);
            assertThat(respMod.result().complete()).as("diagnostics=%s", respMod.result().diagnostics()).isTrue();
            assertThat(respMod.result().trace()).isInstanceOfSatisfying(Trace.class, trace -> {
                assertThat(trace.steps()).hasSize(2);
                assertThat(trace.steps().get(0)).satisfies(step -> {
                    assertThat(step.file()).isEqualTo("A.java");
                    assertThat(step.line()).isEqualTo(4);
                    assertThat(step.method()).isEqualTo("foo");
                });
                assertThat(trace.steps().get(1)).satisfies(step -> {
                    assertThat(step.file()).isEqualTo("B.java");
                    assertThat(step.line()).isEqualTo(4);
                    assertThat(step.method()).isEqualTo("main");
                });
            });

            // PyTutor format
            BatchJobRequest reqPy = new BatchJobRequest("mf-py", MULTI_FILE_SOURCE, "pytutor", null, List.of("4"),
                    false, false, false, false, false, "fqn", null, null);
            BatchJobResponse respPy = worker.execute(reqPy);
            assertThat(respPy.result().complete()).as("diagnostics=%s", respPy.result().diagnostics()).isTrue();
            assertThat(respPy.result().trace()).isInstanceOfSatisfying(PyTutorTrace.class, trace -> {
                assertThat(trace.trace()).hasSize(2);
                assertThat(trace.trace().get(0)).satisfies(step -> {
                    assertThat(step.file()).isEqualTo("A.java");
                    assertThat(step.line()).isEqualTo(4);
                    assertThat(step.funcName()).isEqualTo("foo");
                });
                assertThat(trace.trace().get(1)).satisfies(step -> {
                    assertThat(step.file()).isEqualTo("B.java");
                    assertThat(step.line()).isEqualTo(4);
                    assertThat(step.funcName()).isEqualTo("main");
                });
            });
        } // try
    } // testWorkerMultiFileSameLinePreserved

    @Test
    @DisplayName("Worker executes single snapshot trace when breakpoints is null and guest exits early")
    void testWorkerSingleSnapshotEarlyExit() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest reqMod = new BatchJobRequest("exit-single-mod", SYSTEM_EXIT_SOURCE, "modern", null, null,
                    false, false, false, false, false, "simple", null, null);
            BatchJobResponse respMod = worker.execute(reqMod);
            assertThat(respMod.id()).isEqualTo("exit-single-mod");
            assertThat(respMod.result().complete()).isFalse();
            assertThat(respMod.result().stopReason()).isEqualTo("guest_exit");

            BatchJobRequest reqPy = new BatchJobRequest("exit-single-py", SYSTEM_EXIT_SOURCE, "pytutor", null, null,
                    false, false, false, false, false, "fqn", null, null);
            BatchJobResponse respPy = worker.execute(reqPy);
            assertThat(respPy.id()).isEqualTo("exit-single-py");
            assertThat(respPy.result().complete()).isFalse();
            assertThat(respPy.result().stopReason()).isEqualTo("guest_exit");
        } // try
    } // testWorkerSingleSnapshotEarlyExit

    @Test
    @DisplayName("Worker reports harness launch failures instead of empty success")
    void testWorkerReportsHarnessLaunchFailure() {
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest req = new BatchJobRequest("job-harness-failure", INSTANCE_MAIN_WITHOUT_NOARG_CTOR, "modern",
                    null, null, false, false, false, false, false, "simple", null, null);
            BatchJobResponse resp = worker.execute(req);
            assertThat(resp.result().complete()).isFalse();
            assertThat(resp.result().stopReason()).isEqualTo("tracer_error");
            assertThat(resp.result().diagnostics()).anyMatch(d -> d.contains("NoSuchMethodException"));
        } // try
    } // testWorkerReportsHarnessLaunchFailure

    @Test
    void dedicatedJobWithoutADeadlineReportsASlowGuestsOwnExitStatus() {
        // Regression for #73: omitted batch limits set no deadline. The next single-stack job uses a reusable guest.
        try (BatchTraceWorker worker = new BatchTraceWorker(5)) {
            BatchJobRequest dedicated = new BatchJobRequest("slow-exit", SlowGuestExit.program(0), "modern", null,
                    null, false, false, false, false, false, "simple", null, null, true);
            var result = worker.execute(dedicated).result();
            assertThat(result.status()).as("result=%s", result).isEqualTo("completed");
            assertThat(result.counters()).containsEntry("guestExitCode", 0L);
            BatchJobRequest reusable = new BatchJobRequest("next", BASIC_SOURCE, "pytutor", null, null, false, false,
                    false, false, false, "fqn", null, null);
            var next = worker.execute(reusable).result();
            assertThat(next.complete()).as("result=%s", next).isTrue();
            assertThat(next.counters()).doesNotContainKey("guestExitCode");
        } // try
    } // dedicatedJobWithoutADeadlineReportsASlowGuestsOwnExitStatus

    @Test
    void startupDeathIsReportedAndAReplacementCanRun() throws Exception {
        var dead = PersistentGuestSession.create();
        dead.close();
        var launches = new java.util.concurrent.atomic.AtomicInteger();
        try (var worker = new BatchTraceWorker(5,
                () -> launches.getAndIncrement() == 0 ? dead : PersistentGuestSession.create())) {
            var request = request(BASIC_SOURCE, false);
            var failed = worker.execute(request).result();
            assertThat(failed.status()).isEqualTo("failed");
            assertThat(failed.diagnostics()).anyMatch(d -> d.contains("terminated during startup"));
            assertThat(worker.execute(request).result().complete()).isTrue();
            assertThat(launches.get()).isEqualTo(2);
        }
    }

    @Test
    void sourceAnalysisTimeoutReplacesReusableGuestAndAllowsNextJobToComplete() throws Exception {
        StringBuilder source = new StringBuilder();
        source.append("import java.util.List;\n");
        source.append("import java.util.function.Function;\n");
        source.append("public class HeavyBatch {\n");
        source.append("    public static void main(String[] args) { int x = 1; }\n");
        for (int i = 0; i < 150; i++) {
            source.append("    static class Nested").append(i).append("<T extends Comparable<T>> {\n");
            source.append("        private static final Function<String, Integer> LEN = s -> s.length();\n");
            for (int m = 0; m < 8; m++) {
                source.append("        public List<T> id").append(m).append("(List<T> values) {\n");
                source.append("            Function<T, String> fmt = v -> String.valueOf(v);\n");
                source.append("            return values;\n");
                source.append("        }\n");
            } // for
            source.append("    }\n");
        } // for
        source.append("}\n");
        String heavySource = source.toString();

        // Warm JIT and calibrate warm SourceAnalysis duration so the deadline always fires inside source analysis.
        long warmMs;
        try (var prepared = cs1302.tracer.internal.SourcePreparation.prepare(heavySource, java.util.Optional.empty(),
                cs1302.tracer.internal.SourcePreparation.Discovery.SUBMITTED_ONLY,
                cs1302.tracer.api.TraceClassPath.empty())) {
            cs1302.tracer.internal.trace.SourceAnalysis.from(prepared.units());
            long start = System.nanoTime();
            cs1302.tracer.internal.trace.SourceAnalysis.from(prepared.units());
            warmMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        } // try
        long timeoutMs = Math.max(15L, Math.min(100L, warmMs / 4L));
        TraceLimits limits = TraceLimits.unlimited().toBuilder().timeoutMillis(timeoutMs).build();

        var launches = new java.util.concurrent.atomic.AtomicInteger();
        try (var worker = new BatchTraceWorker(5, () -> {
            launches.incrementAndGet();
            return PersistentGuestSession.create();
        })) {
            // allBreakpoints=false avoids BreakpointReader inside the deadline and exercises traceWithSpecs.
            var firstReq = new BatchJobRequest("sat-1", heavySource, "pytutor", null, List.of(), false, false, false,
                    false, false, "fqn", limits, null);
            var first = worker.execute(firstReq).result();
            assertThat(first.status()).as("diagnostics=%s", first.diagnostics()).isEqualTo("stopped");
            assertThat(first.stopReason()).isEqualTo("source_analysis_timeout");
            assertThat(first.phase()).isEqualTo("trace");
            assertThat(first.complete()).isFalse();
            assertThat(first.diagnostics()).anySatisfy(note -> assertThat(note).contains("source analysis"));
            assertThat(first.counters()).containsEntry("stdoutBytes", 0L).containsEntry("stderrBytes", 0L);
            assertThat(launches.get()).isEqualTo(1);

            var secondReq = new BatchJobRequest("sat-2", BASIC_SOURCE, "pytutor", null, List.of(), false, false, false,
                    false, false, "fqn", TraceLimits.unlimited(), null);
            var second = worker.execute(secondReq).result();
            assertThat(second.complete()).as("diagnostics=%s", second.diagnostics()).isTrue();
            assertThat(second.status()).isEqualTo("completed");
            assertThat(launches.get()).isEqualTo(2);
        } // try
    } // sourceAnalysisTimeoutReplacesReusableGuestAndAllowsNextJobToComplete

    private static BatchJobRequest request(String source, boolean allBreakpoints) {
        return new BatchJobRequest("coverage-job", source, "modern", null, null, allBreakpoints, false, false, false,
                false, "fqn", TraceLimits.unlimited(), null);
    }

} // BatchTraceWorkerTest
