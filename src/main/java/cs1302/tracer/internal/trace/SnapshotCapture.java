package cs1302.tracer.internal.trace;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Type;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import cs1302.tracer.internal.trace.ExecutionSnapshot.StackSnapshot;
import cs1302.tracer.internal.trace.ExecutionSnapshot.StackSnapshot.ThisObject;
import cs1302.tracer.internal.execution.TraceSession;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Assembles complete snapshots, owning prepass ordering, static-field presentation order, and shared heap traversal.
 * Execution supplies suspended threads and job observations; the active session retains budget and admission ownership.
 */
final class SnapshotCapture {

    /** Declaring classes and fields from a JDK internal lock to the thread that owns it. */
    private static final String[][] INTERNAL_LOCK_OWNER = {
        { "jdk.internal.misc.InternalLock", "lock" },
        { "java.util.concurrent.locks.ReentrantLock", "sync" },
        { "java.util.concurrent.locks.AbstractOwnableSynchronizer", "exclusiveOwnerThread" },
    };

    /** Prevents utility construction. */
    private SnapshotCapture() {} // SnapshotCapture

    /** Captured thread snapshots paired with the live threads that need post-capture step-out watches. */
    private record CapturedStacks(List<ExecutionSnapshot.ThreadSnapshot> threads, List<ThreadReference> liveThreads) {}

    /**
     * Takes an execution snapshot with explicit internal harness class-loader identity.
     *
     * @param mainThread The main thread reference.
     * @param loadedClasses Prepared submitted reference types; every supplied type's declared static fields are
     *     captured, so callers pass only classes compiled for the job and defined by its class loader.
     * @param sourceAnalysis Precomputed source analysis.
     * @param inputObservation Input observation.
     * @param output Per-job output owner.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @param frameCalls Per-job frame call-identity tracker.
     * @return An execution snapshot.
     * @throws IncompatibleThreadStateException If thread state is incompatible.
     * @throws AbsentInformationException If debug info is missing.
     * @throws ClassNotLoadedException If class is not loaded.
     */
    static ExecutionSnapshot capture(ThreadReference mainThread, Iterable<ReferenceType> loadedClasses,
            SourceAnalysis sourceAnalysis, InputObservation inputObservation,
            JobOutput output, ClassLoaderReference harnessClassLoader, FrameCallTracker frameCalls)
            throws IncompatibleThreadStateException, AbsentInformationException, ClassNotLoadedException {

        frameCalls.disarm(mainThread.uniqueID());
        TraceSession session = TraceSession.current();
        prepareSessionAndStreams(session, mainThread, output);

        AstTypeResolver astTypeResolver = sourceAnalysis.astTypeResolver();
        ReifiedTypeMetadata metadata = new ReifiedTypeMetadata(astTypeResolver);
        HeapInspection heapInspection = new HeapInspection(mainThread, metadata);

        ThreadCapture capture = session == null ? null : session.threadCapture();
        CapturedStacks captured = collectThreadStacks(mainThread, sourceAnalysis, metadata,
                heapInspection, harnessClassLoader, frameCalls);
        List<StackSnapshot> stackSnapshots = capture == null ? captured.threads().getFirst().stack()
                : captured.threads().stream().filter(t -> t.id() == mainThread.uniqueID()).findFirst().orElseThrow()
                        .stack();
        List<ExecutionSnapshot.ThreadSnapshot> threads = capture == null ? null : captured.threads();

        List<ExecutionSnapshot.Field> statics = collectStatics(loadedClasses, sourceAnalysis, heapInspection);

        Map<Long, TraceValue> heap = heapInspection.finish();

        JobOutput.Prefix prefix = output.capture();
        if (session != null) {
            session.allocate(prefix.rawBytes());
        } // if
        OutputSlice vmOutSlice = prefix.stdout();
        OutputSlice vmErrSlice = prefix.stderr();

        String currentStepSourcePath = capture == null ? resolveStepSourcePath(mainThread)
                : stackSnapshots.isEmpty() ? null : stackSnapshots.getLast().sourcePath().orElse(null);
        String stdinConsumed = inputObservation.consumed();
        int stdinOffset = inputObservation.offset();

        ExecutionSnapshot snapshot = new ExecutionSnapshot(stackSnapshots, statics, heap, vmOutSlice, vmErrSlice,
                Optional.ofNullable(currentStepSourcePath), stdinConsumed, stdinOffset, threads,
                capture == null ? null : mainThread.uniqueID(), capture == null ? null : capture.event());
        if (session != null) {
            session.commit(snapshot);
        } // if
        for (ThreadReference thread : captured.liveThreads()) {
            frameCalls.arm(thread);
        } // for
        return snapshot;
    } // capture

