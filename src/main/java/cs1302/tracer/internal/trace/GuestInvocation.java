package cs1302.tracer.internal.trace;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InvalidTypeException;
import com.sun.jdi.InvocationException;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import cs1302.tracer.internal.execution.TraceSession;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs every guest method call that the tracer itself makes, such as trusted heap inspection's accessor calls and
 * output flushing, while the calling event loop keeps taking debugger events.
 *
 * <p>JDI runs a call on a guest thread that an event suspended and returns only when that thread finishes the
 * method. Code the call runs can raise events: it can be the first code to load a submitted class, whose
 * class-prepare request suspends the guest, or it can hit a breakpoint, a method exit, an exception, or a static
 * lambda watchpoint. If the event loop waited inside the call, no thread would take a suspending event and resume
 * the guest, and too many queued non-suspending events would make JDI hold events; either way the call would never
 * return. An event loop therefore {@linkplain #open opens} a scope with its class-prepare handler, and
 * {@link #invoke} makes each call on a helper host thread while the calling thread takes the call's events:
 *
 * <ul>
 * <li>a class-prepare event is passed to the loop's handler, which admits a job class exactly as the loop would:
 * it registers the class's breakpoints and static lambda watchpoints and adds it to the loaded classes before the
 * guest runs any of the class's code;</li>
 * <li>a static lambda watchpoint event is recorded, as the loop records it;</li>
 * <li>any other event, such as a breakpoint, step, method exit, or exception raised by the called code, produces no
 * snapshot, input observation, or exception record: the guest code is the tracer's inspection, not the traced
 * program;</li>
 * <li>every event set that suspended threads is resumed, so the call can continue.</li>
 * </ul>
 *
 * <p>Only the calling event-loop thread touches tracer state: the helper thread makes the JDI call and nothing
 * else, so job state, loaded classes, request lists, and the session bound to the event-loop thread are never
 * shared. JDI mirrors may be used from several host threads. While waiting, the calling thread checks its trace
 * session as the event loop does, so cancellation and the tracing deadline end a call whose guest code does not
 * return; the session then destroys the guest, which ends the helper's call. A guest call made without an open
 * scope, or for another VM, runs directly on the calling thread.
 *
 * <p>Calls run with the options their callers choose. Calls that let other guest threads run can take events
 * those threads raise during the call, which are resumed without snapshots like the call's own.
 */
final class GuestInvocation {

    /** Longest single wait, in milliseconds, before the calling thread looks for the other kind of progress. */
    private static final long POLL_MILLIS = 1;

    /** The scope opened by the event loop running on this thread, if any. */
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    /** Prevents utility construction. */
    private GuestInvocation() {} // GuestInvocation

    /** Admits a class prepared during a guest call, as the event loop that opened the scope admits one. */
    @FunctionalInterface
    interface ClassPrepareHandler {

        /**
         * Handles a class-prepare event while the guest remains suspended by it.
         *
         * @param event Class-prepare event raised during a guest call.
         * @throws AbsentInformationException If the prepared class lacks line information.
         */
        void prepared(ClassPrepareEvent event) throws AbsentInformationException;

    } // ClassPrepareHandler

    /**
     * Opens a scope on the calling event-loop thread for the guest calls its captures make.
     *
     * @param vm Guest whose events the loop takes.
     * @param handler The loop's class-prepare handling.
     * @return Scope to close when the loop ends.
     */
    static Scope open(VirtualMachine vm, ClassPrepareHandler handler) {
        Scope scope = new Scope(vm, handler, CURRENT.get());
        CURRENT.set(scope);
        return scope;
    } // open

    /**
     * Invokes a guest instance method, handling the events it raises when an event loop on this thread opened a
     * scope for the object's VM.
     *
     * @param object Receiver.
     * @param thread Thread suspended by the event being handled.
     * @param method Method to invoke.
     * @param arguments Arguments.
     * @param options JDI invocation options.
     * @return Returned value.
     * @throws InvalidTypeException If an argument has the wrong type.
     * @throws ClassNotLoadedException If an argument type is not loaded.
     * @throws IncompatibleThreadStateException If the thread is not suspended by an event.
     * @throws InvocationException If the guest method throws.
     */
    static Value invoke(ObjectReference object, ThreadReference thread, Method method,
            List<? extends Value> arguments, int options) throws InvalidTypeException, ClassNotLoadedException,
            IncompatibleThreadStateException, InvocationException {
        Scope scope = CURRENT.get();
        if (scope == null || scope.invoking || scope.vm != object.virtualMachine()) {
            return object.invokeMethod(thread, method, arguments, options);
        } // if
        return scope.invoke(() -> object.invokeMethod(thread, method, arguments, options));
    } // invoke

    /** A guest call made on the helper thread. */
    @FunctionalInterface
    interface Call {

        /**
         * Makes the call.
         *
         * @return Returned value.
         * @throws Exception As the JDI call throws.
         */
        Value call() throws Exception;

    } // Call

    /** One event loop's guest calls: its class-prepare handling and a lazily started helper thread. */
    static final class Scope implements AutoCloseable {

        private final VirtualMachine vm;
        private final ClassPrepareHandler handler;
        private final Scope previous;
        private ExecutorService helper;
        private boolean invoking;

        /**
         * Creates a scope.
         *
         * @param vm Guest.
         * @param handler Class-prepare handling.
         * @param previous Scope to restore on close.
         */
        private Scope(VirtualMachine vm, ClassPrepareHandler handler, Scope previous) {
            this.vm = vm;
            this.handler = handler;
            this.previous = previous;
        } // Scope

        /**
         * Makes a call on the helper thread and handles its events on the calling thread until it completes.
         *
         * @param call JDI call.
         * @return Returned value.
         * @throws InvalidTypeException As the JDI call throws.
         * @throws ClassNotLoadedException As the JDI call throws.
         * @throws IncompatibleThreadStateException As the JDI call throws.
         * @throws InvocationException As the JDI call throws.
         */
        Value invoke(Call call) throws InvalidTypeException, ClassNotLoadedException,
                IncompatibleThreadStateException, InvocationException {
            if (helper == null) {
                helper = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon()
                        .name("tracer-guest-invocation").factory());
            } // if
            Future<Value> pending = helper.submit(call::call);
            invoking = true;
            RuntimeException handlerFailure = null;
            try {
                boolean terminated = false;
                while (!completed(pending)) {
                    check();
                    if (terminated) {
                        continue;
                    } // if
                    EventSet set = vm.eventQueue().remove(POLL_MILLIS);
                    while (set != null) {
                        try {
                            terminated |= handle(set);
                        } catch (AbsentInformationException | RuntimeException failure) {
                            if (handlerFailure == null) {
                                handlerFailure = failure instanceof RuntimeException runtime ? runtime
                                        : new IllegalStateException("Failed to admit a prepared class", failure);
                            } // if
                        } // try
                        set = terminated || pending.isDone() ? null : vm.eventQueue().remove(POLL_MILLIS);
                    } // while
                } // while
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while a guest call was running", interrupted);
            } finally {
                invoking = false;
            } // try
            Value value = result(pending);
            if (handlerFailure != null) {
                throw handlerFailure;
            } // if
            return value;
        } // invoke

        /**
         * Waits briefly for a call to complete.
         *
         * @param pending Pending call.
         * @return True when the call has completed.
         * @throws InterruptedException On interruption.
         */
        private static boolean completed(Future<Value> pending) throws InterruptedException {
            try {
                pending.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
                return true;
            } catch (ExecutionException failed) {
                return true;
            } catch (TimeoutException waiting) {
                return false;
            } // try
        } // completed

        /** Applies the calling thread's session cancellation and deadline. */
        private static void check() {
            TraceSession session = TraceSession.current();
            if (session != null) {
                session.check();
            } // if
        } // check

        /**
         * Handles one event set raised during a call and resumes it if it suspended threads.
         *
         * @param set Event set.
         * @return True if the guest has died or disconnected.
         * @throws AbsentInformationException If a prepared class lacks line information.
         */
        private boolean handle(EventSet set) throws AbsentInformationException {
            boolean terminated = false;
            try {
                for (Event event : set) {
                    switch (event) {
                    case ClassPrepareEvent prepared -> handler.prepared(prepared);
                    case ModificationWatchpointEvent store -> StaticLambdaOrigins.record(store);
                    case VMDeathEvent death -> terminated = true;
                    case VMDisconnectEvent disconnect -> terminated = true;
                    default -> {
                        // Breakpoints, method exits, and exceptions inside tracer calls are not program steps.
                    } // default
                    } // switch
                } // for
            } finally {
                if (!terminated && set.suspendPolicy() != EventRequest.SUSPEND_NONE) {
                    set.resume();
                } // if
            } // try
            return terminated;
        } // handle

        /**
         * Returns a completed call's value or rethrows its failure.
         *
         * @param pending Completed call.
         * @return Returned value.
         * @throws InvalidTypeException As the JDI call throws.
         * @throws ClassNotLoadedException As the JDI call throws.
         * @throws IncompatibleThreadStateException As the JDI call throws.
         * @throws InvocationException As the JDI call throws.
         */
        private static Value result(Future<Value> pending) throws InvalidTypeException, ClassNotLoadedException,
                IncompatibleThreadStateException, InvocationException {
            try {
                return pending.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while a guest call was running", interrupted);
            } catch (ExecutionException failed) {
                switch (failed.getCause()) {
                case InvalidTypeException e -> throw e;
                case ClassNotLoadedException e -> throw e;
                case IncompatibleThreadStateException e -> throw e;
                case InvocationException e -> throw e;
                case RuntimeException e -> throw e;
                case Error e -> throw e;
                default -> throw new IllegalStateException("Guest call failed", failed.getCause());
                } // switch
            } // try
        } // result

        /** Restores the previous scope and stops the helper thread. */
        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            } // if
            if (helper != null) {
                helper.shutdownNow();
            } // if
        } // close

    } // Scope

} // GuestInvocation
