package cs1302.tracer.internal.trace;

import org.apiguardian.api.API;

import com.github.javaparser.ast.CompilationUnit;
import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.Location;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import cs1302.tracer.internal.CompilationHelper.CompilationResult;
import cs1302.tracer.internal.execution.TraceSession;
import cs1302.tracer.internal.guest.GuestHarness;
import cs1302.tracer.internal.guest.GuestClassPath;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages a persistent guest JVM worker process and its JDI debugger session.
 *
 * <p>A single persistent session executes multiple tracing jobs sequentially by resetting state on the resident
 * {@link GuestHarness} between runs, eliminating repeated JVM startup and JDWP handshake overhead.</p>
 *
 * <p>The harness's reset does not cover everything a job can leave on the guest. After each job the session also
 * reads whether the job left work that could still run code during a later job, such as a live thread or an object
 * awaiting finalization, and reports it through {@link #hasLeftoverWork()} (issue #107). The session owns only that
 * reading; deciding to replace the guest stays with the batch worker.</p>
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public final class PersistentGuestSession implements AutoCloseable {

    private final VirtualMachine vm;
    private final StreamDrainer vmOut;
    private final StreamDrainer vmErr;
    private final ClassType harnessType;
    private final Field nextClassPathField;
    private final Field nextDependenciesField;
    private final Field nextMainClassField;
    private final Field nextStdinField;
    private final Field nextArgsField;
    private final Field lastHarnessFailureField;
    private final Field shouldTerminateField;
    private final Location readyLocation;
    private final Location completedLocation;
    /**
     * The harness's own thread, seen at its ready hook. It runs no job code, so a quiet guest call can pause the job's
     * requests while it is alive; the harness's hook breakpoints are not job requests and stay enabled.
     */
    private volatile ThreadReference harnessThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean alive;
    private int completedJobCount;
    /**
     * Reads leftover work. Unverified until {@link #attach} takes the baseline, so a session built without it never
     * reads its VM for this.
     */
    private LeftoverWorkProbe leftoverProbe = LeftoverWorkProbe.UNVERIFIED;
    /** Reading at the most recent completed sentinel this session reached alive. */
    private LeftoverWork leftoverWork = LeftoverWork.NONE;

    /**
     * Testing hook to simulate unexpected failures during cleanupJobRun.
     */
    static volatile Runnable cleanupHookForTesting;

    /**
     * Testing hook that observes each {@link #objectIdWatermark()} result, so tests can count and check probes that
     * a worker makes on sessions they cannot reach.
     */
    static volatile java.util.function.LongConsumer watermarkHookForTesting;

    /**
     * Private constructor initializing the persistent session components.
     *
     * @param vm The debuggee VirtualMachine.
     * @param vmOut Standard output drainer.
     * @param vmErr Standard error drainer.
     * @param harnessType ClassType for GuestHarness.
     * @param readyLocation Location of readyForJob hook.
     * @param completedLocation Location of onJobCompleted hook.
     */
    PersistentGuestSession(VirtualMachine vm, StreamDrainer vmOut, StreamDrainer vmErr, ClassType harnessType,
            Location readyLocation, Location completedLocation) {
        this.vm = vm;
        this.vmOut = vmOut;
        this.vmErr = vmErr;
        this.harnessType = harnessType;
        this.readyLocation = readyLocation;
        this.completedLocation = completedLocation;
        this.nextClassPathField = harnessType.fieldByName("nextClassPath");
        this.nextDependenciesField = harnessType.fieldByName("nextDependencies");
        this.nextMainClassField = harnessType.fieldByName("nextMainClass");
        this.nextStdinField = harnessType.fieldByName("nextStdin");
        this.nextArgsField = harnessType.fieldByName("nextArgs");
        this.lastHarnessFailureField = harnessType.fieldByName("lastHarnessFailure");
        this.shouldTerminateField = harnessType.fieldByName("shouldTerminate");
        this.alive = true;
        this.completedJobCount = 0;
    } // PersistentGuestSession

    /**
     * Launches a persistent guest JVM and attaches the JDI debugger session.
     *
     * @return Initialized PersistentGuestSession paused at the initial ready hook.
     * @throws Exception If launching or handshake fails.
     */
    public static PersistentGuestSession create() throws Exception {
        Path harnessCp = Path.of(GuestHarness.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        VirtualMachine vm = GuestLauncher.launch(GuestHarness.class.getName(), harnessCp, true);
        StreamDrainer vmOut = new StreamDrainer(vm.process().getInputStream());
        StreamDrainer vmErr = new StreamDrainer(vm.process().getErrorStream());
        return attach(vm, vmOut, vmErr);
    } // create

    /**
     * Completes handshake and initializes a persistent session from a launched VM.
     *
     * @param vm Target debuggee virtual machine.
     * @param vmOut Standard output drainer.
     * @param vmErr Standard error drainer.
     * @return Initialized PersistentGuestSession paused at the initial ready hook.
     * @throws Exception If handshake or sentinel setup fails.
     */
    static PersistentGuestSession attach(VirtualMachine vm, StreamDrainer vmOut, StreamDrainer vmErr) throws Exception {
        try {
            ClassPrepareRequest cpr = vm.eventRequestManager().createClassPrepareRequest();
            cpr.addClassFilter(GuestHarness.class.getName());
            cpr.enable();

            vm.resume();

            long deadline = System.currentTimeMillis() + 15000;
            BreakpointRequest[] bps = new BreakpointRequest[2];
            Location[] locs = new Location[2];
            ClassType harnessType = awaitAndInstallSentinelsUntil(vm, cpr, bps, locs, deadline);

            PersistentGuestSession session = new PersistentGuestSession(vm, vmOut, vmErr, harnessType, locs[0],
                    locs[1]);

            session.waitForReadyBreakpoint(deadline);
            session.leftoverProbe = LeftoverWorkProbe.baseline(vm);
            return session;
        } catch (Throwable t) {
            cleanupLaunchFailure(vm, vmOut, vmErr);
            throw t;
        } // try
    } // attach

    /**
     * Cleans up resources allocated during a failed guest JVM launch.
     *
     * @param vm Target debuggee virtual machine.
     * @param vmOut Standard output drainer.
     * @param vmErr Standard error drainer.
     */
    static void cleanupLaunchFailure(VirtualMachine vm, StreamDrainer vmOut, StreamDrainer vmErr) {
        try {
            vm.dispose();
        } catch (Throwable ignored) {
            // ignore
        } // try
        if (vm.process().isAlive()) {
            vm.process().destroyForcibly();
        } // if
        vmOut.close();
        vmErr.close();
    } // cleanupLaunchFailure

    /**
     * Awaits preparation of GuestHarness and installs sentinel breakpoints until deadline.
     *
     * @param vm Debuggee VirtualMachine.
     * @param cpr Class prepare request for GuestHarness.
     * @param outBps Output array storing created BreakpointRequests (ready, completed).
     * @param outLocs Output array storing sentinel Locations (ready, completed).
     * @param deadline Absolute deadline timestamp in milliseconds.
     * @return Prepared ClassType for GuestHarness.
     * @throws InterruptedException On cancellation.
     */
    static ClassType awaitAndInstallSentinelsUntil(VirtualMachine vm, ClassPrepareRequest cpr,
            BreakpointRequest[] outBps, Location[] outLocs, long deadline) throws InterruptedException {
        ClassType harnessType = null;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                vm.process().destroyForcibly();
                throw new IllegalStateException("Timed out waiting for GuestHarness startup handshake");
            } // if
            EventSet eventSet = vm.eventQueue().remove(Math.min(1000, remaining));
            if (eventSet != null) {
                for (Event event : eventSet) {
                    if (event instanceof ClassPrepareEvent prep) {
                        if (prep.referenceType().name().equals(GuestHarness.class.getName())) {
                            harnessType = (ClassType) prep.referenceType();
                        } // if
                    } // if
                } // for
                if (harnessType != null) {
                    cpr.disable();
                    vm.eventRequestManager().deleteEventRequest(cpr);
                    Location readyLoc = harnessType.methodsByName("readyForJob").getFirst().location();
                    Location completedLoc = harnessType.methodsByName("onJobCompleted").getFirst().location();
                    BreakpointRequest readyBp = vm.eventRequestManager().createBreakpointRequest(readyLoc);
                    readyBp.enable();
                    BreakpointRequest completedBp = vm.eventRequestManager().createBreakpointRequest(completedLoc);
                    completedBp.enable();
                    outBps[0] = readyBp;
                    outBps[1] = completedBp;
                    outLocs[0] = readyLoc;
                    outLocs[1] = completedLoc;
                    eventSet.resume();
                    return harnessType;
                } // if
                eventSet.resume();
            } // if
        } // while
    } // awaitAndInstallSentinels

    /**
     * Package-private setter for lifecycle state (testing only).
     *
     * @param alive New alive flag value.
     */
    void setAlive(boolean alive) {
        this.alive = alive;
    } // setAlive

    /**
     * Returns the underlying target Process.
     *
     * @return Target process.
     */
    public Process process() {
        return vm.process();
    } // process

    /**
     * Returns whether this session has not been invalidated and its guest process is still alive.
     * This check does not establish that the guest is currently idle.
     *
     * @return True if session is alive.
     */
    public boolean isAlive() {
        return alive && vm.process().isAlive();
    } // isAlive

    /**
     * Returns the total number of jobs completed by this session instance.
     *
     * @return Completed job count.
     */
    public int completedJobCount() {
        return completedJobCount;
    } // completedJobCount

    /**
     * Whether the most recent job left work on this guest that could still run code during a later job: a live
     * thread that was not alive when the guest first parked, an object awaiting finalization, or a finalizer in
     * progress. A guest that could not be read also reports {@code true}. The reading is taken while the guest is
     * suspended at the job's completed sentinel; it runs no guest code. The batch worker owns the decision to
     * replace the guest.
     *
     * @return True if another job should not run on this guest.
     */
    public boolean hasLeftoverWork() {
        return leftoverWork != LeftoverWork.NONE;
    } // hasLeftoverWork

    /**
     * Returns the reading behind {@link #hasLeftoverWork()}.
     *
     * @return The most recent reading, or {@link LeftoverWork#NONE} before the first job.
     */
    LeftoverWork leftoverWork() {
        return leftoverWork;
    } // leftoverWork

    /**
     * Returns the newest object ID the guest's debugger agent has issued, as an upper bound on its object table.
     *
     * <p>The JDWP agent keeps one table entry for each object it has identified to the debugger and walks the whole
     * table on every VM-wide suspend and resume. An entry leaves the table only after its object is collected or the
     * debugger disposes of its ID, which JDI does rarely and in batches, so the table carries over from job to job on
     * a reused guest (issue #104). The agent assigns IDs sequentially and never reuses one, so the ID of a freshly
     * created object bounds the table's size.</p>
     *
     * <p>Call this only between jobs, from the thread that owns the session, while the guest is parked at the ready
     * sentinel where {@code cleanupJobRun} leaves it. The probe creates one guest string over JDWP and so consumes one
     * object ID; it runs no guest method and resumes nothing.</p>
     *
     * @return The new string's object ID.
     * @throws com.sun.jdi.VMDisconnectedException If the guest is gone; other JDI failures also propagate.
     */
    public long objectIdWatermark() {
        long watermark = vm.mirrorOf("").uniqueID();
        java.util.function.LongConsumer hook = watermarkHookForTesting;
        if (hook != null) {
            hook.accept(watermark);
        } // if
        return watermark;
    } // objectIdWatermark

    /**
     * Executes a trace job and returns snapshots mapped by line number.
     *
     * @param cr Compilation result containing class files and metadata.
     * @param specs Breakpoint specifications.
     * @param parsedSources Parsed AST compilation units.
     * @param stdin Standard input string supplied to guest program.
     * @param accumulate Whether to retain all snapshots per line.
     * @return Map of line number to execution snapshots.
     * @throws Exception On tracing or execution failure.
     */
    public Map<Integer, List<ExecutionSnapshot>> traceWithSpecs(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, String stdin, boolean accumulate) throws Exception {
        return traceWithSpecs(cr, specs, parsedSources, stdin, List.of(), accumulate);
    } // traceWithSpecs

    /**
     * Executes a trace job with program arguments and returns snapshots mapped by line number.
     *
     * @param cr Compilation result containing class files and metadata.
     * @param specs Breakpoint specifications.
     * @param parsedSources Parsed AST compilation units.
     * @param stdin Standard input string supplied to guest program.
     * @param args Ordered program arguments supplied to guest program.
     * @param accumulate Whether to retain all snapshots per line.
     * @return Map of line number to execution snapshots.
     * @throws Exception On tracing or execution failure.
     */
    public Map<Integer, List<ExecutionSnapshot>> traceWithSpecs(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, String stdin, List<String> args, boolean accumulate)
            throws Exception {
        Map<Integer, List<ExecutionSnapshot>> snapshots = new TreeMap<>();
        SnapshotSink sink = new SnapshotSink() {
            @Override
            public void accept(int line, ExecutionSnapshot snapshot) {
                DebugTraceHelper.storeSnapshot(snapshots, line, snapshot);
            } // accept

            @Override
            public void materialize(JobOutput.Finished output) {
                for (List<ExecutionSnapshot> list : snapshots.values()) {
                    for (int i = 0; i < list.size(); i++) {
                        list.set(i, output.detach(list.get(i)));
                    } // for
                } // for
            } // materialize
        };
        JobOutput.Finished output = runJobInternal(cr, specs, parsedSources, stdin, args, false, false, sink);
        TraceSession session = TraceSession.current();
        boolean allowOutputUpdate = session == null || !"trace_limit".equals(session.stopReason());
        if (allowOutputUpdate) {
            for (List<ExecutionSnapshot> list : snapshots.values()) {
                int lastIdx = list.size() - 1;
                ExecutionSnapshot last = list.get(lastIdx);
                list.set(lastIdx, withUpdatedOutput(last, output.stdout(), output.stderr()));
            } // for
        } // if
        return accumulate ? snapshots : DebugTraceHelper.keepLatestOnly(snapshots);
    } // traceWithSpecs

    /**
     * Appends a snapshot to a chronological trace if non-redundant at main exit.
     *
     * @param chronological List accumulating chronological snapshots.
     * @param line Breakpoint line number, or -1 for synthetic exit/exception.
     * @param snap Raw execution snapshot.
     */
    static void appendChronologicalSnapshot(List<ExecutionSnapshot> chronological, int line, ExecutionSnapshot snap) {
        if (line == -1) {
            if (chronological.isEmpty() || !DebugTraceHelper.isRedundantSnapshot(chronological.getLast(), snap)) {
                chronological.add(snap);
            } // if
        } else {
            chronological.add(snap);
        } // if
    } // appendChronologicalSnapshot

    /**
     * Executes a trace job collecting chronological snapshots at specified breakpoints.
     *
     * @param cr CompilationResult containing compiled bytecode and class information.
     * @param specs Collection of BreakpointSpecs requested for tracing.
     * @param parsedSources Parsed AST compilation units.
     * @param stdin Standard input string supplied to guest program.
     * @return List of execution snapshots in chronological order.
     * @throws Exception On tracing or execution failure.
     */
    public List<ExecutionSnapshot> traceChronologicalWithSpecs(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, String stdin) throws Exception {
        return traceChronologicalWithSpecs(cr, specs, parsedSources, false, stdin);
    } // traceChronologicalWithSpecs

    /**
     * Executes a trace job collecting chronological snapshots with optional main exit snapshot.
     *
     * @param cr CompilationResult containing compiled bytecode and class information.
     * @param specs Collection of BreakpointSpecs requested for tracing.
     * @param parsedSources Parsed AST compilation units.
     * @param includeMainExit If true, includes the snapshot when main exits.
     * @param stdin Standard input string supplied to guest program.
     * @return List of execution snapshots in chronological order.
     * @throws Exception On tracing or execution failure.
     */
    public List<ExecutionSnapshot> traceChronologicalWithSpecs(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, boolean includeMainExit, String stdin) throws Exception {
        return traceChronologicalWithSpecs(cr, specs, parsedSources, includeMainExit, stdin, List.of());
    } // traceChronologicalWithSpecs

    /**
     * Executes a trace job collecting chronological snapshots with optional main exit snapshot and program arguments.
     *
     * @param cr CompilationResult containing compiled bytecode and class information.
     * @param specs Collection of BreakpointSpecs requested for tracing.
     * @param parsedSources Parsed AST compilation units.
     * @param includeMainExit If true, includes the snapshot when main exits.
     * @param stdin Standard input string supplied to guest program.
     * @param args Ordered program arguments supplied to guest program.
     * @return List of execution snapshots in chronological order.
     * @throws Exception On tracing or execution failure.
     */
    public List<ExecutionSnapshot> traceChronologicalWithSpecs(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, boolean includeMainExit, String stdin, List<String> args)
            throws Exception {
        List<ExecutionSnapshot> chronological = new ArrayList<>();
        SnapshotSink sink = new SnapshotSink() {
            @Override
            public void accept(int line, ExecutionSnapshot snapshot) {
                appendChronologicalSnapshot(chronological, line, snapshot);
            } // accept

            @Override
            public void materialize(JobOutput.Finished output) {
                for (int i = 0; i < chronological.size(); i++) {
                    chronological.set(i, output.detach(chronological.get(i)));
                } // for
            } // materialize
        };
        JobOutput.Finished output = runJobInternal(cr, specs, parsedSources, stdin, args, true, includeMainExit, sink);
        TraceSession session = TraceSession.current();
        boolean allowOutputUpdate = session == null || !"trace_limit".equals(session.stopReason());
        if (allowOutputUpdate && !chronological.isEmpty()) {
            int lastIdx = chronological.size() - 1;
            ExecutionSnapshot last = chronological.get(lastIdx);
            chronological.set(lastIdx, withUpdatedOutput(last, output.stdout(), output.stderr()));
        } // if
        return chronological;
    } // traceChronologicalWithSpecs

    /**
     * Creates an ExecutionSnapshot updated with final stdout and stderr slices.
     *
     * @param last Target snapshot.
     * @param stdout Updated stdout slice.
     * @param stderr Updated stderr slice.
     * @return New snapshot with updated output slices.
     */
    static ExecutionSnapshot withUpdatedOutput(ExecutionSnapshot last, OutputSlice stdout, OutputSlice stderr) {
        return last.withOutput(stdout, stderr);
    } // withUpdatedOutput

    /**
     * Functional consumer for captured execution snapshots.
     */
    @API(status = API.Status.INTERNAL, since = "4.0.0")
    @FunctionalInterface
    public interface SnapshotSink {

        /**
         * Consumes an execution snapshot recorded at a given line number.
         *
         * @param line Line number or -1 for entry exit.
         * @param snapshot Recorded execution snapshot.
         */
        void accept(int line, ExecutionSnapshot snapshot);

        /**
         * Materializes all captured snapshot slices using shared output backing buffers.
         *
         * @param output Immutable final job output.
         */
        default void materialize(JobOutput.Finished output) {} // materialize

    } // SnapshotSink

    /**
     * Context record holding state for a single trace job execution loop.
     *
     * @param cr Compilation result.
     * @param safeSpecs Breakpoint specifications.
     * @param sourceAnalysis Precomputed AST analysis.
     * @param inputObservation Guest input observation.
     * @param sink Snapshot consumer.
     * @param jobRequests List collecting active event requests.
     * @param loadedClasses Loaded reference types.
     * @param jobLoader Tracked child classloader for active job.
     * @param output Per-job output owner.
     * @param snapMainEnd Whether to capture main exit.
     * @param isChronological True if running chronological trace.
     * @param frameCalls Per-job frame call-identity tracker.
     */
    record JobContext(CompilationResult cr, Collection<BreakpointSpec> safeSpecs, SourceAnalysis sourceAnalysis,
            InputObservation inputObservation, SnapshotSink sink, List<EventRequest> jobRequests,
            HashSet<ReferenceType> loadedClasses, AtomicReference<ClassLoaderReference> jobLoader, JobOutput output,
            boolean snapMainEnd, boolean isChronological, FrameCallTracker frameCalls) {} // JobContext

    /**
     * Internal execution loop coordinating guest harness dispatch and JDI events.
     *
     * @param cr Compilation result.
     * @param specs Breakpoint specs.
     * @param parsedSources AST units.
     * @param stdin Guest input.
     * @param isChronological True if running chronological trace.
     * @param sink Snapshot consumer.
     * @return Immutable final job output.
     * @throws Exception On tracing failure.
     */
    JobOutput.Finished runJobInternal(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources,
            String stdin, boolean isChronological, SnapshotSink sink) throws Exception {
        return runJobInternal(cr, specs, parsedSources, stdin, List.of(), isChronological, false, sink);
    } // runJobInternal

    /**
     * Internal execution loop coordinating guest harness dispatch and JDI events.
     *
     * @param cr Compilation result.
     * @param specs Breakpoint specs.
     * @param parsedSources AST units.
     * @param stdin Guest input.
     * @param args Ordered program arguments.
     * @param isChronological True if running chronological trace.
     * @param includeMainExit If true, includes the snapshot when main exits.
     * @param sink Snapshot consumer.
     * @return Immutable final job output.
     * @throws Exception On tracing failure.
     */
    JobOutput.Finished runJobInternal(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, String stdin, List<String> args,
            boolean isChronological, boolean includeMainExit, SnapshotSink sink) throws Exception {

        TraceSession currentSession = TraceSession.current();
        if (currentSession != null && currentSession.isStopped()) {
            alive = false;
            vm.process().destroyForcibly();
            currentSession.check();
        } // if
        if (!isAlive()) {
            throw new IllegalStateException("Persistent guest session is not alive");
        } // if
        if (currentSession != null && currentSession.threadCapture() != null) {
            throw new IllegalArgumentException("Multithread capture requires a dedicated guest JVM");
        } // if
        if (currentSession != null) {
            vmOut.attachSession(currentSession);
            vmErr.attachSession(currentSession);
        } // if
        JobOutput output = JobOutput.begin(vmOut, vmErr);
        JobOutput.Finished finished = null;
        List<EventRequest> jobRequests = new ArrayList<>();
        FrameCallTracker frameCalls = new FrameCallTracker();
        Throwable tracingFailure = null;
        try {
            dispatchJob(cr, specs, parsedSources, stdin, args, isChronological, includeMainExit, sink,
                    currentSession, output, jobRequests, frameCalls);
        } catch (Throwable t) {
            alive = false;
            vm.process().destroyForcibly();
            if (t instanceof VMDisconnectedException && currentSession != null && currentSession.isStopped()) {
                TraceSession.Stopped stopped = new TraceSession.Stopped(currentSession.stopReason());
                tracingFailure = stopped;
                throw stopped;
            } // if
            tracingFailure = t;
            throw t;
        } finally {
            frameCalls.clear();
            try {
                finished = cleanupJobRun(currentSession, output, jobRequests, sink);
            } catch (Throwable cleanupFailure) {
                handleCleanupFailure(tracingFailure, cleanupFailure);
            } // try
        } // try

        completedJobCount++;
        return finished;
    } // runJobInternal

    /**
     * Analyzes submitted sources, dispatches the job to the parked harness, and runs the job event loop.
     * Source analysis executes before any JDI harness mutation or request registration so a deadline expiry
     * during analysis stops cleanly with {@code source_analysis_timeout} without crashing mid-dispatch.
     *
     * @param cr Compilation result.
     * @param specs Breakpoint specs.
     * @param parsedSources AST units.
     * @param stdin Guest input.
     * @param args Ordered program arguments.
     * @param isChronological True if running chronological trace.
     * @param includeMainExit If true, includes the snapshot when main exits.
     * @param sink Snapshot consumer.
     * @param currentSession Active trace session, or null.
     * @param output Per-job output owner.
     * @param jobRequests Mutable list collecting per-job event requests for teardown.
     * @param frameCalls Per-job frame call identity tracker.
     * @throws Exception On source analysis, JDI dispatch, or event-loop failure.
     */
    private void dispatchJob(CompilationResult cr, Collection<BreakpointSpec> specs,
            List<CompilationUnit> parsedSources, String stdin, List<String> args, boolean isChronological,
            boolean includeMainExit, SnapshotSink sink, TraceSession currentSession, JobOutput output,
            List<EventRequest> jobRequests, FrameCallTracker frameCalls) throws Exception {
        SourceAnalysis sourceAnalysis = SourceAnalysis.from(parsedSources);
        if (currentSession != null) {
            currentSession.check();
        } // if

        harnessType.setValue(nextClassPathField, vm.mirrorOf(cr.classPath().toString()));
        harnessType.setValue(nextDependenciesField, cr.dependencies().isEmpty() ? null
                : vm.mirrorOf(GuestClassPath.write(cr.classPath(), cr.dependencies()).toString()));
        harnessType.setValue(nextMainClassField, vm.mirrorOf(cr.mainClass()));
        harnessType.setValue(nextStdinField, vm.mirrorOf(stdin != null ? stdin : ""));
        harnessType.setValue(nextArgsField, vm.mirrorOf(GuestHarness.encodeArgs(args)));

        Collection<BreakpointSpec> safeSpecs = specs != null ? specs : Collections.emptyList();
        InputObservation inputObservation = new InputObservation(stdin);
        setupJobRequests(cr, jobRequests, inputObservation);

        JobContext ctx = new JobContext(cr, safeSpecs, sourceAnalysis, inputObservation, sink, jobRequests,
                new LinkedHashSet<>(), new AtomicReference<>(), output,
                includeMainExit || safeSpecs.isEmpty() || safeSpecs.stream().anyMatch(s -> s.lineNumber() == -1),
                isChronological, frameCalls);

        vm.resume();
        executeJobEventLoop(ctx);
    } // dispatchJob

    /**
     * Handles cleanup failures by invalidating the VM and preserving primary failures.
     *
     * @param tracingFailure Primary exception caught during job execution, if any.
     * @param cleanupFailure Exception caught during job cleanup.
     * @throws Exception Propagated cleanup exception.
     */
    void handleCleanupFailure(Throwable tracingFailure, Throwable cleanupFailure) throws Exception {
        alive = false;
        vm.process().destroyForcibly();
        if (tracingFailure != null) {
            tracingFailure.addSuppressed(cleanupFailure);
            return;
        } // if
        if (cleanupFailure instanceof InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw ie;
        } // if
        if (cleanupFailure instanceof RuntimeException re) {
            throw re;
        } // if
        if (cleanupFailure instanceof Error err) {
            throw err;
        } // if
        throw new RuntimeException(cleanupFailure);
    } // handleCleanupFailure

    /**
     * Cleans up event requests, output drainers, and checks harness termination after job run.
     *
     * @param currentSession Active trace session.
     * @param output Per-job output owner.
     * @param jobRequests List of event requests to tear down.
     * @return Immutable final job output.
     * @throws InterruptedException On interruption while waiting for ready breakpoint.
     */
    JobOutput.Finished cleanupJobRun(TraceSession currentSession, JobOutput output, List<EventRequest> jobRequests)
            throws InterruptedException {
        return cleanupJobRun(currentSession, output, jobRequests, null);
    } // cleanupJobRun

    /**
     * Cleans up event requests, output drainers, and checks harness termination after job run.
     *
     * <p>If the guest is still alive, this also takes the job's leftover-work reading (see
     * {@link #hasLeftoverWork()}) before it resumes the guest, while every guest thread is still suspended at the
     * completed sentinel and after the job's output is final. The reading never fails the job or ends the guest.</p>
     *
     * @param currentSession Active trace session.
     * @param output Per-job output owner.
     * @param jobRequests List of event requests to tear down.
     * @param sink Captured snapshot consumer.
     * @return Immutable final job output.
     * @throws InterruptedException On interruption while waiting for ready breakpoint.
     */
    JobOutput.Finished cleanupJobRun(TraceSession currentSession, JobOutput output, List<EventRequest> jobRequests,
            SnapshotSink sink) throws InterruptedException {
        if (cleanupHookForTesting != null) {
            cleanupHookForTesting.run();
        } // if
        teardownJobRequests(jobRequests);
        drainJobStreams(output);
        JobOutput.Finished finished = finalizeOutput(currentSession, output, sink);
        String harnessFailure = readHarnessFailure();
        if (harnessFailure != null) {
            throw new IllegalStateException("Guest harness failure: " + harnessFailure);
        } // if
        compactDrainers();
        try {
            com.sun.jdi.Value termVal = harnessType.getValue(shouldTerminateField);
            if (termVal instanceof com.sun.jdi.BooleanValue b && b.value()) {
                alive = false;
                vm.process().destroyForcibly();
            } // if
        } catch (Exception ignored) {
            // ignore inspection error
        } // try
        if (isAlive()) {
            leftoverWork = leftoverProbe.inspect();
            vm.resume();
            waitForReadyBreakpoint();
        } // if
        return finished;
    } // cleanupJobRun

    /**
     * Drains guest stdout and stderr using barrier thresholds if available.
     *
     * @param output Per-job output owner.
     */
    private void drainJobStreams(JobOutput output) {
        long expectedOut = 0;
        long expectedErr = 0;
        try {
            expectedOut = ((com.sun.jdi.LongValue) harnessType.getValue(harnessType.fieldByName("outBytes"))).value();
            expectedErr = ((com.sun.jdi.LongValue) harnessType.getValue(harnessType.fieldByName("errBytes"))).value();
        } catch (Exception ignored) {
            // ignore inspection error
        } // try
        output.drain(expectedOut, expectedErr);
        vmOut.detachSession();
        vmErr.detachSession();
    } // drainJobStreams

    /**
     * Finalizes output slices and updates the active trace session if present.
     *
     * @param currentSession Active trace session.
     * @param output Per-job output owner.
     * @param sink Captured snapshot consumer.
     * @return Immutable final job output.
     */
    private JobOutput.Finished finalizeOutput(TraceSession currentSession, JobOutput output, SnapshotSink sink) {
        JobOutput.Finished finished = output.finish();
        OutputSlice finalOut = finished.stdout();
        OutputSlice finalErr = finished.stderr();
        if (sink != null) {
            sink.materialize(finished);
        } // if
        if (currentSession != null) {
            currentSession.finishOutput(finalOut, finalErr);
            currentSession.setCapturedOutput(finalOut.asUtf8String(), finalErr.asUtf8String(), finalOut.length(),
                    finalErr.length());
            if (currentSession.isStopped()) {
                alive = false;
                vm.process().destroyForcibly();
            } // if
        } // if
        return finished;
    } // finalizeOutput

    /**
     * Reads any harness-reported per-job launch failure.
     *
     * @return Harness failure message, or null when none was reported.
     */
    private String readHarnessFailure() {
        if (lastHarnessFailureField == null) {
            return null;
        } // if
        try {
            com.sun.jdi.Value value = harnessType.getValue(lastHarnessFailureField);
            if (value instanceof StringReference stringRef) {
                String message = stringRef.value();
                return message == null || message.isBlank() ? null : message;
            } // if
        } catch (Exception ignored) {
            // ignore inspection error
        } // try
        return null;
    } // readHarnessFailure

    /**
     * Resets persistent stream drainers between jobs to prevent unbounded memory growth.
     */
    private void compactDrainers() {
        vmOut.reset();
        vmErr.reset();
    } // compactDrainers

    /**
     * Populates and enables event requests for class preparation, exits, and exceptions.
     *
     * @param cr Compilation result.
     * @param jobRequests Target list of event requests.
     * @param inputObservation Job input observation.
     */
    private void setupJobRequests(CompilationResult cr, List<EventRequest> jobRequests,
            InputObservation inputObservation) {

        for (String className : cr.compiledClassNames()) {
            ClassPrepareRequest req = vm.eventRequestManager().createClassPrepareRequest();
            req.addClassFilter(className);
            req.enable();
            jobRequests.add(req);
        } // for

        MethodExitRequest mainExitReq = vm.eventRequestManager().createMethodExitRequest();
        mainExitReq.addClassFilter(cr.mainClass());
        mainExitReq.enable();
        jobRequests.add(mainExitReq);

        inputObservation.registerRequests(vm, jobRequests);

        ExceptionRequest er = vm.eventRequestManager().createExceptionRequest(null, false, true);
        er.enable();
        jobRequests.add(er);
        for (String className : cr.compiledClassNames()) {
            ExceptionRequest caught = vm.eventRequestManager().createExceptionRequest(null, true, false);
            caught.addClassFilter(className);
            caught.enable();
            jobRequests.add(caught);
        } // for
    } // setupJobRequests

    /**
     * Executes the JDI event processing loop for the active job. The guest is resumed after each handled event that
     * suspended it; see {@link #suspendsGuest(Event)}.
     *
     * @param ctx Active job context.
     * @throws Exception On event handling error.
     */
    void executeJobEventLoop(JobContext ctx) throws Exception {
        boolean[] recorded = new boolean[] { false };
        boolean jobComplete = false;
        ctx.inputObservation().start(vm);

        ThreadReference harness = harnessThread;
        GuestInvocation.Scope calls = GuestInvocation.open(vm, cpe -> admitJobClass(cpe, ctx),
                set -> reaches(set, completedLocation) || DebugTraceHelper.exitsMain(set, ctx.cr().mainClass()),
                new GuestInvocation.Pausable(ctx::jobRequests, thread -> !thread.equals(harness)));
        try {
            while (!jobComplete) {
                boolean shouldResume = false;
                for (Event event : DebugTraceHelper.nextEvents(vm)) {
                    if (suspendsGuest(event)) {
                        shouldResume = true;
                    } // if
                    jobComplete = dispatchJobEvent(event, ctx, recorded);
                    if (jobComplete) {
                        break;
                    } // if
                } // for
                if (!jobComplete && shouldResume) {
                    calls.settle();
                    vm.resume();
                } // if
            } // while
        } finally {
            calls.close();
        } // try
    } // executeJobEventLoop

    /**
     * Returns true when an event's request suspended guest threads that the job loop must resume. A
     * {@link EventRequest#SUSPEND_NONE} request, such as a static lambda watchpoint, stops no thread; resuming after
     * its event would release threads that a later, already queued suspending event stopped, so the next capture
     * would read a running thread. Events without a request are the ones the VM raises itself, such as start, death,
     * and disconnect; they keep the resume the loop always gave them, although the loop ends at death or disconnect
     * before resuming and a running guest raises no start event.
     *
     * @param event Handled event.
     * @return False only for an event whose request suspends no thread.
     */
    static boolean suspendsGuest(Event event) {
        EventRequest request = event.request();
        return request == null || request.suspendPolicy() != EventRequest.SUSPEND_NONE;
    } // suspendsGuest

    /**
     * Dispatches a single JDI event during active job execution.
     *
     * @param event JDI event.
     * @param ctx Job execution context.
     * @param recorded Flag array tracking whether any snapshot was recorded.
     * @return True if the job has completed and the event loop should terminate.
     * @throws Exception On snapshot capture failure.
     */
    boolean dispatchJobEvent(Event event, JobContext ctx, boolean[] recorded)
            throws Exception {
        switch (event) {
        case ClassPrepareEvent cpe -> admitJobClass(cpe, ctx);
        case ModificationWatchpointEvent mwe -> StaticLambdaOrigins.record(mwe);
        case StepEvent se -> ctx.frameCalls().onStep(se);
        case BreakpointEvent bpe -> {
            if (handleBreakpointEvent(bpe, ctx, recorded)) {
                return true;
            } // if
        } // case
        case MethodExitEvent mee -> {
            handleMethodExit(mee, ctx, recorded);
        } // case
        case ExceptionEvent ee -> {
            handleExceptionEvent(ee, ctx, recorded);
        } // case
        case VMDeathEvent ignored -> {
            alive = false;
            return true;
        } // case
        case VMDisconnectEvent ignored -> {
            alive = false;
            return true;
        } // case
        default -> {
            // ignore other events
        } // default
        } // switch
        return false;
    } // dispatchJobEvent

    /**
     * Admits a prepared class that the job compiled and its class loader defined: registers it with
     * {@link JobClassRegistration} and keeps the created requests as job requests, while its class-prepare event still
     * holds the guest suspended. The job loop and {@link GuestInvocation} calls made during its captures share this
     * handling, so a class first loaded by a trusted inspection call is admitted before its code runs.
     *
     * @param cpe Class-prepare event.
     * @param ctx Job execution context.
     * @throws com.sun.jdi.AbsentInformationException If line info is absent.
     */
    void admitJobClass(ClassPrepareEvent cpe, JobContext ctx) throws com.sun.jdi.AbsentInformationException {
        ctx.inputObservation().ensureStreamRequests(vm);
        if (ctx.cr().compiledClassNames().contains(cpe.referenceType().name())) {
            ClassLoaderReference cl = cpe.referenceType().classLoader();
            ctx.jobLoader().compareAndSet(null, cl);
            if (Objects.equals(ctx.jobLoader().get(), cl)) {
                ctx.jobRequests().addAll(JobClassRegistration.register(vm, cpe.referenceType(), ctx.safeSpecs(),
                        ctx.sourceAnalysis(), ctx.loadedClasses()));
            } // if
        } // if
    } // admitJobClass

    /**
     * Returns true for a set with a breakpoint event at a location. The job loop keeps the set that the harness raises
     * at its job-completion sentinel when another thread's guest call raises it: the loop ends the job only when it
     * sees that set, and the harness thread runs no code there that the call can need.
     *
     * @param set Event set.
     * @param location Breakpoint location.
     * @return Whether the set holds a breakpoint event at the location.
     */
    static boolean reaches(EventSet set, Location location) {
        for (Event event : set) {
            if (event instanceof BreakpointEvent bpe && bpe.location().equals(location)) {
                return true;
            } // if
        } // for
        return false;
    } // reaches

    /**
     * Handles a breakpoint event during job execution.
     *
     * @param bpe BreakpointEvent instance.
     * @param ctx Job execution context.
     * @param recorded Flag tracking snapshot recording.
     * @return True if onJobCompleted breakpoint was reached.
     * @throws Exception On snapshot capture failure.
     */
    boolean handleBreakpointEvent(BreakpointEvent bpe, JobContext ctx, boolean[] recorded) throws Exception {
        Location loc = bpe.location();
        if (loc.equals(completedLocation)) {
            return true;
        } // if
        ClassLoaderReference cl = loc.declaringType().classLoader();
        if (ctx.jobLoader().get() != null && !Objects.equals(ctx.jobLoader().get(), cl)) {
            return false;
        } // if
        if (ctx.cr().compiledClassNames().contains(loc.declaringType().name())) {
            ExecutionSnapshot snap = SnapshotCapture.capture(bpe.thread(), ctx.loadedClasses(),
                    ctx.sourceAnalysis(), ctx.inputObservation(), ctx.output(),
                    harnessType.classLoader(), ctx.frameCalls());
            ctx.sink().accept(loc.lineNumber(), snap);
            recorded[0] = true;
        } // if
        return false;
    } // handleBreakpointEvent

    /**
     * Handles method exit events during job execution.
     *
     * @param mee MethodExitEvent instance.
     * @param ctx Job execution context.
     * @param recorded Flag tracking snapshot recording.
     * @throws Exception On snapshot capture failure.
     */
    void handleMethodExit(MethodExitEvent mee, JobContext ctx, boolean[] recorded)
            throws Exception {
        ClassLoaderReference cl = mee.method().declaringType().classLoader();
        if (ctx.jobLoader().get() != null && cl != null && !Objects.equals(ctx.jobLoader().get(), cl)) {
            return;
        } // if
        if (DebugTraceHelper.isMainMethodExit(mee.method())
                && ctx.cr().mainClass().equals(mee.method().declaringType().name())) {
            if (ctx.snapMainEnd()) {
                ExecutionSnapshot snap = SnapshotCapture.capture(mee.thread(), ctx.loadedClasses(),
                        ctx.sourceAnalysis(), ctx.inputObservation(), ctx.output(),
                        harnessType.classLoader(), ctx.frameCalls());
                ctx.sink().accept(-1, snap);
                recorded[0] = true;
            } // if
        } else {
            ctx.inputObservation().record(mee);
        } // if
    } // handleMethodExit

    /**
     * Handles exception events during job execution.
     *
     * @param ee ExceptionEvent instance.
     * @param ctx Job execution context.
     * @param recorded Flag tracking snapshot recording.
     * @throws Exception On snapshot capture failure.
     */
    void handleExceptionEvent(ExceptionEvent ee, JobContext ctx, boolean[] recorded) throws Exception {
        Location loc = ee.location();
        Location catchLoc = ee.catchLocation();
        ClassLoaderReference cl = loc != null ? loc.declaringType().classLoader() : null;
        if (ctx.jobLoader().get() != null && cl != null && !Objects.equals(ctx.jobLoader().get(), cl)) {
            return;
        } // if
        boolean uncaughtInStudent = catchLoc == null
                || !ctx.cr().compiledClassNames().contains(catchLoc.declaringType().name());
        if (loc != null && ctx.cr().compiledClassNames().contains(loc.declaringType().name())) {
            if (uncaughtInStudent) {
                TraceSession currentSession = TraceSession.current();
                if (currentSession != null) {
                    currentSession.guestException(ee.exception().referenceType().name());
                } // if
                ExecutionSnapshot snap = SnapshotCapture.capture(ee.thread(), ctx.loadedClasses(),
                        ctx.sourceAnalysis(), ctx.inputObservation(), ctx.output(),
                        harnessType.classLoader(), ctx.frameCalls());
                ctx.sink().accept(loc.lineNumber(), snap);
                if (!ctx.isChronological()) {
                    ctx.sink().accept(-1, snap);
                } // if
                recorded[0] = true;
            } // if
        } // if
    } // handleExceptionEvent

    /**
     * Disables and removes event requests registered for a completed job.
     *
     * @param jobRequests List of event requests to clean up.
     */
    void teardownJobRequests(List<EventRequest> jobRequests) {
        try {
            for (EventRequest req : jobRequests) {
                req.disable();
                vm.eventRequestManager().deleteEventRequest(req);
            } // for
        } catch (com.sun.jdi.VMDisconnectedException e) {
            alive = false;
        } finally {
            jobRequests.clear();
        } // try
    } // teardownJobRequests

    /**
     * Suspends execution and waits for the guest harness to reach the ready hook.
     */
    void waitForReadyBreakpoint() throws InterruptedException {
        waitForReadyBreakpoint(System.currentTimeMillis() + 15000);
    } // waitForReadyBreakpoint

    /**
     * Suspends execution and waits for the guest harness to reach the ready hook before deadline.
     *
     * @param deadline Absolute timestamp deadline in milliseconds.
     * @throws InterruptedException On thread interruption.
     */
    void waitForReadyBreakpoint(long deadline) throws InterruptedException {
        boolean ready = false;
        while (!ready && isAlive()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                alive = false;
                vm.process().destroyForcibly();
                throw new IllegalStateException("Timed out waiting for GuestHarness ready breakpoint");
            } // if
            EventSet eventSet = null;
            try {
                eventSet = vm.eventQueue().remove(Math.min(100, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                alive = false;
                break;
            } // try
            if (eventSet != null) {
                for (Event event : eventSet) {
                    if (event instanceof BreakpointEvent bpe) {
                        if (bpe.location().equals(readyLocation)) {
                            harnessThread = bpe.thread();
                            ready = true;
                            break;
                        } // if
                    } // if
                    if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                        alive = false;
                        ready = true;
                        break;
                    } // if
                } // for
                if (!ready) {
                    eventSet.resume();
                } // if
            } // if
        } // while
    } // waitForReadyBreakpoint

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        } // if
        boolean wasAlive = alive;
        alive = false;
        if (wasAlive) {
            try {
                harnessType.setValue(shouldTerminateField, vm.mirrorOf(true));
                vm.resume();
                vm.process().waitFor(500, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // ignore termination errors
            } // try
        } // if
        try {
            vm.dispose();
        } catch (Exception ignored) {
            // ignore dispose errors
        } // try
        if (vm.process().isAlive()) {
            vm.process().destroyForcibly();
        } // if
        vmOut.close();
        vmErr.close();
    } // close

} // PersistentGuestSession