    /**
     * Captures all selected stacks into a shared heap traversal.
     *
     * @param mainThread Event thread.
     * @param sourceAnalysis Source metadata.
     * @param metadata Inferred object types.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @param harnessClassLoader Harness loader for legacy jobs.
     * @param frameCalls Per-job frame call-identity tracker.
     * @return Captured application thread states and live threads.
     * @throws IncompatibleThreadStateException If stacks cannot be read.
     * @throws AbsentInformationException If debug information is unavailable.
     * @throws ClassNotLoadedException If a referenced type is unavailable.
     */
    private static CapturedStacks collectThreadStacks(ThreadReference mainThread,
            SourceAnalysis sourceAnalysis, ReifiedTypeMetadata metadata, HeapInspection heapInspection,
            ClassLoaderReference harnessClassLoader, FrameCallTracker frameCalls)
            throws IncompatibleThreadStateException, AbsentInformationException, ClassNotLoadedException {
        TraceSession session = TraceSession.current();
        ThreadCapture capture = session == null ? null : session.threadCapture();
        AstTypeResolver astTypeResolver = sourceAnalysis.astTypeResolver();
        if (capture == null) {
            prepassObjectTypes(mainThread, astTypeResolver, metadata, harnessClassLoader);
            List<StackSnapshot> stack = collectStackSnapshots(mainThread, astTypeResolver, metadata,
                    sourceAnalysis,
                    heapInspection, harnessClassLoader, frameCalls);
            return new CapturedStacks(List.of(new ExecutionSnapshot.ThreadSnapshot(0, "", "", stack)),
                    List.of(mainThread));
        } // if
        List<ThreadReference> capturedThreads = capture.threads(mainThread);
        long frameCount = 0;
        for (ThreadReference thread : capturedThreads) {
            frameCount += thread.frameCount();
            session.checkThreadCounts(capturedThreads.size(), frameCount);
        } // for
        List<ExecutionSnapshot.ThreadSnapshot> threads = new ArrayList<>();
        for (ThreadReference thread : capturedThreads) {
            prepassObjectTypes(thread, astTypeResolver, metadata, harnessClassLoader);
        } // for
        for (ThreadReference thread : capturedThreads) {
            List<StackSnapshot> stack = collectStackSnapshots(thread, astTypeResolver, metadata,
                    sourceAnalysis,
                    heapInspection, harnessClassLoader, frameCalls);
            threads.add(new ExecutionSnapshot.ThreadSnapshot(thread.uniqueID(), thread.name(),
                    ThreadCapture.state(thread), stack));
        } // for
        if (capture.isDying(mainThread)) {
            frameCalls.forget(mainThread.uniqueID());
            threads.add(new ExecutionSnapshot.ThreadSnapshot(mainThread.uniqueID(), mainThread.name(), "TERMINATED",
                    List.of()));
        } // if

        return new CapturedStacks(threads, capturedThreads);
    } // collectThreadStacks

    /**
     * Begins snapshot accounting and synchronizes job output prior to heap inspection.
     *
     * @param session The active trace session.
     * @param output Per-job output owner.
     * @param mainThread The main thread reference.
     */
    private static void prepareSessionAndStreams(TraceSession session, ThreadReference mainThread, JobOutput output) {
        if (session != null) {
            session.beginSnapshot();
        } // if
        if (TraceSession.mayInvoke()) {
            flushTargetStreams(mainThread.virtualMachine(), mainThread);
        } // if
        output.drain(0, 0);
    } // prepareSessionAndStreams

    /**
     * Resolves the source file path for the current executing step.
     *
     * @param mainThread Main thread reference.
     * @return Source file path or null.
     */
    private static String resolveStepSourcePath(ThreadReference mainThread) {
        try {
            if (!mainThread.frames().isEmpty()) {
                try {
                    return mainThread.frame(0).location().sourcePath();
                } catch (AbsentInformationException e) {
                    try {
                        return mainThread.frame(0).location().sourceName();
                    } catch (AbsentInformationException ignored) {
                        return null;
                    } // try
                } // try
            } // if
        } catch (IncompatibleThreadStateException ignored) {
            return null;
        } // try
        return null;
    } // resolveStepSourcePath

    /**
     * Returns true if declaring class corresponds to internal coordinator harness or reflection. Student classes named
     * GuestHarness are preserved unless loaded by the known harness loader.
     *
     * @param declaringType Declaring ReferenceType.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @return True if frame should be filtered from student trace.
     */
    private static boolean isGuestHarnessOrReflect(ReferenceType declaringType,
            ClassLoaderReference harnessClassLoader) {
        String declaringClassFqn = declaringType.name();
        if (declaringClassFqn.startsWith("jdk.internal.reflect.") || declaringClassFqn.startsWith("java.lang.reflect.")
                || declaringClassFqn.equals("java.lang.Thread")) {
            return true;
        } // if
        return isHarnessClass(declaringType, harnessClassLoader);
    } // isGuestHarnessOrReflect

    /**
     * Returns true for the internal guest harness or one of its nested or hidden classes, loaded by the harness loader.
     *
     * @param type Declaring type.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @return True when the type belongs to the reusable guest harness.
     */
    private static boolean isHarnessClass(ReferenceType type, ClassLoaderReference harnessClassLoader) {
        String name = type.name();
        if (name.equals("cs1302.tracer.internal.guest.GuestHarness")
                || name.startsWith("cs1302.tracer.internal.guest.GuestHarness$")) {
            return harnessClassLoader != null && harnessClassLoader.equals(type.classLoader());
        } // if
        return false;
    } // isHarnessClass

