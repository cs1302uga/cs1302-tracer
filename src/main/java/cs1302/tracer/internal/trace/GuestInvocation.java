package cs1302.tracer.internal.trace;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.InvalidTypeException;
import com.sun.jdi.InvocationException;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ThreadGroupReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.ThreadStartEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.ThreadStartRequest;
import cs1302.tracer.internal.execution.TraceSession;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Makes every guest method call that the tracer itself makes, such as trusted heap inspection's accessor calls and
 * output flushing, while a helper thread takes the debugger events that the call and other guest threads raise.
 *
 * <p>JDI runs a call on a guest thread that an event suspended and returns only when that thread finishes the
 * method. Code the call runs can raise events: it can be the first code to load a submitted class, whose
 * class-prepare request suspends the guest, or it can hit a breakpoint, a method exit, an exception, or a static
 * lambda watchpoint. A call made with options {@code 0} also lets every other guest thread run, and their events
 * suspend the guest too. If no thread took those events and resumed the guest, the call would never return. An event
 * loop therefore {@linkplain #open opens} a scope with its class-prepare handling, and {@link #invoke} makes each call
 * on the event-loop thread while the scope's helper thread drains the event queue:
 *
 * <ul>
 * <li>a set that the invoking thread raises is inspection-internal: a class-prepare event is admitted as the loop
 * admits one, before the class's code can run, a static lambda watchpoint event is recorded, and every other event
 * produces no snapshot, input observation, or exception record; the set is then resumed;</li>
 * <li>a class-prepare set that another thread raises is admitted and resumed the same way, so a call that needs that
 * class cannot wait on a thread held at its preparation;</li>
 * <li>any other set that another thread raises is deferred: the loop's event source, {@link #nextDeferred}, serves
 * it before the queue, so the loop handles it as if it had arrived right after the capture. A suspending set is
 * held: its thread is suspended once more and the set is resumed, so the call can run. When the loop settles the
 * capture, before it resumes the set that it captured, the held set's {@code SUSPEND_ALL} suspension is restored, so
 * no thread runs between the capture and the deferred set's handling;</li>
 * <li>a VM death or disconnect set is deferred unresumed in place of every earlier deferred set, whose threads can no
 * longer be captured, so the job ends as it would if the guest had died between events.</li>
 * </ul>
 *
 * <p>JDWP sends each event and each call's reply from one agent thread in the order they occur, and JDI queues an event
 * before it delivers a later reply. When a call returns, the helper therefore handles every set already queued before
 * the event loop continues, so the call's class admissions and watchpoint records are complete before the capture goes
 * on: a static initializer that an output flush runs is recorded before the capture reads statics, and one that heap
 * inspection runs shows from the next capture, which reads statics again. The helper keeps draining until the loop
 * settles the capture, so a set that another thread raised just as a call returned cannot suspend the invoking thread
 * before a later call; between calls the helper only queues sets, and it resumes and handles them only while a call is
 * running, because a resume would invalidate the stack frames that the capture is reading.
 *
 * <p>A held thread can be one that the call needs, such as a thread that owns a monitor the call's code enters, and the
 * helper cannot tell whether it is. While threads are held, the helper therefore watches the invoking thread: each
 * event it raises, and each poll, every {@value #POLL_MILLIS} ms, that finds it
 * {@linkplain ThreadReference#THREAD_STATUS_RUNNING running}, shows that the call is progressing. JDWP reports a thread
 * that is handling an event as running, and an invoking thread is handling one until the call raises an event of its
 * own, so for a platform thread the helper also reads the status field that the JVM keeps in the thread's
 * {@code java.lang.Thread} object, which shows whether it is blocked, waiting, or sleeping. A call that has shown no
 * progress for {@value #STALL_LIMIT_MILLIS} ms, because its thread is blocked, waiting, or sleeping, is taken to be
 * waiting for a held thread; the stall counts from the first hold at the earliest, since a call that was already
 * stalled then was not waiting for that thread. A call that keeps progressing can still be spinning until a held thread
 * acts, so the helper also releases held threads once the call has raised {@value #EVENT_LIMIT} events of its own since
 * it first held one, or has run for {@value #HOLD_LIMIT_MILLIS} ms without raising one. The event limit depends only on
 * the code the call runs, not on how fast the guest runs it, so how long a call whose progress shows in its own events
 * keeps held threads does not depend on the machine's speed or load; only a stall, or a stretch of code that raises no
 * events, is measured in time. Either way the helper releases every held thread, whether or not the call needs it: a
 * held class-prepare set is admitted and resumed, and every other held set is dropped without a snapshot, input
 * observation, or exception record, as is any other thread's suspending set for the rest of that call. Their threads
 * have moved on, so the loop could no longer capture the state that the events reported. The helper checks after each
 * set it handles as well as at each poll. When the call ends, the event-loop thread tells its trace session that sets
 * were dropped, and the session adds a diagnostic to the result. A set that the loop
 * {@linkplain #open(VirtualMachine, ClassPrepareHandler, Predicate, Pausable) keeps}, the exit of the job's outermost
 * main call or a reusable guest's job-completion sentinel, is held like any other until the loop settles, but is never
 * released or dropped, and does not start the limits: the loop needs it to capture the final state or end the job, and
 * its thread has finished the job's code. Only a call that needs the main thread after its outermost main call returns,
 * such as one that enters the class monitor of a {@code synchronized} main method, can wait for such a set until the
 * deadline.
 *
 * <p>The calls listed by {@link #isPlatformAccessor} cannot run submitted code, load a class, or raise a requested
 * event, so they run with {@link ObjectReference#INVOKE_SINGLE_THREADED} and need no acknowledgement from the helper.
 * A {@linkplain #invokeQuietly quiet call} that is not a platform accessor pauses the job's breakpoint, method-exit,
 * and exception requests and adds {@link ObjectReference#INVOKE_SINGLE_THREADED} when no other thread of the job is
 * alive, so its own events, which produce no step, do not each cost a round trip with the helper and the call avoids
 * VM-wide resume/suspend walks of the guest debugger's object table. Callers that make several quiet calls in one
 * inspection step (such as inspecting a map's entries) may open a {@linkplain #quiet quiet batch} to check for other
 * job threads and pause requests once across those calls. Every other call keeps the options its caller chose. Any
 * non-platform call that runs with {@link ObjectReference#INVOKE_SINGLE_THREADED}, such as an output flush or an
 * isolated quiet call, leaves every other thread suspended, so no other thread can take a lock or raise an event
 * during it, but it waits for any lock or thread that a suspended thread holds or represents. The helper therefore
 * polls it: once it has run for {@value #STALL_LIMIT_MILLIS} ms without raising an event of its own, whatever its
 * thread's status, the helper resumes every other thread once, letting them run until the call returns as a call made
 * with options {@code 0} would, and handles their events as during any other call. Letting other threads run loses
 * nothing that a call made with options {@code 0} keeps, so a call that is merely slow may share too; time alone also
 * covers an invoking virtual thread, whose blocking JDWP does not report during a call. When the call returns, those
 * threads are suspended again before the helper's acknowledgement, so the capture goes on with them suspended. A thread
 * of the job that starts during a paused call enables the paused requests again before it runs any code, so its events
 * are deferred like any other thread's.
 *
 * <p>The helper runs handlers only while the event-loop thread waits inside a call or for the helper's
 * acknowledgement, and the scope's lock orders those handlers with the event loop, so tracer state such as loaded
 * classes, job requests, and static lambda records is never used by both threads at once. The handlers do not use the
 * thread's trace session. A cancellation or deadline ends a call whose guest code never returns as it ends any other
 * call: the session destroys the guest, the call fails, and the scope's close joins the helper. A call made without
 * an open scope, or for another VM, runs directly with its caller's options.
 */
final class GuestInvocation {

    /** How long a call may show no progress, in milliseconds, before threads held at deferred events are released. */
    static final long STALL_LIMIT_MILLIS = 500;

    /** How long a call may run without raising an event of its own, in milliseconds, while threads are held. */
    static final long HOLD_LIMIT_MILLIS = 5_000;

    /** How many events of its own a call may raise while threads are held before they are released. */
    static final int EVENT_LIMIT = 10_000;

    /** How often, in milliseconds, the helper checks a call's progress while threads are held. */
    static final long POLL_MILLIS = 50;

    /** The JVMTI thread-state bit that a platform thread's status field sets while the thread is runnable. */
    private static final int JVMTI_THREAD_STATE_RUNNABLE = 0x0004;

    /** Guest methods, by declaring class, that cannot run submitted code, load a class, or raise an event. */
    private static final Map<String, Set<String>> PLATFORM_ACCESSORS = Map.ofEntries(
            Map.entry("java.lang.Boolean", Set.of("booleanValue()Z")),
            Map.entry("java.lang.Byte", Set.of("byteValue()B")),
            Map.entry("java.lang.Character", Set.of("charValue()C")),
            Map.entry("java.lang.Short", Set.of("shortValue()S")),
            Map.entry("java.lang.Integer", Set.of("intValue()I")),
            Map.entry("java.lang.Long", Set.of("longValue()J")),
            Map.entry("java.lang.Float", Set.of("floatValue()F")),
            Map.entry("java.lang.Double", Set.of("doubleValue()D")),
            Map.entry("java.lang.Enum", Set.of("hashCode()I")),
            Map.entry("java.util.HashMap$Node", Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")),
            Map.entry("java.util.TreeMap$Entry", Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")),
            Map.entry("java.util.AbstractMap$SimpleEntry",
                    Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")),
            Map.entry("java.util.AbstractMap$SimpleImmutableEntry",
                    Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")),
            Map.entry("java.util.KeyValueHolder", Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")),
            Map.entry("java.util.concurrent.ConcurrentHashMap$Node",
                    Set.of("getKey()Ljava/lang/Object;", "getValue()Ljava/lang/Object;")));

    /** The scope opened by the event loop running on this thread, if any. */
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    /** Prevents utility construction. */
    private GuestInvocation() {} // GuestInvocation

    /** Admits a prepared class, as the event loop that opened the scope admits one. */
    @FunctionalInterface
    interface ClassPrepareHandler {

        /**
         * Handles a class-prepare event while the guest remains suspended by it.
         *
         * @param event Class-prepare event.
         * @throws AbsentInformationException If the prepared class lacks line information.
         */
        void prepared(ClassPrepareEvent event) throws AbsentInformationException;

    } // ClassPrepareHandler

    /**
     * A loop's job events that a {@linkplain #invokeQuietly quiet call} pauses while no other thread can raise them.
     *
     * @param requests Supplies the job's event requests. A quiet call pauses the enabled breakpoint, method-exit, and
     *     exception requests among them; it never pauses class-prepare or static lambda watchpoint requests.
     * @param threads Selects the live threads, other than JVM system threads, that can raise the job's events.
     */
    record Pausable(Supplier<? extends Collection<? extends EventRequest>> requests,
            Predicate<ThreadReference> threads) {

        /** Pauses nothing. */
        static final Pausable NONE = new Pausable(List::of, thread -> true);

        /**
         * Returns a dedicated guest's pausable events: every breakpoint, method-exit, and exception request, raised by
         * any thread that is not a JVM system thread.
         *
         * @param vm Dedicated guest.
         * @return Pausable events.
         */
        static Pausable dedicated(VirtualMachine vm) {
            return new Pausable(() -> {
                EventRequestManager manager = vm.eventRequestManager();
                List<EventRequest> all = new ArrayList<>(manager.breakpointRequests());
                all.addAll(manager.methodExitRequests());
                all.addAll(manager.exceptionRequests());
                return all;
            }, thread -> true);
        } // dedicated

    } // Pausable

    /** A guest call made on the event-loop thread with options chosen by the scope. */
    @FunctionalInterface
    interface OptionsCall {

        /**
         * Makes the call with the given JDI invocation options.
         *
         * @param options JDI invocation options.
         * @return Returned value.
         * @throws InvalidTypeException If an argument has the wrong type.
         * @throws ClassNotLoadedException If an argument type is not loaded.
         * @throws IncompatibleThreadStateException If the thread is not suspended by an event.
         * @throws InvocationException If the guest method throws.
         */
        Value call(int options) throws InvalidTypeException, ClassNotLoadedException, IncompatibleThreadStateException,
                InvocationException;

    } // OptionsCall

    /** A guest call made on the event-loop thread. */
    @FunctionalInterface
    interface Call {

        /**
         * Makes the call.
         *
         * @return Returned value.
         * @throws InvalidTypeException If an argument has the wrong type.
         * @throws ClassNotLoadedException If an argument type is not loaded.
         * @throws IncompatibleThreadStateException If the thread is not suspended by an event.
         * @throws InvocationException If the guest method throws.
         */
        Value call() throws InvalidTypeException, ClassNotLoadedException, IncompatibleThreadStateException,
                InvocationException;

    } // Call

    /**
     * Opens a scope on the calling event-loop thread for the guest calls its captures make, keeping the sets that the
     * loop needs to end its job.
     *
     * @param vm Guest whose events the loop takes.
     * @param handler The loop's class-prepare handling.
     * @param kept Selects suspending sets of other threads that are held during a call and never released or dropped.
     * @param pausable The job events that quiet calls pause.
     * @return Scope to close when the loop ends.
     */
    static Scope open(VirtualMachine vm, ClassPrepareHandler handler, Predicate<EventSet> kept, Pausable pausable) {
        return open(vm, handler, kept, pausable, System::nanoTime);
    } // open

    /**
     * Opens a scope that measures the hold and stall limits with a given clock.
     *
     * @param vm Guest whose events the loop takes.
     * @param handler The loop's class-prepare handling.
     * @param kept Selects suspending sets of other threads that are held during a call and never released or dropped.
     * @param pausable The job events that quiet calls pause.
     * @param clock Monotonic time in nanoseconds.
     * @return Scope to close when the loop ends.
     */
    static Scope open(VirtualMachine vm, ClassPrepareHandler handler, Predicate<EventSet> kept, Pausable pausable,
            LongSupplier clock) {
        Scope scope = new Scope(vm, handler, kept, pausable, clock, CURRENT.get());
        CURRENT.set(scope);
        return scope;
    } // open

    /**
     * Returns true for a JVM system thread, which runs no job code unless the job hands it some, as a finalizer or a
     * cleaner action does: a daemon thread in a top-level thread group, such as the reference handler or the signal
     * dispatcher, or in the JDK's group for innocuous threads, such as the common cleaner. The JVM starts no other
     * thread in those groups, so a program's thread created there is not a daemon unless the program made it one. A
     * thread whose daemon status cannot be read counts by its group alone. A thread without a group has ended.
     *
     * @param thread Live guest thread.
     * @return Whether the thread is a JVM system thread.
     */
    static boolean systemThread(ThreadReference thread) {
        ThreadGroupReference group = thread.threadGroup();
        if (group == null) {
            return true;
        } // if
        if (group.parent() != null && !group.name().equals("InnocuousThreadGroup")) {
            return false;
        } // if
        try {
            Value holder = SnapshotCapture.declaredField(thread, "java.lang.Thread", "holder");
            return !(holder instanceof ObjectReference fields && SnapshotCapture.declaredField(fields,
                    "java.lang.Thread$FieldHolder", "daemon") instanceof BooleanValue daemon && !daemon.value());
        } catch (RuntimeException unreadable) {
            return true;
        } // try
    } // systemThread

    /**
     * Returns the live threads of a guest, other than the given one, that are neither system threads nor excluded.
     *
     * @param vm Guest.
     * @param thread Thread to leave out.
     * @param system Selects JVM system threads.
     * @param job Selects threads that can run the job's code.
     * @return Matching live threads.
     */
    private static List<ThreadReference> others(VirtualMachine vm, ThreadReference thread,
            Predicate<ThreadReference> system, Predicate<ThreadReference> job) {
        List<ThreadReference> others = new ArrayList<>();
        for (ThreadReference other : vm.allThreads()) {
            try {
                if (!other.equals(thread) && !system.test(other) && job.test(other)) {
                    others.add(other);
                } // if
            } catch (ObjectCollectedException ended) {
                // A thread that has ended raises no events.
            } // try
        } // for
        return others;
    } // others

    /**
     * Returns true for a method on the allow-list of calls that cannot run submitted code, load a class, or raise a
     * requested event: the value getter of an exact {@code java.lang} primitive wrapper class, the final
     * {@code java.lang.Enum.hashCode}, and {@code getKey}/{@code getValue} declared directly by standard JDK
     * {@code Map.Entry} classes (a subclass override has a different declaring class). Submitted code cannot define
     * classes in {@code java.lang} or {@code java.util}.
     *
     * @param method Method to call.
     * @return Whether the method is on the allow-list.
     */
    static boolean isPlatformAccessor(Method method) {
        Set<String> allowed = PLATFORM_ACCESSORS.get(method.declaringType().name());
        return allowed != null && allowed.contains(method.name() + method.signature());
    } // isPlatformAccessor

    /**
     * Invokes a guest instance method, taking the events it raises when an event loop on this thread opened a scope
     * for the object's VM.
     *
     * @param object Receiver.
     * @param thread Thread suspended by the event being handled.
     * @param method Method to invoke.
     * @param arguments Arguments.
     * @param options JDI invocation options for a call that is not a platform accessor.
     * @return Returned value.
     * @throws InvalidTypeException If an argument has the wrong type.
     * @throws ClassNotLoadedException If an argument type is not loaded.
     * @throws IncompatibleThreadStateException If the thread is not suspended by an event.
     * @throws InvocationException If the guest method throws.
     */
    static Value invoke(ObjectReference object, ThreadReference thread, Method method,
            List<? extends Value> arguments, int options) throws InvalidTypeException, ClassNotLoadedException,
            IncompatibleThreadStateException, InvocationException {
        Scope scope = scope(object.virtualMachine());
        if (scope == null) {
            return object.invokeMethod(thread, method, arguments, options);
        } // if
        if (isPlatformAccessor(method)) {
            return scope.call(thread, false, false, false, () -> object.invokeMethod(thread, method, arguments,
                    ObjectReference.INVOKE_SINGLE_THREADED));
        } // if
        return scope.call(thread, true, false, singleThreaded(options), () -> object.invokeMethod(thread, method,
                arguments, options));
    } // invoke

    /**
     * Invokes a guest instance method quietly. Platform accessors run directly with
     * {@link ObjectReference#INVOKE_SINGLE_THREADED} without helper acknowledgement. Otherwise, when no thread but
     * the invoking one, apart from JVM system threads, can raise the job's events, the call pauses the scope's
     * {@linkplain Pausable pausable} requests (unless a {@linkplain #quiet quiet batch} already owns the pause) and
     * adds {@link ObjectReference#INVOKE_SINGLE_THREADED} with the stall-and-share fallback, avoiding both per-step
     * helper round trips and VM-wide resume/suspend walks of the guest debugger's object table. A thread of the job
     * that the call itself starts ends the pause before it runs any code, so its events are deferred like those of any
     * other thread.
     *
     * @param object Receiver.
     * @param thread Thread suspended by the event being handled.
     * @param method Method to invoke.
     * @param arguments Arguments.
     * @param options JDI invocation options when another job thread is alive or no scope is open.
     * @return Returned value.
     * @throws InvalidTypeException If an argument has the wrong type.
     * @throws ClassNotLoadedException If an argument type is not loaded.
     * @throws IncompatibleThreadStateException If the thread is not suspended by an event.
     * @throws InvocationException If the guest method throws.
     */
    static Value invokeQuietly(ObjectReference object, ThreadReference thread, Method method,
            List<? extends Value> arguments, int options) throws InvalidTypeException, ClassNotLoadedException,
            IncompatibleThreadStateException, InvocationException {
        Scope scope = scope(object.virtualMachine());
        if (scope == null) {
            return object.invokeMethod(thread, method, arguments, options);
        } // if
        if (isPlatformAccessor(method)) {
            return scope.call(thread, false, false, false, () -> object.invokeMethod(thread, method, arguments,
                    ObjectReference.INVOKE_SINGLE_THREADED));
        } // if
        return scope.callQuietly(thread, options, effectiveOptions -> object.invokeMethod(thread, method,
                arguments, effectiveOptions));
    } // invokeQuietly

    /**
     * Returns true for invocation options that let only the invoking thread run.
     *
     * @param options JDI invocation options.
     * @return Whether the options include {@link ObjectReference#INVOKE_SINGLE_THREADED}.
     */
    private static boolean singleThreaded(int options) {
        return (options & ObjectReference.INVOKE_SINGLE_THREADED) != 0;
    } // singleThreaded

    /** Closes a quiet inspection batch opened by {@link #quiet(VirtualMachine, ThreadReference)}. */
    @FunctionalInterface
    interface Quiet extends AutoCloseable {

        /** Ends the quiet batch and re-enables any paused requests. */
        @Override
        void close();

    } // Quiet

    /**
     * Opens a quiet inspection batch on the current thread's scope for a VM, checking for other live job threads and
     * pausing pausable requests once across multiple quiet calls (such as inspecting a map's entries).
     *
     * @param vm Guest.
     * @param thread Invoking thread.
     * @return Batch handle to close when the quiet calls finish.
     */
    static Quiet quiet(VirtualMachine vm, ThreadReference thread) {
        Scope scope = scope(vm);
        return scope == null ? () -> { } : scope.openQuiet(thread);
    } // quiet

    /**
     * Settles the scope for a VM and takes its next deferred set: the event loop's event source serves deferred sets
     * before the event queue.
     *
     * @param vm Guest whose events the loop takes.
     * @return The oldest deferred set, or null when there is none or no scope is open for the VM on this thread.
     */
    static EventSet nextDeferred(VirtualMachine vm) {
        Scope scope = scope(vm);
        return scope == null ? null : scope.nextDeferred();
    } // nextDeferred

    /**
     * Returns the scope opened on this thread for a VM.
     *
     * @param vm Guest.
     * @return Open scope, or null.
     */
    private static Scope scope(VirtualMachine vm) {
        Scope scope = CURRENT.get();
        return scope != null && scope.vm == vm ? scope : null;
    } // scope

    /**
     * Returns the thread that raised a set's events.
     *
     * @param set Event set.
     * @return Event thread, or null for a set without one.
     */
    static ThreadReference threadOf(EventSet set) {
        for (Event event : set) {
            if (event instanceof LocatableEvent located) {
                return located.thread();
            } // if
            if (event instanceof ClassPrepareEvent prepared) {
                return prepared.thread();
            } // if
        } // for
        return null;
    } // threadOf

    /**
     * Returns true for a set that reports the guest's death or disconnection.
     *
     * @param set Event set.
     * @return Whether the set holds a VM death or disconnect event.
     */
    static boolean terminal(EventSet set) {
        for (Event event : set) {
            if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                return true;
            } // if
        } // for
        return false;
    } // terminal

    /**
     * Returns true for a class-prepare set.
     *
     * @param set Event set with an event thread, and so with at least one event.
     * @return Whether the set's first event is a class-prepare event.
     */
    private static boolean classPrepare(EventSet set) {
        return set.iterator().next() instanceof ClassPrepareEvent;
    } // classPrepare

    /** A set that the event loop takes after the capture, and whether its thread is held. */
    private static final class Deferred {

        private final EventSet set;
        private final ThreadReference thread;
        private boolean held;

        /**
         * Creates a deferred set that keeps its own suspension.
         *
         * @param set Event set.
         * @param thread Event thread, or null.
         */
        private Deferred(EventSet set, ThreadReference thread) {
            this.set = set;
            this.thread = thread;
        } // Deferred

        /** Holds the set's thread and resumes the set, so other threads can run until the set is restored. */
        private void hold() {
            thread.suspend();
            set.resume();
            held = true;
        } // hold

        /** Restores a held set's suspension, so the loop handles and resumes it as a fresh set. */
        private void restore() {
            if (set.suspendPolicy() == EventRequest.SUSPEND_ALL) {
                set.virtualMachine().suspend();
                thread.resume();
            } // if
            held = false;
        } // restore

        /** Releases what the set still suspends, for a set the loop will never take. */
        private void discard() {
            if (held) {
                thread.resume();
            } else {
                set.resume();
            } // if
        } // discard

    } // Deferred

    /** One event loop's guest calls: its class-prepare handling, deferred sets, and helper thread. */
    static final class Scope implements AutoCloseable {

        /** No request is pending. */
        private static final int NONE = 0;

        /** The helper must handle every queued set, then acknowledge. */
        private static final int SYNC = 1;

        /** The helper must stop draining and acknowledge. */
        private static final int STOP = 2;

        /** The helper must end. */
        private static final int EXIT = 3;

        private final VirtualMachine vm;
        private final ClassPrepareHandler handler;
        private final Predicate<EventSet> kept;
        private final Pausable pausable;
        private final LongSupplier clock;
        private final Scope previous;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final Deque<Deferred> deferred = new ArrayDeque<>();
        private Thread helper;
        private boolean draining;
        private int request;
        private boolean calling;
        private ThreadReference invoking;
        private boolean holding;
        private long eventAt;
        private int events;
        private long progressAt;
        private boolean releasing;
        private boolean disconnected;
        private RuntimeException failure;
        private boolean dropped;
        private boolean solo;
        private long ownAt;
        private List<ThreadReference> freed = new ArrayList<>();
        private List<EventRequest> paused = List.of();
        private ThreadStartRequest starts;
        private boolean quietBatch;
        private boolean batchIsolated;
        private final Map<ThreadReference, Boolean> system = new HashMap<>();

        /**
         * Creates a scope.
         *
         * @param vm Guest.
         * @param handler Class-prepare handling.
         * @param kept Selects sets that are never released or dropped.
         * @param pausable Job events that quiet calls pause.
         * @param clock Monotonic time in nanoseconds.
         * @param previous Scope to restore on close.
         */
        private Scope(VirtualMachine vm, ClassPrepareHandler handler, Predicate<EventSet> kept, Pausable pausable,
                LongSupplier clock, Scope previous) {
            this.vm = vm;
            this.handler = handler;
            this.kept = kept;
            this.pausable = pausable;
            this.clock = clock;
            this.previous = previous;
        } // Scope

        /**
         * Handles a class-prepare event that the event loop took.
         *
         * @param event Class-prepare event.
         * @throws AbsentInformationException If the prepared class lacks line information.
         */
        void prepared(ClassPrepareEvent event) throws AbsentInformationException {
            handler.prepared(event);
        } // prepared

        /**
         * Opens a quiet inspection batch that checks for other live job threads and pauses pausable requests once
         * across all quiet calls until closed.
         *
         * @param thread Invoking thread.
         * @return Handle that ends the batch and restores paused requests.
         */
        Quiet openQuiet(ThreadReference thread) {
            startDraining();
            boolean isolated = pause(thread);
            lock.lock();
            try {
                quietBatch = true;
                batchIsolated = isolated;
            } finally {
                lock.unlock();
            } // try
            return () -> {
                lock.lock();
                try {
                    quietBatch = false;
                    batchIsolated = false;
                    endPause();
                } finally {
                    lock.unlock();
                } // try
            };
        } // openQuiet

        /**
         * Makes a quiet call on this thread: when no other live thread of the job can raise events, pauses the
         * pausable requests and adds {@link ObjectReference#INVOKE_SINGLE_THREADED} so the call avoids VM-wide
         * resume/suspend walks of the guest's debugger object table while keeping the stall-and-share fallback.
         *
         * @param thread Invoking thread.
         * @param options Caller's JDI invocation options.
         * @param call JDI call receiving effective options.
         * @return Returned value.
         * @throws InvalidTypeException As the JDI call throws.
         * @throws ClassNotLoadedException As the JDI call throws.
         * @throws IncompatibleThreadStateException As the JDI call throws.
         * @throws InvocationException As the JDI call throws.
         */
        Value callQuietly(ThreadReference thread, int options, OptionsCall call)
                throws InvalidTypeException, ClassNotLoadedException, IncompatibleThreadStateException,
                InvocationException {
            startDraining();
            boolean managePause;
            boolean isolated;
            lock.lock();
            try {
                managePause = !quietBatch;
                isolated = batchIsolated;
            } finally {
                lock.unlock();
            } // try
            if (managePause) {
                isolated = pause(thread);
            } // if
            int effectiveOptions = isolated ? (options | ObjectReference.INVOKE_SINGLE_THREADED) : options;
            return runCall(thread, true, isolated || singleThreaded(options), managePause,
                    () -> call.call(effectiveOptions));
        } // callQuietly

        /**
         * Makes a call on this thread while the helper drains events.
         *
         * @param thread Invoking thread.
         * @param acknowledged True to wait, after the call, until the helper has handled every queued set.
         * @param quiet True to pause the pausable requests during the call when no other thread can raise them.
         * @param solo True for a call that lets only the invoking thread run: if it stalls, the helper lets the other
         *     threads run until it returns.
         * @param call JDI call.
         * @return Returned value.
         * @throws InvalidTypeException As the JDI call throws.
         * @throws ClassNotLoadedException As the JDI call throws.
         * @throws IncompatibleThreadStateException As the JDI call throws.
         * @throws InvocationException As the JDI call throws.
         */
        Value call(ThreadReference thread, boolean acknowledged, boolean quiet, boolean solo, Call call)
                throws InvalidTypeException, ClassNotLoadedException, IncompatibleThreadStateException,
                InvocationException {
            startDraining();
            if (quiet) {
                pause(thread);
            } // if
            return runCall(thread, acknowledged, solo, true, call);
        } // call

        /**
         * Executes an already-prepared call while the helper drains events and settles/unpauses afterward.
         *
         * @param thread Invoking thread.
         * @param acknowledged True to wait, after the call, until the helper has handled every queued set.
         * @param solo True for a call that lets only the invoking thread run.
         * @param managePause True to unpause requests when this call finishes; false inside a quiet batch.
         * @param call JDI call.
         * @return Returned value.
         * @throws InvalidTypeException As the JDI call throws.
         * @throws ClassNotLoadedException As the JDI call throws.
         * @throws IncompatibleThreadStateException As the JDI call throws.
         * @throws InvocationException As the JDI call throws.
         */
        private Value runCall(ThreadReference thread, boolean acknowledged, boolean solo, boolean managePause,
                Call call) throws InvalidTypeException, ClassNotLoadedException, IncompatibleThreadStateException,
                InvocationException {
            begin(thread, solo);
            Value value;
            RuntimeException failed;
            try {
                value = call.call();
            } finally {
                try {
                    regain();
                    if (acknowledged) {
                        await(SYNC);
                    } // if
                    failed = end();
                } finally {
                    if (managePause) {
                        unpause();
                    } // if
                } // try
            } // try
            if (failed != null) {
                throw failed;
            } // if
            return value;
        } // runCall

        /**
         * Disables the enabled pausable requests when no live thread but the invoking one and JVM system threads can
         * raise the job's events, and watches for a thread that starts meanwhile. No call is running, so the helper
         * runs no handler that could change the job's requests meanwhile. Unless the guest already has an enabled
         * thread-start request, the pause adds one that suspends only a starting thread, so that the helper can enable
         * the requests again before the thread runs any code.
         *
         * @param thread Invoking thread.
         * @return True when no other live thread of the job exists.
         */
        private boolean pause(ThreadReference thread) {
            lock.lock();
            try {
                if (!others(thread).isEmpty()) {
                    return false;
                } // if
                List<EventRequest> candidates = new ArrayList<>();
                for (EventRequest request : List.copyOf(pausable.requests().get())) {
                    if ((request instanceof BreakpointRequest || request instanceof MethodExitRequest
                            || request instanceof ExceptionRequest) && request.isEnabled()) {
                        candidates.add(request);
                    } // if
                } // for
                if (candidates.isEmpty()) {
                    return true;
                } // if
                try {
                    EventRequestManager manager = vm.eventRequestManager();
                    if (manager.threadStartRequests().stream().noneMatch(EventRequest::isEnabled)) {
                        starts = manager.createThreadStartRequest();
                        starts.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                        starts.enable();
                    } // if
                    paused = new ArrayList<>();
                    for (EventRequest request : candidates) {
                        request.disable();
                        paused.add(request);
                    } // for
                } catch (RuntimeException failed) {
                    endPause();
                    throw failed;
                } // try
                return true;
            } finally {
                lock.unlock();
            } // try
        } // pause

        /**
         * Returns the live threads, other than the given one, that are neither JVM system threads nor excluded by the
         * scope's {@link Pausable}. Only the event-loop thread calls this, and a thread's classification is kept for
         * the scope's lifetime, since neither its group nor whether it is a daemon changes once it has started.
         *
         * @param thread Thread to leave out.
         * @return The job's other live threads.
         */
        private List<ThreadReference> others(ThreadReference thread) {
            return GuestInvocation.others(vm, thread, other -> system.computeIfAbsent(other,
                    GuestInvocation::systemThread), pausable.threads());
        } // others

        /** Enables the requests that a call paused and removes its thread-start watch. */
        private void unpause() {
            lock.lock();
            try {
                endPause();
            } finally {
                lock.unlock();
            } // try
        } // unpause

        /**
         * Enables paused requests and removes the thread-start watch while holding the lock. A guest that has
         * disconnected needs none enabled.
         */
        private void endPause() {
            List<EventRequest> enabling = paused;
            ThreadStartRequest watch = starts;
            paused = List.of();
            starts = null;
            try {
                enabling.forEach(EventRequest::enable);
                if (watch != null) {
                    vm.eventRequestManager().deleteEventRequest(watch);
                } // if
            } catch (VMDisconnectedException gone) {
                // The loop sees the disconnection itself.
            } // try
        } // endPause

        /**
         * Ends a call's pause when a set reports the start of a thread that can run the job's code. The starting
         * thread is still suspended by the set, so it raises every event of the requests enabled here.
         *
         * @param set Event set.
         */
        private void endPauseIfStarted(EventSet set) {
            for (Event event : set) {
                if (event instanceof ThreadStartEvent started && (started.thread() == null
                        || pausable.threads().test(started.thread()))) {
                    batchIsolated = false;
                    endPause();
                    return;
                } // if
            } // for
        } // endPauseIfStarted

        /** Starts the helper thread if needed and has it drain the event queue until the capture settles. */
        private void startDraining() {
            if (helper == null) {
                helper = Thread.ofPlatform().daemon().name("tracer-guest-events").start(this::run);
            } // if
            lock.lock();
            try {
                draining = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            } // try
        } // startDraining

        /**
         * Marks a call as running and holds the threads of suspending sets deferred while no call ran, so the
         * invoking thread can run. A call that lets only the invoking thread run has the helper poll its progress.
         *
         * @param thread Invoking thread.
         * @param solo Whether the call lets only the invoking thread run.
         */
        private void begin(ThreadReference thread, boolean solo) {
            lock.lock();
            try {
                invoking = thread;
                calling = true;
                this.solo = solo;
                progressAt = clock.getAsLong();
                ownAt = progressAt;
                if (solo) {
                    helper.interrupt();
                } // if
                for (Deferred waiting : deferred) {
                    if (!waiting.held && waiting.thread != null
                            && waiting.set.suspendPolicy() != EventRequest.SUSPEND_NONE) {
                        waiting.hold();
                    } // if
                    if (waiting.held && !holding && !kept.test(waiting.set)) {
                        startHolding(progressAt);
                        helper.interrupt();
                    } // if
                } // for
            } finally {
                lock.unlock();
            } // try
        } // begin

        /**
         * Marks the call as finished, tells this thread's trace session if sets were dropped during it, and takes the
         * first failure of a handler that ran during it.
         *
         * @return Handler failure, or null.
         */
        private RuntimeException end() {
            lock.lock();
            try {
                calling = false;
                holding = false;
                releasing = false;
                if (dropped) {
                    TraceSession session = TraceSession.current();
                    if (session != null) {
                        session.guestEventsDropped();
                    } // if
                    dropped = false;
                } // if
                RuntimeException failed = failure;
                failure = null;
                return failed;
            } finally {
                lock.unlock();
            } // try
        } // end

        /**
         * Sends the helper a request and waits until it has been carried out.
         *
         * @param value Request.
         */
        private void await(int value) {
            lock.lock();
            try {
                request = value;
                changed.signalAll();
                helper.interrupt();
                while (request == value) {
                    changed.awaitUninterruptibly();
                } // while
            } finally {
                lock.unlock();
            } // try
        } // await

        /**
         * Stops the helper's draining and restores the suspension of every held set. The event loop settles before it
         * resumes the set it captured and before it takes events, so no thread runs between the capture and the
         * handling of a set deferred during it.
         */
        void settle() {
            lock.lock();
            try {
                if (draining) {
                    await(STOP);
                } // if
                for (Deferred waiting : deferred) {
                    if (waiting.held) {
                        waiting.restore();
                    } // if
                } // for
            } finally {
                lock.unlock();
            } // try
        } // settle

        /**
         * Settles the scope and takes the oldest deferred set.
         *
         * @return Deferred set, or null.
         */
        EventSet nextDeferred() {
            settle();
            lock.lock();
            try {
                Deferred next = deferred.poll();
                return next == null ? null : next.set;
            } finally {
                lock.unlock();
            } // try
        } // nextDeferred

        /** Ends the helper thread, releases sets the loop never took, and restores the previous scope. */
        @Override
        public void close() {
            try {
                if (helper != null) {
                    lock.lock();
                    try {
                        request = EXIT;
                        changed.signalAll();
                        helper.interrupt();
                    } finally {
                        lock.unlock();
                    } // try
                    boolean interrupted = false;
                    while (helper.isAlive()) {
                        try {
                            helper.join();
                        } catch (InterruptedException e) {
                            interrupted = true;
                        } // try
                    } // while
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    } // if
                } // if
                for (Deferred waiting : deferred) {
                    try {
                        waiting.discard();
                    } catch (RuntimeException ignored) {
                        // The guest may already be gone.
                    } // try
                } // for
                deferred.clear();
            } finally {
                if (previous == null) {
                    CURRENT.remove();
                } else {
                    CURRENT.set(previous);
                } // if
            } // try
        } // close

        /** Runs the helper thread: drains the event queue whenever the loop asks, until the scope closes. */
        private void run() {
            while (awaitDraining()) {
                drain();
            } // while
        } // run

        /**
         * Waits until the loop asks the helper to drain or to end.
         *
         * @return True to drain, false to end.
         */
        private boolean awaitDraining() {
            lock.lock();
            try {
                while (!draining && request != EXIT) {
                    changed.awaitUninterruptibly();
                } // while
                return request != EXIT;
            } finally {
                lock.unlock();
            } // try
        } // awaitDraining

        /** Takes and handles event sets until the loop asks the helper to stop or end. */
        private void drain() {
            while (true) {
                long wait;
                lock.lock();
                try {
                    if (request == SYNC) {
                        drainQueued();
                        request = NONE;
                        changed.signalAll();
                        continue;
                    } else if (request != NONE) {
                        draining = false;
                        request = request == STOP ? NONE : request;
                        changed.signalAll();
                        return;
                    } else if (disconnected) {
                        changed.awaitUninterruptibly();
                        continue;
                    } // if
                    wait = calling && (holding || solo) ? POLL_MILLIS : 0;
                } finally {
                    lock.unlock();
                } // try
                EventSet set = take(wait);
                lock.lock();
                try {
                    if (set != null) {
                        handle(set);
                    } // if
                    releaseIfDue();
                } finally {
                    lock.unlock();
                } // try
            } // while
        } // drain

        /**
         * Waits for the next event set without holding the lock. The loop's requests interrupt the wait.
         *
         * @param wait Longest wait in milliseconds, or 0 to wait until a set arrives.
         * @return Next set, or null after an interrupt, a timeout, or the guest's disconnection.
         */
        private EventSet take(long wait) {
            try {
                return vm.eventQueue().remove(wait);
            } catch (InterruptedException interrupted) {
                return null;
            } catch (VMDisconnectedException gone) {
                lock.lock();
                try {
                    disconnected = true;
                } finally {
                    lock.unlock();
                } // try
                return null;
            } // try
        } // take

        /**
         * Handles every set already queued without waiting for another. With this thread's interrupt status set, the
         * queue returns a queued set at once and throws instead of waiting when it is empty.
         */
        private void drainQueued() {
            while (!disconnected) {
                Thread.currentThread().interrupt();
                EventSet set;
                try {
                    set = vm.eventQueue().remove();
                } catch (InterruptedException empty) {
                    return;
                } catch (VMDisconnectedException gone) {
                    disconnected = true;
                    return;
                } // try
                Thread.interrupted();
                handle(set);
            } // while
        } // drainQueued

        /**
         * Handles one set while holding the lock.
         *
         * @param set Event set.
         */
        private void handle(EventSet set) {
            guard(() -> dispatch(set));
        } // handle

        /** Work on the guest that the helper guards. */
        @FunctionalInterface
        private interface Action {

            /**
             * Runs the work.
             *
             * @throws AbsentInformationException If a prepared class lacks line information.
             */
            void run() throws AbsentInformationException;

        } // Action

        /**
         * Runs helper work, recording the first failure for the event loop. A disconnected guest is not a failure:
         * the event loop sees the disconnection itself.
         *
         * @param action Work.
         */
        private void guard(Action action) {
            try {
                action.run();
            } catch (VMDisconnectedException gone) {
                disconnected = true;
            } catch (AbsentInformationException | RuntimeException failed) {
                if (failure == null) {
                    failure = failed instanceof RuntimeException runtime ? runtime
                            : new IllegalStateException("Failed to admit a prepared class", failed);
                } // if
            } // try
        } // guard

        /**
         * Applies the scope's event policy to one set.
         *
         * @param set Event set.
         * @throws AbsentInformationException If a prepared class lacks line information.
         */
        private void dispatch(EventSet set) throws AbsentInformationException {
            if (!paused.isEmpty()) {
                endPauseIfStarted(set);
            } // if
            ThreadReference thread = threadOf(set);
            boolean suspends = set.suspendPolicy() != EventRequest.SUSPEND_NONE;
            if (terminal(set)) {
                deferred.clear();
                deferred.add(new Deferred(set, null));
            } else if (thread == null) {
                if (suspends) {
                    set.resume();
                } else {
                    deferred.add(new Deferred(set, null));
                } // if
            } else if (!calling) {
                deferred.add(new Deferred(set, thread));
            } else if (thread.equals(invoking)) {
                progressAt = clock.getAsLong();
                eventAt = progressAt;
                ownAt = progressAt;
                events++;
                handleInternally(set);
            } else if (classPrepare(set)) {
                handleInternally(set);
            } else if (!suspends) {
                deferred.add(new Deferred(set, thread));
            } else if (releasing && !kept.test(set)) {
                set.resume();
                dropped = true;
            } else {
                Deferred waiting = new Deferred(set, thread);
                waiting.hold();
                deferred.add(waiting);
                if (!holding && !kept.test(set)) {
                    startHolding(clock.getAsLong());
                } // if
            } // if
        } // dispatch

        /**
         * Admits a set's prepared classes and records its watchpoint stores, then resumes it if it suspended threads.
         *
         * @param set Event set.
         * @throws AbsentInformationException If a prepared class lacks line information.
         */
        private void handleInternally(EventSet set) throws AbsentInformationException {
            try {
                admit(set);
            } finally {
                if (set.suspendPolicy() != EventRequest.SUSPEND_NONE) {
                    set.resume();
                } // if
            } // try
        } // handleInternally

        /**
         * Admits a set's prepared classes and records its watchpoint stores.
         *
         * @param set Event set.
         * @throws AbsentInformationException If a prepared class lacks line information.
         */
        private void admit(EventSet set) throws AbsentInformationException {
            for (Event event : set) {
                if (event instanceof ClassPrepareEvent prepared) {
                    handler.prepared(prepared);
                } // if
                if (event instanceof ModificationWatchpointEvent store) {
                    StaticLambdaOrigins.record(store);
                } // if
            } // for
        } // admit

        /**
         * Starts measuring the limits for the threads held during the running call. The stall limit also counts from
         * here: a call that was already blocked, waiting, or sleeping before a thread was held was not waiting for it.
         *
         * @param now Current time in nanoseconds.
         */
        private void startHolding(long now) {
            holding = true;
            eventAt = now;
            progressAt = now;
            events = 0;
        } // startHolding

        /**
         * Lets the other threads run once a running call that lets only the invoking thread run has run for the stall
         * limit without raising an event of its own, and releases every held thread that the loop does not keep once
         * the running call has stalled for the stall limit, raised the event limit's number of its own events, or run
         * for the hold limit without raising one.
         */
        private void releaseIfDue() {
            if (!calling || !holding && !solo) {
                return;
            } // if
            long now = clock.getAsLong();
            if (solo && now - ownAt >= TimeUnit.MILLISECONDS.toNanos(STALL_LIMIT_MILLIS)) {
                guard(this::share);
            } // if
            if (!holding || events < EVENT_LIMIT && now - eventAt < TimeUnit.MILLISECONDS.toNanos(HOLD_LIMIT_MILLIS)
                    && !stalled(now)) {
                return;
            } // if
            holding = false;
            releasing = true;
            Iterator<Deferred> waiting = deferred.iterator();
            while (waiting.hasNext()) {
                Deferred next = waiting.next();
                if (next.held && !kept.test(next.set)) {
                    waiting.remove();
                    guard(() -> {
                        try {
                            if (classPrepare(next.set)) {
                                admit(next.set);
                            } else {
                                dropped = true;
                            } // if
                        } finally {
                            next.thread.resume();
                        } // try
                    });
                } // if
            } // while
        } // releaseIfDue

        /**
         * Lets every thread but the invoking one run until the running call returns, as a call made with options
         * {@code 0} would: resumes each once and records it, so that {@link #regain} suspends it again. A thread held
         * at a deferred set stays held, since its set's hold keeps it suspended, and a thread that ends meanwhile
         * needs no resumption. The call no longer lets only the invoking thread run, so this happens at most once a
         * call; other threads' events during the rest of the call are handled as during any other call.
         */
        private void share() {
            solo = false;
            batchIsolated = false;
            for (ThreadReference other : vm.allThreads()) {
                if (!other.equals(invoking)) {
                    try {
                        other.resume();
                        freed.add(other);
                    } catch (ObjectCollectedException ended) {
                        // A thread that has ended needs no resumption.
                    } // try
                } // if
            } // for
        } // share

        /**
         * Suspends again every thread that {@link #share} let run, once the call has returned and before the helper
         * handles the sets queued meanwhile, so the capture goes on with them suspended as before the call. A thread
         * that has ended, or a guest that has disconnected, needs no suspension. Nor does a thread that one of them
         * started meanwhile: the capture's event suspended the whole guest, so JDWP suspends a thread that starts
         * before the event loop resumes the guest, from its start until that resumption.
         */
        private void regain() {
            lock.lock();
            try {
                solo = false;
                for (ThreadReference other : freed) {
                    try {
                        other.suspend();
                    } catch (RuntimeException ended) {
                        // The thread has ended, or the loop sees the disconnection itself.
                    } // try
                } // for
                freed.clear();
            } finally {
                lock.unlock();
            } // try
        } // regain

        /**
         * Returns true once the call has shown no progress for the stall limit. Its thread's status is read at most
         * once a poll interval after its last progress, and a running thread counts as progress.
         *
         * @param now Current time in nanoseconds.
         * @return Whether the call has stalled.
         */
        private boolean stalled(long now) {
            if (now - progressAt < TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS)) {
                return false;
            } // if
            if (running()) {
                progressAt = now;
                return false;
            } // if
            return now - progressAt >= TimeUnit.MILLISECONDS.toNanos(STALL_LIMIT_MILLIS);
        } // stalled

        /**
         * Returns true when the invoking thread is running, as opposed to blocked on a monitor, waiting, or sleeping.
         * JDWP reports the thread as running while it handles the event that suspended it, which lasts until the call
         * raises an event of its own, so a platform thread's {@code threadStatus} field, which the JVM keeps current,
         * must also show it runnable. A virtual thread has no such field, and a thread whose field cannot be read
         * counts by its JDWP status alone. A status that cannot be read counts as running, so only the hold limit can
         * then release held threads; a disconnected guest also ends the helper's work, as the event loop sees the
         * disconnection itself.
         *
         * @return Whether the invoking thread is running.
         */
        private boolean running() {
            try {
                if (invoking.status() != ThreadReference.THREAD_STATUS_RUNNING) {
                    return false;
                } // if
                Value holder = SnapshotCapture.declaredField(invoking, "java.lang.Thread", "holder");
                return !(holder instanceof ObjectReference fields && SnapshotCapture.declaredField(fields,
                        "java.lang.Thread$FieldHolder", "threadStatus") instanceof IntegerValue state
                        && (state.value() & JVMTI_THREAD_STATE_RUNNABLE) == 0);
            } catch (RuntimeException unreadable) {
                disconnected |= unreadable instanceof VMDisconnectedException;
                return true;
            } // try
        } // running

    } // Scope

} // GuestInvocation
