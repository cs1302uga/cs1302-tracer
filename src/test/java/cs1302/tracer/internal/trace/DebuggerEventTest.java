package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.*;
import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import com.sun.jdi.*;
import com.sun.jdi.event.*;
import cs1302.tracer.internal.CompilationHelper.CompilationResult;
import java.util.*;
import org.junit.jupiter.api.Test;

class DebuggerEventTest {
    static Object call(String name, Class<?>[] signature, Object... args) throws Exception {
        var method = DebugTraceHelper.class.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        try {
            return method.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    static Object captureCall(String name, Class<?>[] signature, Object... args) throws Exception {
        var method = SnapshotCapture.class.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        try {
            return method.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private static com.sun.jdi.Method mainMethod(String signature) {
        return mirror(com.sun.jdi.Method.class, Map.of("name", "main", "signature", signature, "isPrivate", false,
                "argumentTypes", List.of(), "declaringType", mirror(ReferenceType.class, Map.of("name", "C"))));
    }

    private static Location location(String owner) {
        return mirror(Location.class, Map.of("declaringType", mirror(ReferenceType.class, Map.of("name", owner)),
                "method", mainMethod("()V"), "lineNumber", 1, "sourcePath", "C.java"));
    }

    private static ThreadReference thread() {
        var frame = mirror(StackFrame.class, Map.of("location", location("C"), "visibleVariables", List.of()));
        return mirror(ThreadReference.class,
                Map.of("uniqueID", 1L, "frames", List.of(frame), "frameCount", 1, "frame", frame));
    }

    private static VirtualMachine vm(List<Event> events) {
        var set = mirror(EventSet.class, Map.of("iterator", events.iterator()));
        return mirror(VirtualMachine.class,
                Map.of("classesByName", List.of(), "eventQueue", mirror(EventQueue.class, Map.of("remove", set))));
    }

    @Test
    void eventLoopsIgnoreForeignEventsAndStopOnDisconnect() throws Exception {
        var foreign = mirror(ReferenceType.class, Map.of("name", "Foreign"));
        for (boolean chronological : List.of(false, true)) {
            var events = List.<Event>of(mirror(ClassPrepareEvent.class, Map.of("referenceType", foreign)),
                    mirror(BreakpointEvent.class, Map.of("location", location("Foreign"))),
                    mirror(MethodExitEvent.class, Map.of("method", mainMethod("(I)V"))),
                    mirror(ExceptionEvent.class, Map.of()),
                    mirror(ExceptionEvent.class, Map.of("location", location("Foreign"))),
                    mirror(ModificationWatchpointEvent.class,
                            Map.of("request", mirror(com.sun.jdi.request.ModificationWatchpointRequest.class, Map.of()))),
                    mirror(VMStartEvent.class, Map.of()), mirror(VMDisconnectEvent.class, Map.of()));
            if (chronological) {
                List<ExecutionSnapshot> snapshots = new ArrayList<>();
                runLoop(vm(events), snapshots, false, null);
                assertThat(snapshots).isEmpty();
            } else {
                Map<Integer, List<ExecutionSnapshot>> snapshots = new HashMap<>();
                runLoop(vm(events), snapshots, false, null);
                assertThat(snapshots).isEmpty();
            }
        }
    }

    private static void runLoop(VirtualMachine vm, List<ExecutionSnapshot> snapshots, boolean mainExit,
            InputObservation input) throws Exception {
        try (StreamDrainer out = new StreamDrainer(java.io.InputStream.nullInputStream());
                StreamDrainer err = new StreamDrainer(java.io.InputStream.nullInputStream())) {
            out.waitForEof(1000);
            err.waitForEof(1000);
            DebugTraceHelper.processChronologicalEventLoop(vm, new CompilationResult(null, Set.of("C"), "C"),
                    List.of(), SourceAnalysis.from(List.of()), snapshots, new HashSet<>(), out, err, mainExit,
                    input == null ? new InputObservation("") : input);
        }
    }

    private static void runLoop(VirtualMachine vm, Map<Integer, List<ExecutionSnapshot>> snapshots, boolean mainExit,
            InputObservation input) throws Exception {
        try (StreamDrainer out = new StreamDrainer(java.io.InputStream.nullInputStream());
                StreamDrainer err = new StreamDrainer(java.io.InputStream.nullInputStream())) {
            out.waitForEof(1000);
            err.waitForEof(1000);
            DebugTraceHelper.processBreakpointsEventLoop(vm, new CompilationResult(null, Set.of("C"), "C"),
                    List.of(), SourceAnalysis.from(List.of()), snapshots, new HashSet<>(), out, err, mainExit,
                    input == null ? new InputObservation("") : input);
        }
    }

    /** Runs one loop over the events with the given class set and returns how many final or chronological states it kept. */
    private static int runScoped(boolean chronological, List<Event> events, HashSet<ReferenceType> loaded)
            throws Exception {
        try (StreamDrainer out = new StreamDrainer(java.io.InputStream.nullInputStream());
                StreamDrainer err = new StreamDrainer(java.io.InputStream.nullInputStream())) {
            out.waitForEof(1000);
            err.waitForEof(1000);
            var result = new CompilationResult(null, Set.of("C"), "C");
            if (chronological) {
                List<ExecutionSnapshot> snapshots = new ArrayList<>();
                DebugTraceHelper.processChronologicalEventLoop(vm(events), result, List.of(),
                        SourceAnalysis.from(List.of()), snapshots, loaded, out, err, true, new InputObservation(""));
                return snapshots.size();
            } // if
            Map<Integer, List<ExecutionSnapshot>> snapshots = new HashMap<>();
            DebugTraceHelper.processBreakpointsEventLoop(vm(events), result, List.of(), SourceAnalysis.from(List.of()),
                    snapshots, loaded, out, err, true, new InputObservation(""));
            return snapshots.size();
        } // try
    }

    @Test
    void dedicatedLoopsAdmitOnlyTheFirstSubmittedLoader() throws Exception {
        var jobLoader = mirror(ClassLoaderReference.class, Map.of());
        var otherLoader = mirror(ClassLoaderReference.class, Map.of());
        var own = mirror(ReferenceType.class, Map.of("name", "C", "classLoader", jobLoader, "fields", List.of()));
        var copy = mirror(ReferenceType.class, Map.of("name", "C", "classLoader", otherLoader, "fields", List.of()));
        var thread = thread();
        java.util.function.Function<ReferenceType, Event> mainExit = owner -> mirror(MethodExitEvent.class,
                Map.of("thread", thread, "method", mirror(com.sun.jdi.Method.class, Map.of("name", "main",
                        "signature", "()V", "isPrivate", false, "declaringType", owner))));
        Event prepareOwn = mirror(ClassPrepareEvent.class, Map.of("referenceType", own));
        Event prepareCopy = mirror(ClassPrepareEvent.class, Map.of("referenceType", copy));
        Event stop = mirror(VMDisconnectEvent.class, Map.of());
        for (boolean chronological : List.of(false, true)) {
            var loaded = new HashSet<ReferenceType>();
            assertThat(runScoped(chronological, List.of(prepareOwn, prepareCopy, mainExit.apply(copy), stop), loaded))
                    .as("a foreign main exit adds no state").isZero();
            assertThat(loaded).containsExactly(own);
            assertThat(runScoped(chronological, List.of(prepareOwn, prepareCopy, mainExit.apply(own), stop),
                    new HashSet<>())).as("the job's own main exit is kept").isEqualTo(1);
        }
    }

    @Test
    void repeatedMainExitAndExceptionEventsDoNotDuplicateFinalStates() throws Exception {
        var thread = thread();
        var main = mirror(MethodExitEvent.class, Map.of("method", mainMethod("()V"), "thread", thread));
        var exception = mirror(ExceptionEvent.class, Map.of("location", location("C"), "thread", thread));
        var stop = mirror(VMDisconnectEvent.class, Map.of());
        var chronological = new ArrayList<ExecutionSnapshot>();
        runLoop(vm(List.of(main, main, exception, stop)), chronological, true, null);
        assertThat(chronological).hasSize(1);
        assertThat(chronological.getFirst().stdinConsumed()).isEmpty();
        assertThat(chronological.getFirst().stdinOffset()).isZero();
        var mapped = new HashMap<Integer, List<ExecutionSnapshot>>();
        runLoop(vm(List.of(main, exception, stop)), mapped, false, null);
        assertThat(mapped.keySet()).containsExactlyInAnyOrder(-1, 1);
        var priorFinal = mapped.get(-1).getFirst();
        // Main exits without requested capture must not replace previously selected states.
        runLoop(vm(List.of(main, stop)), mapped, false, null);
        assertThat(mapped.get(-1).getFirst()).isSameAs(priorFinal);
        var excluded = new ArrayList<ExecutionSnapshot>();
        runLoop(vm(List.of(main, stop)), excluded, false, null);
        assertThat(excluded).isEmpty();
    }

    @Test
    void waitErrorsPreserveInterruptAndTolerateDisconnectedProcesses() throws Exception {
        var signature = new Class<?>[] { VirtualMachine.class };
        call("awaitGuestExit", signature,
                mirror(VirtualMachine.class, Map.of("process", new VMDisconnectedException())));
        var process = new Process() {
            @Override
            public java.io.OutputStream getOutputStream() {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.io.InputStream getInputStream() {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.io.InputStream getErrorStream() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int waitFor() throws InterruptedException {
                throw new InterruptedException();
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                throw new InterruptedException();
            }

            @Override
            public int exitValue() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void destroy() {}
        };
        try {
            call("awaitGuestExit", signature, mirror(VirtualMachine.class, Map.of("process", process)));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void exceptionAtADifferentLocationAddsAChronologicalState() throws Exception {
        var previous = new ExecutionSnapshot(
                List.of(new ExecutionSnapshot.StackSnapshot("main", 2, List.of(), Optional.empty())), List.of(),
                Map.of(), new byte[0], new byte[0]);
        var snapshots = new ArrayList<>(List.of(previous));
        var exception = mirror(ExceptionEvent.class, Map.of("location", location("C"), "thread", thread()));
        runLoop(vm(List.of(exception, mirror(VMDisconnectEvent.class, Map.of()))), snapshots, false, null);
        assertThat(snapshots).hasSize(2);
        assertThat(snapshots.getLast().stack().getLast().methodLine()).isEqualTo(1);
    }
}