    /**
     * Marks JDK frames that the reusable guest harness uses to load and start the submitted program, such as
     * {@code Class.forName} while it initializes the main class. A marked frame belongs to a contiguous run of
     * bootstrap-loaded frames whose nearest outer frame not loaded by the bootstrap loader is the harness, and whose
     * outermost frame, the harness's direct callee, is a {@linkplain #isStartupCall startup call}. JDK frames that
     * submitted code calls have that submitted code as their nearest such outer frame and stay unmarked, as do JDK
     * frames under other harness calls, such as uncaught-exception printing that reaches an overridden
     * {@code getMessage}. Dedicated guests have no harness loader, so nothing is marked.
     *
     * @param frames Suspended frames, newest first.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @return Per-frame flags, indexed like {@code frames}; true marks a frame to omit.
     */
    static boolean[] harnessCalledFrames(List<StackFrame> frames, ClassLoaderReference harnessClassLoader) {
        boolean[] hidden = new boolean[frames.size()];
        if (harnessClassLoader == null) {
            return hidden;
        } // if
        boolean callerIsHarness = false;
        boolean startupRun = false;
        for (int i = frames.size() - 1; i >= 0; i--) {
            Method method = frames.get(i).location().method();
            ReferenceType type = method.declaringType();
            if (type.classLoader() != null) {
                callerIsHarness = isHarnessClass(type, harnessClassLoader);
                startupRun = false;
            } else {
                if (callerIsHarness) {
                    startupRun = isStartupCall(method);
                    callerIsHarness = false;
                } // if
                hidden[i] = startupRun;
            } // if
        } // for
        return hidden;
    } // harnessCalledFrames

    /**
     * Returns true for the JDK entry points the harness calls to load and start a job: {@code Class.forName}, which
     * initializes the main class, and the reflective {@code Method.invoke} and {@code Constructor.newInstance}.
     *
     * @param method Harness's direct JDK callee.
     * @return True when the call loads or starts the submitted program.
     */
    private static boolean isStartupCall(Method method) {
        String owner = method.declaringType().name();
        String name = method.name();
        return owner.equals("java.lang.Class") && name.equals("forName")
                || owner.equals("java.lang.reflect.Method") && name.equals("invoke")
                || owner.equals("java.lang.reflect.Constructor") && name.equals("newInstance");
    } // isStartupCall

    /**
     * Restricts multithread frames to submitted classes.
     *
     * @param type Declaring class.
     * @return True when the declaring class should be inspected.
     */
    private static boolean isCapturedClass(ReferenceType type) {
        TraceSession session = TraceSession.current();
        return session == null || session.threadCapture() == null
                || session.threadCapture().applicationClass(type.name());
    } // isCapturedClass

    /**
     * Pre-pass over frames to propagate types from AST allocations into metadata.
     *
     * @param mainThread Suspended thread.
     * @param astTypeResolver AstTypeResolver instance.
     * @param metadata Snapshot-owned reified type evidence.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @throws IncompatibleThreadStateException On thread state error.
     * @throws AbsentInformationException On absent debug info.
     * @throws ClassNotLoadedException On unloaded class.
     */
    private static void prepassObjectTypes(ThreadReference mainThread, AstTypeResolver astTypeResolver,
            ReifiedTypeMetadata metadata, ClassLoaderReference harnessClassLoader)
            throws IncompatibleThreadStateException, AbsentInformationException, ClassNotLoadedException {

        List<StackFrame> frameList = mainThread.frames();
        ReifiedTypeMetadata.FrameBindings contexts = metadata.frames(frameList);
        boolean[] harnessCalled = harnessCalledFrames(frameList, harnessClassLoader);
        for (int i = 0; i < frameList.size(); i++) {
            StackFrame frame = frameList.get(i);
            ReferenceType declaringType = frame.location().method().declaringType();
            if (harnessCalled[i] || isGuestHarnessOrReflect(declaringType, harnessClassLoader)
                    || !isCapturedClass(declaringType)) {
                continue;
            } // if
            String declaringClassFqn = declaringType.name();
            String methodName = frame.location().method().name();
            int currentLine = frame.location().lineNumber();

            if ("<init>".equals(methodName) && i + 1 < frameList.size()) {
                StackFrame caller = frameList.get(i + 1);
                String callerClass = caller.location().method().declaringType().name();
                int callerLine = caller.location().lineNumber();
                Optional<String> allocType = astTypeResolver.getAllocationType(callerClass, callerLine);
                if (allocType.isPresent() && frame.thisObject() instanceof ObjectReference frameThis) {
                    String candidate = allocType.get();
                    String rawAlloc = AstTypeResolver.extractRawTypeName(candidate);
                    String runtimeClass = frameThis.referenceType().name();
                    if (AstTypeResolver.rawTypeMatches(runtimeClass, rawAlloc)) {
                        metadata.recordFallback(frameThis.uniqueID(), candidate);
                    } // if
                } // if
            } // if

            Optional<String> allocType = astTypeResolver.getAllocationType(declaringClassFqn, currentLine);

            prepassFrameVariables(frame, allocType, astTypeResolver, metadata, contexts);

            if (frame.thisObject() instanceof ObjectReference frameThis) {
                if (metadata.typeOf(frameThis.uniqueID()) == null) {
                    Optional<AstTypeResolver.ClassGenericInfo> info = astTypeResolver
                            .getClassGenericInfo(declaringClassFqn);
                    if (info.isPresent() && info.get().typeParameters().isEmpty()) {
                        metadata.recordFallback(frameThis.uniqueID(), declaringClassFqn);
                    } // if
                } // if
            } // if
        } // for
    } // prepassObjectTypes

    /**
     * Prepass inspection of visible variables in a stack frame.
     *
     * @param frame Stack frame.
     * @param allocType Optional allocation type at line.
     * @param astTypeResolver AstTypeResolver instance.
     * @param metadata Snapshot-owned reified type evidence.
     * @param contexts Extraction-local invocation contexts.
     * @throws AbsentInformationException On absent debug info.
     */
    private static void prepassFrameVariables(StackFrame frame, Optional<String> allocType,
            AstTypeResolver astTypeResolver, ReifiedTypeMetadata metadata, ReifiedTypeMetadata.FrameBindings contexts)
            throws AbsentInformationException {
        List<LocalVariable> variables;
        try {
            variables = frame.visibleVariables();
        } catch (AbsentInformationException ignored) {
            return;
        } // try
        for (LocalVariable lv : variables) {
            Value val = frame.getValue(lv);
            if (val instanceof ObjectReference or) {
                prepassVariableReference(frame, lv, or, allocType, astTypeResolver, metadata, contexts.bindings(frame));
            } // if
        } // for
    } // prepassFrameVariables

    /**
     * Prepass inspection of a single variable object reference.
     *
     * @param frame Stack frame.
     * @param lv Local variable.
     * @param or Object reference.
     * @param allocType Optional allocation type at line.
     * @param astTypeResolver AstTypeResolver instance.
     * @param metadata Snapshot-owned reified type evidence.
     * @param bindings Current frame's lexical bindings.
     */
    private static void prepassVariableReference(StackFrame frame, LocalVariable lv, ObjectReference or,
            Optional<String> allocType, AstTypeResolver astTypeResolver, ReifiedTypeMetadata metadata,
            Map<String, String> bindings) {
        String runtimeFqn = or.referenceType().name();
        Optional<String> varType = astTypeResolver.resolveFrameVariableType(frame, lv.name());
        String candidateType = null;

        if (allocType.isPresent() && allocType.get().startsWith(runtimeFqn)) {
            candidateType = allocType.get();
        } else {
            if (varType.isPresent()) {
                String typeStr = varType.get();
                typeStr = AstTypeResolver.substituteType(typeStr, bindings);
                candidateType = astTypeResolver.reconcileRuntimeType(runtimeFqn, typeStr);
            } else {
                if (allocType.isPresent()) {
                    candidateType = astTypeResolver.reconcileRuntimeType(runtimeFqn, allocType.get());
                } // if
            } // if
        } // if

        if (candidateType != null) {
            metadata.refine(or.uniqueID(), candidateType, runtimeFqn);
        } // if
    } // prepassVariableReference

    /**
     * Processes visible local variables in a single stack frame and appends their fields.
     *
     * @param frame Stack frame.
     * @param visibleVars Visible local variables.
     * @param observations Source observations for the captured location.
     * @param astTypeResolver AST type resolver.
     * @param metadata Snapshot-owned reified type evidence.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @param stackFrameFields Target list for frame fields.
     * @param contexts Extraction-local invocation contexts.
     * @throws ClassNotLoadedException If a variable class is not loaded.
     */
    private static void processStackFrameVariables(StackFrame frame, List<LocalVariable> visibleVars,
            SourceAnalysis.Observations observations,
            AstTypeResolver astTypeResolver, ReifiedTypeMetadata metadata, HeapInspection heapInspection,
            List<ExecutionSnapshot.Field> stackFrameFields,
            ReifiedTypeMetadata.FrameBindings contexts) throws ClassNotLoadedException {
        for (LocalVariable lv : visibleVars) {
            TraceSession.elements(1);
            boolean isFinal = observations.isFinal(lv.name());
            Optional<String> lvLambdaImplementation = observations.lambdaImplementation(lv.name());
            String resolvedTypeName = resolveLocalVariableType(frame, lv, astTypeResolver, contexts.bindings(frame));
            appendStackField(frame, lv, isFinal, resolvedTypeName, lvLambdaImplementation, metadata,
                    heapInspection, stackFrameFields);
        } // for
    } // processStackFrameVariables

    /**
     * Collects visible stack frames from a suspended thread, applying harness and capture-policy filtering.
     *
     * @param mainThread Suspended thread.
     * @param astTypeResolver AstTypeResolver instance.
     * @param metadata Snapshot-owned reified type evidence.
     * @param sourceAnalysis Source observations for captured locations.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @param harnessClassLoader Internal harness class loader, or null for ordinary tracing.
     * @param frameCalls Per-job frame call-identity tracker.
     * @return List of StackSnapshots in call order.
     * @throws IncompatibleThreadStateException On thread state error.
     * @throws AbsentInformationException On absent debug info.
     * @throws ClassNotLoadedException On unloaded class.
     */

    private static List<StackSnapshot> collectStackSnapshots(ThreadReference mainThread,
            AstTypeResolver astTypeResolver, ReifiedTypeMetadata metadata,
            SourceAnalysis sourceAnalysis,
            HeapInspection heapInspection, ClassLoaderReference harnessClassLoader,
            FrameCallTracker frameCalls)
            throws IncompatibleThreadStateException, AbsentInformationException, ClassNotLoadedException {
        LinkedList<StackSnapshot> rawSnapshots = new LinkedList<>();
        LinkedList<Integer> emittedDepths = new LinkedList<>();
        List<StackFrame> frames = mainThread.frames();
        ReifiedTypeMetadata.FrameBindings contexts = metadata.frames(frames);
        boolean[] harnessCalled = harnessCalledFrames(frames, harnessClassLoader);
        for (int i = 0; i < frames.size(); i++) {
            StackFrame frame = frames.get(i);
            Method frameMethod = frame.location().method();
            ReferenceType declaringType = frameMethod.declaringType();
            if (harnessCalled[i] || isGuestHarnessOrReflect(declaringType, harnessClassLoader)
                    || !isCapturedClass(declaringType)) {
                continue;
            } // if
            TraceSession.elements(1);
            String declaringClassFqn = declaringType.name();
            SourceAnalysis.Observations observations = sourceAnalysis.observations(declaringClassFqn,
                    frameMethod.name(), frameMethod.argumentTypes().stream().map(Type::name).toList(),
                    frame.location().lineNumber());
            List<ExecutionSnapshot.Field> stackFrameFields = new ArrayList<>();
            List<LocalVariable> visibleVars;
            try {
                visibleVars = frame.visibleVariables();
            } catch (AbsentInformationException ignored) {
                continue;
            } // try
            processStackFrameVariables(frame, visibleVars, observations,
                    astTypeResolver, metadata, heapInspection, stackFrameFields, contexts);
            Optional<ThisObject> thisObject = resolveThisObject(frame, declaringClassFqn, metadata,
                    heapInspection);
            String frameSourcePath = resolveFrameSourcePath(frame);
            rawSnapshots.addFirst(new StackSnapshot(frame.location().method().name(), frame.location().lineNumber(),
                    stackFrameFields, thisObject, Optional.ofNullable(frameSourcePath)));
            emittedDepths.addFirst(frames.size() - 1 - i);
        } // for
        int[] callIds = frameCalls.assign(mainThread.uniqueID(), frames.size(), emittedDepths);
        List<StackSnapshot> stackSnapshots = new ArrayList<>(rawSnapshots.size());
        int index = 0;
        for (StackSnapshot snapshot : rawSnapshots) {
            stackSnapshots.add(new StackSnapshot(snapshot.methodName(), snapshot.methodLine(),
                    snapshot.visibleVariables(), snapshot.thisObject(), snapshot.sourcePath(), callIds[index++]));
        } // for
        return stackSnapshots;
    } // collectStackSnapshots

    /**
     * Resolves the source path of a StackFrame.
     *
     * @param frame The StackFrame.
     * @return Source file path or null.
     */
    private static String resolveFrameSourcePath(StackFrame frame) {
        try {
            return frame.location().sourcePath();
        } catch (AbsentInformationException e) {
            try {
                return frame.location().sourceName();
            } catch (AbsentInformationException ignored) {
                return null;
            } // try
        } // try
    } // resolveFrameSourcePath

    /**
     * Resolves declared type for a local variable.
     *
     * @param frame StackFrame.
     * @param lv LocalVariable.
     * @param astTypeResolver AstTypeResolver.
     * @param bindings Current frame's lexical bindings.
     * @return Resolved type name string.
     */
    private static String resolveLocalVariableType(StackFrame frame, LocalVariable lv, AstTypeResolver astTypeResolver,
            Map<String, String> bindings) {
        String resolvedTypeName = lv.typeName();
        Optional<String> astType = astTypeResolver.resolveFrameVariableType(frame, lv.name());
        if (astType.isPresent()) {
            String candidate = astType.get();
            candidate = AstTypeResolver.substituteType(candidate, bindings);
            resolvedTypeName = candidate;
        } // if
        return resolvedTypeName;
    } // resolveLocalVariableType

    /**
     * Appends a stack variable field to the snapshot fields list.
     *
     * @param frame StackFrame.
     * @param lv LocalVariable.
     * @param isFinal True if variable is final.
     * @param resolvedTypeName Resolved type name.
     * @param lvLambdaImplementation Optional lambda implementation.
     * @param metadata Snapshot-owned reified type evidence.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @param stackFrameFields Target fields list.
     */
    private static void appendStackField(StackFrame frame, LocalVariable lv, boolean isFinal, String resolvedTypeName,
            Optional<String> lvLambdaImplementation, ReifiedTypeMetadata metadata,
            HeapInspection heapInspection, List<ExecutionSnapshot.Field> stackFrameFields) {
        switch (frame.getValue(lv)) {
        case PrimitiveValue pv -> stackFrameFields.add(new ExecutionSnapshot.Field(isFinal, resolvedTypeName, lv.name(),
                HeapInspection.primitive(pv)));
        case ObjectReference or when lvLambdaImplementation.isPresent() -> {
            stackFrameFields.add(new ExecutionSnapshot.Field(isFinal, resolvedTypeName, lv.name(),
                    new TraceValue.Reference(or.uniqueID())));
            heapInspection.sourceLambda(or, lvLambdaImplementation.get());
        } // case
        case ObjectReference or -> {
            if (resolvedTypeName != null) {
                metadata.refineDeclared(or, resolvedTypeName);
            } // if
            stackFrameFields.add(new ExecutionSnapshot.Field(isFinal, resolvedTypeName, lv.name(),
                    new TraceValue.Reference(or.uniqueID())));
            heapInspection.encounter(or);
        } // case
        case null -> stackFrameFields
                .add(new ExecutionSnapshot.Field(isFinal, resolvedTypeName, lv.name(), new TraceValue.Null()));
        default -> {
            // do nothing
        } // default
        } // switch
    } // appendStackField

    /**
     * Resolves the thisObject for a stack frame.
     *
     * @param frame StackFrame.
     * @param declaringClassFqn Declaring class FQN.
     * @param metadata Snapshot-owned reified type evidence.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @return Optional containing ThisObject.
     */
    private static Optional<ThisObject> resolveThisObject(StackFrame frame, String declaringClassFqn,
            ReifiedTypeMetadata metadata, HeapInspection heapInspection) {
        if (frame.thisObject() instanceof ObjectReference frameThis) {
            String thisType = declaringClassFqn;
            if (metadata.typeOf(frameThis.uniqueID()) != null) {
                thisType = metadata.typeOf(frameThis.uniqueID());
            } // if
            TraceValue.Reference thisReference = new TraceValue.Reference(frameThis.uniqueID());
            heapInspection.encounter(frameThis);
            return Optional.of(new ThisObject(thisType, thisReference));
        } // if
        return Optional.empty();
    } // resolveThisObject

    /**
     * Orders loaded classes for static-field presentation, independent of class-prepare order and JDI hashing.
     * Classes are sorted by binary name using {@link String#compareTo(String)}, which compares UTF-16 code units
     * without locale rules. The sort is stable, so classes with the same binary name keep their input order. The
     * supplied collection is not modified.
     *
     * @param loadedClasses Loaded reference types in class-prepare order.
     * @return A new list of the same types in presentation order.
     */
    private static List<ReferenceType> staticPresentationOrder(Iterable<ReferenceType> loadedClasses) {
        List<ReferenceType> ordered = new ArrayList<>();
        loadedClasses.forEach(ordered::add);
        ordered.sort(Comparator.comparing(ReferenceType::name));
        return ordered;
    } // staticPresentationOrder

    /**
     * Collects the static fields declared by the supplied loaded classes. Every loaded class is a submitted class, so
     * each captured static field is one storage location listed once, under the binary name of the class that declares
     * it. Supertype statics are not repeated under subclasses, and statics declared by JDK or binary-dependency
     * supertypes are never listed. Classes are visited in {@linkplain #staticPresentationOrder(Iterable) presentation
     * order}; within each class, fields keep the class-file order reported by {@link ReferenceType#fields()}. Names
     * are therefore unique unless two loaded classes share one binary name, which the event loops prevent by admitting
     * only the job class loader's definitions. A field with a reconstructed lambda initializer shows that source text
     * only while it holds the object the initializer stored, as {@link StaticLambdaOrigins} recorded; any other value
     * is captured like an ordinary static.
     *
     * @param loadedClasses Loaded submitted reference types.
     * @param sourceAnalysis Precomputed source analysis.
     * @param heapInspection Snapshot-owned reachable-heap inspection.
     * @return List of static Field snapshots in presentation order.
     */
    private static List<ExecutionSnapshot.Field> collectStatics(Iterable<ReferenceType> loadedClasses,
            SourceAnalysis sourceAnalysis, HeapInspection heapInspection) {
        List<ExecutionSnapshot.Field> statics = new ArrayList<>();
        for (ReferenceType loadedClass : staticPresentationOrder(loadedClasses)) {
            // fields() lists only declared fields, so loadedClass is also the declaring class used for the
            // name and the source-lambda lookup.
            for (Field f : loadedClass.fields()) {
                TraceSession.elements(1);
                if (!f.isStatic()) {
                    continue;
                } // if
                Optional<String> lambdaImplementation = sourceAnalysis
                        .findStaticLambdaImplementation(loadedClass.name(), f.name());
                String fieldName = String.join(".", loadedClass.name(), f.name());
                switch (loadedClass.getValue(f)) {
                case PrimitiveValue pv -> statics.add(new ExecutionSnapshot.Field(f.isFinal(), f.typeName(), fieldName,
                        HeapInspection.primitive(pv)));
                case ObjectReference or when lambdaImplementation.isPresent()
                        && StaticLambdaOrigins.holdsInitializer(f, or) -> {
                    heapInspection.sourceLambda(or, lambdaImplementation.get());
                    statics.add(new ExecutionSnapshot.Field(f.isFinal(), f.typeName(), fieldName,
                            new TraceValue.Reference(or.uniqueID())));
                } // case
                case ObjectReference or -> {
                    statics.add(new ExecutionSnapshot.Field(f.isFinal(), f.typeName(), fieldName,
                            new TraceValue.Reference(or.uniqueID())));
                    heapInspection.encounter(or);
                } // case
                case null -> statics
                        .add(new ExecutionSnapshot.Field(f.isFinal(), f.typeName(), fieldName, new TraceValue.Null()));
                default -> {
                    // do nothing
                } // default
                } // switch
            } // for
        } // for
        return statics;
    } // collectStatics

    /**
     * Flushes standard output and standard error in the target VM via JDI method invocation, unless another thread
     * may hold a lock that the flushes would wait for, or a stream's output goes to a JDK destination other than a
     * file. The capture's event has suspended every thread, and the flushes run with
     * {@link ObjectReference#INVOKE_SINGLE_THREADED}, so unless a flush stalls, no other thread runs between these
     * checks and the end of both flushes, and none can take a lock after them. {@link #usingStreams} checks every
     * other live thread, including JVM system threads, since a finalizer or cleaner action can print, and skips both
     * flushes; {@link #flushable} skips the flush of one stream. A flush that still waits, for something that the
     * checks cannot see, lets the other threads run once it has stalled; see {@link GuestInvocation}. Output that a
     * skipped flush leaves buffered reaches a later step, and the job's output is drained in full when it ends.
     *
     * @param vm The JDI VirtualMachine.
     * @param thread The suspended thread on which to invoke flush.
     */
    private static void flushTargetStreams(VirtualMachine vm, ThreadReference thread) {
        if (vm == null || thread == null || !thread.isSuspended()) {
            return;
        } // if
        try {
            List<ReferenceType> systemClasses = vm.classesByName("java.lang.System");
            if (systemClasses.isEmpty() || usingStreams(otherThreads(vm, thread))) {
                return;
            } // if
            ReferenceType systemClass = systemClasses.get(0);
            flushPrintStreamField(systemClass, "out", thread);
            flushPrintStreamField(systemClass, "err", thread);
        } catch (Exception e) {
            // Graceful degradation: do not interrupt tracing if flush invocation fails
        } // try
    } // flushTargetStreams

    /**
     * Returns every live thread of a guest but the given one, JVM system threads and virtual threads included.
     *
     * @param vm Guest.
     * @param thread Thread to leave out.
     * @return The other live threads.
     */
    private static List<ThreadReference> otherThreads(VirtualMachine vm, ThreadReference thread) {
        List<ThreadReference> others = new ArrayList<>(vm.allThreads());
        others.remove(thread);
        return others;
    } // otherThreads

    /**
     * Returns true when any of the given suspended threads may hold a lock of an output stream or writer: it is
     * suspended in a method that a subclass of {@code java.io.OutputStream} or {@code java.io.Writer} declares or
     * inherits from one, such as {@code PrintStream.println} or a {@code printf} that is running a submitted
     * {@code toString}, or it owns the monitor of such a stream or writer, as a thread in a {@code synchronized} block
     * on {@code System.out} does. The JDK's streams and writers take their own locks, including the internal
     * {@code java.util.concurrent} locks that some JDKs give them, only inside their methods, and the flush of a chain
     * of JDK streams that ends at a {@code java.io.FileOutputStream} waits only for the locks of those streams, so
     * these checks find every thread that can block it; {@link #flushable} refuses a chain that ends at another JDK
     * stream, such as a pipe, whose writer waits for its reader. {@link ThreadReference#ownedMonitors} reports virtual
     * threads' monitors too, which {@link ObjectReference#owningThread} does not from Java 23. A JDK internal lock that
     * is held outside stream methods, as {@code Throwable.printStackTrace} holds a print stream's on Java 21, is also
     * {@link #flushable}'s concern. A stack or monitor list that cannot be read, because the thread is running or has
     * ended or the guest cannot report monitors, counts as showing no stream.
     *
     * @param threads Threads to check.
     * @return Whether one of them is using a stream.
     */
    static boolean usingStreams(List<ThreadReference> threads) {
        Map<ReferenceType, Boolean> streams = new HashMap<>();
        Predicate<ReferenceType> stream = type -> streams.computeIfAbsent(type, SnapshotCapture::stream);
        for (ThreadReference other : threads) {
            if (writing(other, stream) || ownsStream(other, stream)) {
                return true;
            } // if
        } // for
        return false;
    } // usingStreams

    /**
     * Returns true when a thread is suspended in a method of an output stream or writer.
     *
     * @param thread Thread to check.
     * @param stream Selects output stream and writer types.
     * @return Whether a frame of the thread runs a stream or writer method.
     */
    private static boolean writing(ThreadReference thread, Predicate<ReferenceType> stream) {
        try {
            for (StackFrame frame : thread.frames()) {
                if (stream.test(frame.location().declaringType())) {
                    return true;
                } // if
            } // for
        } catch (IncompatibleThreadStateException | RuntimeException unreadable) {
            // A running or ended thread's stack cannot be read.
        } // try
        return false;
    } // writing

    /**
     * Returns true when a thread owns the monitor of an output stream or writer.
     *
     * @param thread Thread to check.
     * @param stream Selects output stream and writer types.
     * @return Whether the thread owns such a monitor.
     */
    private static boolean ownsStream(ThreadReference thread, Predicate<ReferenceType> stream) {
        try {
            for (ObjectReference monitor : thread.ownedMonitors()) {
                if (stream.test(monitor.referenceType())) {
                    return true;
                } // if
            } // for
        } catch (IncompatibleThreadStateException | RuntimeException unreadable) {
            // A running or ended thread's monitors, or those of a guest that cannot report them, cannot be read.
        } // try
        return false;
    } // ownsStream

    /**
     * Returns true for a subclass of {@code java.io.OutputStream} or {@code java.io.Writer}, or one of those classes.
     *
     * @param type Declaring type of a running method, or type of an owned monitor.
     * @return Whether the type is an output stream or writer.
     */
    private static boolean stream(ReferenceType type) {
        for (ReferenceType next = type; next instanceof ClassType cls; next = cls.superclass()) {
            if (cls.name().equals("java.io.OutputStream") || cls.name().equals("java.io.Writer")) {
                return true;
            } // if
        } // for
        return false;
    } // stream

    /**
     * Flushes a specific PrintStream static field on java.lang.System with only the given thread running.
     *
     * @param systemClass The java.lang.System reference type.
     * @param fieldName The name of the field ("out" or "err").
     * @param thread The suspended thread on which to invoke flush.
     */
    private static void flushPrintStreamField(ReferenceType systemClass, String fieldName, ThreadReference thread) {
        try {
            Field field = systemClass.fieldByName(fieldName);
            if (field == null) {
                return;
            } // if
            Value val = systemClass.getValue(field);
            if (val instanceof ObjectReference printStreamRef && flushable(printStreamRef, thread)) {
                ReferenceType psType = printStreamRef.referenceType();
                List<Method> flushMethods = psType.methodsByName("flush", "()V");
                if (!flushMethods.isEmpty()) {
                    GuestInvocation.invoke(printStreamRef, thread, flushMethods.get(0), Collections.emptyList(),
                            ObjectReference.INVOKE_SINGLE_THREADED);
                } // if
            } // if
        } catch (Exception e) {
            // Graceful degradation: do not interrupt tracing if flush invocation fails
        } // try
    } // flushPrintStreamField

    /**
     * Returns true when a capture may flush a print stream, given the chain of streams that it writes to through
     * {@code FilterOutputStream.out}, such as the stream that a program-installed {@code System.out} wraps. The flush
     * is refused when a thread other than the given one holds the JDK internal lock of a print stream in the chain: on
     * JDKs that give an exact {@code java.io.PrintStream} such a lock, such as Java 21,
     * {@code Throwable.printStackTrace} holds it while it formats the stack trace, outside any stream method, for
     * example while a submitted {@code getMessage} takes steps; the lock is not a monitor, so {@link #usingStreams}
     * cannot see it. The flush is also refused when the chain ends at a JDK stream, one that the boot loader defines,
     * other than a {@code java.io.FileOutputStream} or a subclass of it, such as the {@code java.lang.System$Out} that
     * Java 25 gives the standard streams. Refused ends include a {@code PipedOutputStream}, a
     * {@code ByteArrayOutputStream}, a channel's or socket's stream, and a JDK filter stream that writes to no stream.
     * Such a flush adds nothing to the job's output, which the guest writes to the files of its standard streams, and
     * it can wait for another thread, or for the capturing thread itself: a pipe's writer waits until its reader makes
     * room, so no lock check can tell whether it would return. A chain that ends at a program's own stream is flushed.
     * A chain that reaches a stream again ends at the stream before it.
     *
     * @param stream Print stream to flush.
     * @param thread Thread that would flush it.
     * @return Whether the stream may be flushed.
     */
    static boolean flushable(ObjectReference stream, ThreadReference thread) {
        Set<ObjectReference> seen = new HashSet<>();
        ObjectReference end = stream;
        for (Value next = stream; next instanceof ObjectReference object && seen.add(object);
                next = declaredField(object, "java.io.FilterOutputStream", "out")) {
            ThreadReference owner = streamLockOwner(object);
            if (owner != null && !owner.equals(thread)) {
                return false;
            } // if
            end = object;
        } // for
        ReferenceType type = end.referenceType();
        if (type.classLoader() != null) {
            return true;
        } // if
        for (ReferenceType next = type; next instanceof ClassType cls; next = cls.superclass()) {
            if (cls.name().equals("java.io.FileOutputStream")) {
                return true;
            } // if
        } // for
        return false;
    } // flushable

    /**
     * Returns the thread that holds a print stream's JDK internal lock while the guest is suspended: an exact
     * {@code java.io.PrintStream}, on JDKs that give it such a lock, holds a {@code ReentrantLock} through its
     * {@code lock} field. A subclass, and a stream on JDKs without that field, lock the stream's monitor instead, which
     * {@link #usingStreams} checks.
     *
     * @param stream Output stream.
     * @return Owning thread, or null when the stream has no internal lock, no thread holds it, or its owner cannot be
     *     read.
     */
    static ThreadReference streamLockOwner(ObjectReference stream) {
        try {
            Value value = declaredField(stream, "java.io.PrintStream", "lock");
            for (String[] step : INTERNAL_LOCK_OWNER) {
                value = value instanceof ObjectReference object ? declaredField(object, step[0], step[1]) : null;
            } // for
            return value instanceof ThreadReference owner ? owner : null;
        } catch (RuntimeException unreadable) {
            return null;
        } // try
    } // streamLockOwner

    /**
     * Reads a field that a class declares, from an object of that class or a subclass.
     *
     * @param object Object.
     * @param declaringClass Binary name of the class that declares the field.
     * @param name Field name.
     * @return Field value, or null when the object's class is not that class or a subclass, or the class declares no
     *     such field.
     */
    static Value declaredField(ObjectReference object, String declaringClass, String name) {
        for (ReferenceType type = object.referenceType(); type instanceof ClassType cls; type = cls.superclass()) {
            if (cls.name().equals(declaringClass)) {
                Field field = cls.fieldByName(name);
                return field == null ? null : object.getValue(field);
            } // if
        } // for
        return null;
    } // declaredField

} // SnapshotCapture
