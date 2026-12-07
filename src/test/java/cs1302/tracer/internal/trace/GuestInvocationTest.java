package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadGroupReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.ThreadStartEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.ModificationWatchpointRequest;
import com.sun.jdi.request.ThreadStartRequest;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceSession;
import cs1302.tracer.internal.trace.GuestInvocation.Pausable;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link GuestInvocation} with fake JDI mirrors. Each fake records the suspensions and resumptions the
 * scope makes, so the tests check the event policy, the suspend-count balance of held sets, and the helper's
 * lifecycle without a guest. Scopes that hold sets measure the hold and stall limits with the fake guest's clock, which
 * moves only when a test moves it, so no outcome depends on how fast the test runs. Real-guest behavior is covered by
 * the integration tests of the event loops.
 */
@Timeout(30)
class GuestInvocationTest {

    /** Answers a mirror's methods from the method name and arguments. */
    @FunctionalInterface
    private interface Answer {
        Object answer(String name, Object[] arguments) throws Throwable;
    }

    private static <T> T fake(Class<T> type, String label, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (self, method, arguments) -> switch (method.getName()) {
                case "toString" -> label;
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> answer.answer(method.getName(), arguments == null ? new Object[0] : arguments);
                }));
    }

    /**
     * A guest: an event queue, whole-VM suspensions and resumptions, and a mode in which the helper's blocking waits
     * see no set until the scope interrupts them, as when sets arrive just as a call returns.
     */
    private static final class Guest {
        final LinkedBlockingDeque<EventSet> queue = new LinkedBlockingDeque<>();
        final AtomicInteger suspends = new AtomicInteger();
        final AtomicInteger resumes = new AtomicInteger();
        final VirtualMachine vm;
        volatile boolean late;
        /** How often the helper has begun a blocking wait that sees no set until the scope interrupts it. */
        final AtomicInteger lateWaits = new AtomicInteger();
        private final EventSet gone = fake(EventSet.class, "gone", (name, arguments) -> null);
        final CountDownLatch goneSeen = new CountDownLatch(1);
        /** The scope's clock, in nanoseconds, and how often the scope has read it. */
        final AtomicLong now = new AtomicLong();
        final AtomicLong reads = new AtomicLong();
        /** The guest's live threads. */
        volatile List<ThreadReference> threads = List.of();
        /** The guest's thread-start requests, and what the scope did to the ones it created. */
        volatile List<ThreadStartRequest> starts = List.of();
        final List<String> watch = Collections.synchronizedList(new ArrayList<>());

        Guest() {
            EventRequestManager manager = fake(EventRequestManager.class, "manager", (name, arguments) -> switch (name) {
            case "threadStartRequests" -> starts;
            case "createThreadStartRequest" -> {
                watch.add("create");
                yield fake(ThreadStartRequest.class, "watch", (method, values) -> {
                    watch.add(method + (values.length == 0 ? "" : ":" + values[0]));
                    return null;
                });
            }
            case "deleteEventRequest" -> {
                watch.add("delete:" + arguments[0]);
                yield null;
            }
            default -> throw new UnsupportedOperationException(name);
            });
            EventQueue events = fake(EventQueue.class, "queue", (name, arguments) -> remove(arguments.length == 0
                    ? 0 : (Long) arguments[0]));
            vm = fake(VirtualMachine.class, "vm", (name, arguments) -> switch (name) {
            case "eventQueue" -> events;
            case "suspend" -> {
                suspends.incrementAndGet();
                yield null;
            }
            case "resume" -> {
                resumes.incrementAndGet();
                yield null;
            }
            case "allThreads" -> threads;
            case "eventRequestManager" -> manager;
            default -> throw new UnsupportedOperationException(name);
            });
        }

        /**
         * As JDI's queue: a queued set is returned even to an interrupted caller, which otherwise fails at once, and
         * every removal after the guest disconnects fails.
         */
        private EventSet remove(long timeout) throws InterruptedException {
            boolean interrupted = Thread.currentThread().isInterrupted();
            if (late && !interrupted) {
                lateWaits.incrementAndGet();
                new CountDownLatch(1).await();
            } // if
            EventSet next = queue.poll();
            if (next == null && Thread.interrupted()) {
                throw new InterruptedException();
            } // if
            if (next == null) {
                next = timeout == 0 ? queue.take() : queue.poll(timeout, TimeUnit.MILLISECONDS);
            } // if
            if (next == gone) {
                queue.addFirst(gone);
                goneSeen.countDown();
                throw new VMDisconnectedException();
            } // if
            return next;
        }

        /** Opens a scope that keeps no sets and measures time with this guest's clock. */
        GuestInvocation.Scope open(GuestInvocation.ClassPrepareHandler handler) {
            return open(handler, set -> false);
        }

        /** Opens a scope that keeps the selected sets and measures time with this guest's clock. */
        GuestInvocation.Scope open(GuestInvocation.ClassPrepareHandler handler, Predicate<EventSet> kept) {
            return open(handler, kept, Pausable.NONE);
        }

        /** Opens a scope that keeps the selected sets, pauses the given events, and uses this guest's clock. */
        GuestInvocation.Scope open(GuestInvocation.ClassPrepareHandler handler, Predicate<EventSet> kept,
                Pausable pausable) {
            return GuestInvocation.open(vm, handler, kept, pausable, () -> {
                reads.incrementAndGet();
                return now.get();
            });
        }

        /** Moves the clock to a number of milliseconds after it started. */
        void at(long millis) {
            now.set(TimeUnit.MILLISECONDS.toNanos(millis));
        }

        /**
         * Waits until the helper has finished a check of the limits that read the clock after this method began. The
         * helper checks once per set and once per poll while threads are held, so this must be called only then.
         */
        void checked() throws InterruptedException {
            long before = reads.get();
            await("a check of the limits", () -> reads.get() >= before + 2);
        }

        /**
         * Offers a suspending set of another thread during a call and waits until the helper has held it, so a later
         * move of the clock cannot change when the hold began.
         */
        void hold(Sent sent) throws InterruptedException {
            deliver(sent);
            checked();
        }

        /** Disconnects the guest: removals fail from now on. */
        void disconnect() {
            queue.add(gone);
        }

        /** Offers a set and waits until the helper has taken it and begun to apply the policy. */
        void deliver(Sent sent) throws InterruptedException {
            queue.add(sent.set);
            assertThat(sent.seen.await(10, TimeUnit.SECONDS)).as("the helper took " + sent.set).isTrue();
        }
    }

    /**
     * A guest thread that counts its suspensions and resumptions, and reports a status: running unless a test sets
     * another status or an exception to throw. It also reports a thread group and stack frames, or an exception to
     * throw for them.
     */
    private static final class GuestThread {
        final AtomicInteger suspends = new AtomicInteger();
        final AtomicInteger resumes = new AtomicInteger();
        final AtomicInteger statusReads = new AtomicInteger();
        volatile Object status = ThreadReference.THREAD_STATUS_RUNNING;
        /** Failures that the thread's {@code resume} and {@code suspend} throw, or null. */
        volatile RuntimeException resumeFailure;
        volatile RuntimeException suspendFailure;
        volatile Object group;
        volatile Object frames = List.of();
        /** The value of the thread's {@code holder} field, or null when its class cannot be read. */
        volatile Value holder;
        /** Whether the thread's class can be read although its {@code holder} field is null, as a virtual thread's. */
        volatile boolean holderless;
        final ThreadReference reference;

        GuestThread(String name, Object group) {
            this(name);
            this.group = group;
        }

        GuestThread(String name) {
            reference = fake(ThreadReference.class, name, (method, arguments) -> switch (method) {
            case "suspend" -> {
                if (suspendFailure != null) {
                    throw suspendFailure;
                } // if
                suspends.incrementAndGet();
                yield null;
            }
            case "resume" -> {
                if (resumeFailure != null) {
                    throw resumeFailure;
                } // if
                resumes.incrementAndGet();
                yield null;
            }
            case "status" -> {
                statusReads.incrementAndGet();
                if (status instanceof RuntimeException unreadable) {
                    throw unreadable;
                } // if
                yield status;
            }
            case "name" -> name;
            case "threadGroup" -> answer(group);
            case "frames" -> answer(frames);
            case "referenceType" -> {
                if (holder == null && !holderless) {
                    throw new UnsupportedOperationException(method);
                } // if
                yield classType("java.lang.Thread", "holder");
            }
            case "getValue" -> holder;
            default -> throw new UnsupportedOperationException(method);
            });
        }

        /** Gives the thread a {@code holder} that reports whether it is a daemon. */
        GuestThread daemon(Value daemon) {
            holder = fake(ObjectReference.class, "holder", (method, arguments) -> switch (method) {
            case "referenceType" -> classType("java.lang.Thread$FieldHolder", "daemon");
            case "getValue" -> daemon;
            default -> throw new UnsupportedOperationException(method);
            });
            return this;
        }

        /** Gives the thread a {@code holder} whose {@code threadStatus} field holds JVMTI thread-state bits. */
        GuestThread threadStatus(int bits) {
            IntegerValue state = fake(IntegerValue.class, String.valueOf(bits), (method, arguments) -> switch (method) {
            case "value" -> bits;
            default -> throw new UnsupportedOperationException(method);
            });
            holder = fake(ObjectReference.class, "holder", (method, arguments) -> switch (method) {
            case "referenceType" -> classType("java.lang.Thread$FieldHolder", "threadStatus");
            case "getValue" -> state;
            default -> throw new UnsupportedOperationException(method);
            });
            return this;
        }

        GuestThread daemon(boolean daemon) {
            return daemon(fake(BooleanValue.class, String.valueOf(daemon), (method, arguments) -> daemon));
        }

        private static Object answer(Object value) throws Throwable {
            if (value instanceof Throwable failure) {
                throw failure;
            } // if
            return value;
        }
    }

    private static ThreadGroupReference group(String name, ThreadGroupReference parent) {
        return fake(ThreadGroupReference.class, name, (method, arguments) -> switch (method) {
        case "name" -> name;
        case "parent" -> parent;
        default -> throw new UnsupportedOperationException(method);
        });
    }

    /** A class without a superclass that declares one field. */
    private static ClassType classType(String name, String field) {
        Field declared = fake(Field.class, name + "." + field, (method, arguments) -> null);
        return fake(ClassType.class, name, (method, arguments) -> switch (method) {
        case "name" -> name;
        case "fieldByName" -> arguments[0].equals(field) ? declared : null;
        case "superclass" -> null;
        default -> throw new UnsupportedOperationException(method);
        });
    }

    /** A stack frame in a method of the named class. */
    private static StackFrame frame(String declaringType) {
        ReferenceType type = fake(ReferenceType.class, declaringType, (method, arguments) -> declaringType);
        Location location = fake(Location.class, declaringType, (method, arguments) -> type);
        return fake(StackFrame.class, declaringType, (method, arguments) -> location);
    }

    /**
     * An event request of a type that logs its enabling and disabling as {@code label.disable} and
     * {@code label.enable}, and fails the one named by {@code failOn} with a given exception.
     */
    private static <T extends EventRequest> T request(Class<T> type, String label, boolean enabled, List<String> log,
            String failOn, RuntimeException failure) {
        boolean[] state = { enabled };
        return fake(type, label, (method, arguments) -> switch (method) {
        case "isEnabled" -> state[0];
        case "disable", "enable" -> {
            if ((label + "." + method).equals(failOn)) {
                throw failure;
            } // if
            log.add(label + "." + method);
            state[0] = method.equals("enable");
            yield null;
        }
        default -> throw new UnsupportedOperationException(method);
        });
    }

    private static <T extends EventRequest> T request(Class<T> type, String label, boolean enabled,
            List<String> log) {
        return request(type, label, enabled, log, null, null);
    }

    /** Waits until a condition holds, failing after ten seconds. */
    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited for " + what).isLessThan(end);
            Thread.sleep(5);
        } // while
    }

    /** A set, its resumptions, and a latch released when the helper first asks for its suspend policy. */
    private record Sent(EventSet set, AtomicInteger resumes, CountDownLatch seen) {}

    private static Sent set(Guest guest, String label, int policy, Event... events) {
        return set(guest, label, policy, null, events);
    }

    private static Sent set(Guest guest, String label, int policy, RuntimeException resumeFailure, Event... events) {
        AtomicInteger resumes = new AtomicInteger();
        CountDownLatch seen = new CountDownLatch(1);
        List<Event> list = List.of(events);
        EventSet set = fake(EventSet.class, label, (name, arguments) -> switch (name) {
        case "iterator" -> list.iterator();
        case "suspendPolicy" -> {
            seen.countDown();
            yield policy;
        }
        case "resume" -> {
            if (resumeFailure != null) {
                throw resumeFailure;
            } // if
            resumes.incrementAndGet();
            yield null;
        }
        case "virtualMachine" -> guest.vm;
        default -> throw new UnsupportedOperationException(name);
        });
        return new Sent(set, resumes, seen);
    }

    private static BreakpointEvent breakpoint(GuestThread thread) {
        return fake(BreakpointEvent.class, "breakpoint", (name, arguments) -> name.equals("thread") ? thread.reference
                : null);
    }

    private static BreakpointEvent breakpointAt(GuestThread thread, Location location) {
        return fake(BreakpointEvent.class, "breakpoint", (name, arguments) -> switch (name) {
        case "thread" -> thread.reference;
        case "location" -> location;
        default -> throw new UnsupportedOperationException(name);
        });
    }

    private static MethodExitEvent exit(GuestThread thread, Method method) {
        return fake(MethodExitEvent.class, "exit", (name, arguments) -> switch (name) {
        case "thread" -> thread.reference;
        case "method" -> method;
        default -> throw new UnsupportedOperationException(name);
        });
    }

    private static ClassPrepareEvent prepare(GuestThread thread) {
        return fake(ClassPrepareEvent.class, "prepare", (name, arguments) -> name.equals("thread") ? thread.reference
                : null);
    }

    private static ThreadStartEvent threadStart() {
        return fake(ThreadStartEvent.class, "thread start", (name, arguments) -> null);
    }

    private static ThreadStartEvent threadStart(GuestThread thread) {
        return fake(ThreadStartEvent.class, "thread start", (name, arguments) -> name.equals("thread")
                ? thread.reference : null);
    }

    private static final Value RESULT = fake(Value.class, "result", (name, arguments) -> null);

    private static final GuestInvocation.ClassPrepareHandler IGNORE = event -> { };

    /** A call that runs work on the event-loop thread, then returns {@link #RESULT}. */
    private static Value call(GuestInvocation.Scope scope, GuestThread thread, Work work) throws Exception {
        return call(scope, thread, false, work);
    }

    /** A call, quiet or not, that runs work on the event-loop thread, then returns {@link #RESULT}. */
    private static Value call(GuestInvocation.Scope scope, GuestThread thread, boolean quiet, Work work)
            throws Exception {
        return call(scope, thread, quiet, false, work);
    }

    /** A call, quiet or not, that lets only its thread run or not, and runs work, then returns {@link #RESULT}. */
    private static Value call(GuestInvocation.Scope scope, GuestThread thread, boolean quiet, boolean solo, Work work)
            throws Exception {
        return scope.call(thread.reference, true, quiet, solo, () -> {
            try {
                work.run();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } // try
            return RESULT;
        });
    }

    /** Work done inside a fake call. */
    @FunctionalInterface
    private interface Work {
        void run() throws InterruptedException;
    }

    private static List<EventSet> drainDeferred(VirtualMachine vm) {
        List<EventSet> sets = new ArrayList<>();
        for (EventSet next = GuestInvocation.nextDeferred(vm); next != null; next = GuestInvocation.nextDeferred(vm)) {
            sets.add(next);
        } // for
        return sets;
    }

    private static Method method(String declaringType, String name, String signature) {
        ReferenceType type = fake(ReferenceType.class, declaringType, (method, arguments) -> declaringType);
        return fake(Method.class, name, (method, arguments) -> switch (method) {
        case "name" -> name;
        case "signature" -> signature;
        case "declaringType" -> type;
        case "isPrivate" -> false;
        default -> throw new UnsupportedOperationException(method);
        });
    }

    /** A receiver whose calls record their options. */
    private static ObjectReference receiver(Guest guest, List<Integer> options) {
        return fake(ObjectReference.class, "receiver", (name, arguments) -> switch (name) {
        case "virtualMachine" -> guest.vm;
        case "invokeMethod" -> {
            options.add((Integer) arguments[3]);
            yield RESULT;
        }
        default -> throw new UnsupportedOperationException(name);
        });
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Routing

    @Test
    void callsWithoutAScopeForTheirGuestRunDirectlyWithTheCallersOptions() throws Exception {
        Guest guest = new Guest();
        Guest other = new Guest();
        List<Integer> options = new ArrayList<>();
        Method intValue = method("java.lang.Integer", "intValue", "()I");
        assertThat(GuestInvocation.invoke(receiver(guest, options), null, intValue, List.of(), 0)).isSameAs(RESULT);
        assertThat(GuestInvocation.nextDeferred(guest.vm)).isNull();
        GuestInvocation.Scope scope = GuestInvocation.open(other.vm, IGNORE, set -> false, Pausable.NONE);
        try {
            GuestInvocation.invoke(receiver(guest, options), null, intValue, List.of(), 0);
            assertThat(GuestInvocation.nextDeferred(guest.vm)).isNull();
        } finally {
            scope.close();
        } // try
        assertThat(options).containsExactly(0, 0);
    }

    @Test
    void platformAccessorsAreAnExplicitAllowList() {
        for (String[] accessor : new String[][] { { "java.lang.Boolean", "booleanValue", "()Z" },
            { "java.lang.Byte", "byteValue", "()B" }, { "java.lang.Character", "charValue", "()C" },
            { "java.lang.Short", "shortValue", "()S" }, { "java.lang.Integer", "intValue", "()I" },
            { "java.lang.Long", "longValue", "()J" }, { "java.lang.Float", "floatValue", "()F" },
            { "java.lang.Double", "doubleValue", "()D" }, { "java.lang.Enum", "hashCode", "()I" },
            { "java.util.HashMap$Node", "getKey", "()Ljava/lang/Object;" },
            { "java.util.HashMap$Node", "getValue", "()Ljava/lang/Object;" },
            { "java.util.TreeMap$Entry", "getKey", "()Ljava/lang/Object;" },
            { "java.util.TreeMap$Entry", "getValue", "()Ljava/lang/Object;" },
            { "java.util.AbstractMap$SimpleEntry", "getKey", "()Ljava/lang/Object;" },
            { "java.util.AbstractMap$SimpleEntry", "getValue", "()Ljava/lang/Object;" },
            { "java.util.AbstractMap$SimpleImmutableEntry", "getKey", "()Ljava/lang/Object;" },
            { "java.util.AbstractMap$SimpleImmutableEntry", "getValue", "()Ljava/lang/Object;" },
            { "java.util.KeyValueHolder", "getKey", "()Ljava/lang/Object;" },
            { "java.util.KeyValueHolder", "getValue", "()Ljava/lang/Object;" },
            { "java.util.concurrent.ConcurrentHashMap$Node", "getKey", "()Ljava/lang/Object;" },
            { "java.util.concurrent.ConcurrentHashMap$Node", "getValue", "()Ljava/lang/Object;" } }) {
            assertThat(GuestInvocation.isPlatformAccessor(method(accessor[0], accessor[1], accessor[2])))
                    .as(String.join(".", accessor)).isTrue();
        } // for
        assertThat(GuestInvocation.isPlatformAccessor(method("java.lang.Integer", "hashCode", "()I"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("java.lang.Integer", "longValue", "()J"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("java.util.HashMap$Node", "setValue",
                "(Ljava/lang/Object;)Ljava/lang/Object;"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("MyEntry", "getKey", "()Ljava/lang/Object;"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("Color", "hashCode", "()I"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("java.util.Map", "size", "()I"))).isFalse();
    }

    @Test
    void platformAccessorsRunSingleThreadedAndOtherCallsKeepTheirOptions() throws Exception {
        Guest guest = new Guest();
        List<Integer> options = new ArrayList<>();
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE, set -> false, Pausable.NONE);
        try {
            GuestInvocation.invoke(receiver(guest, options), null, method("java.lang.Enum", "hashCode", "()I"),
                    List.of(), 0);
            GuestInvocation.invoke(receiver(guest, options), null, method("Box", "entrySet", "()Ljava/util/Set;"),
                    List.of(), 0);
            GuestInvocation.invoke(receiver(guest, options), null, method("java.io.PrintStream", "flush", "()V"),
                    List.of(), ObjectReference.INVOKE_SINGLE_THREADED);
        } finally {
            scope.close();
        } // try
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED, 0,
                ObjectReference.INVOKE_SINGLE_THREADED);
    }

    @Test
    void closingAScopeRestoresTheScopeItWasOpenedIn() throws Exception {
        Guest outer = new Guest();
        Guest inner = new Guest();
        List<Integer> options = new ArrayList<>();
        Method intValue = method("java.lang.Integer", "intValue", "()I");
        GuestInvocation.Scope first = GuestInvocation.open(outer.vm, IGNORE, set -> false, Pausable.NONE);
        GuestInvocation.open(inner.vm, IGNORE, set -> false, Pausable.NONE).close();
        GuestInvocation.invoke(receiver(outer, options), null, intValue, List.of(), 0);
        first.close();
        GuestInvocation.invoke(receiver(outer, options), null, intValue, List.of(), 0);
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED, 0);
    }

    @Test
    void setsAreClassifiedByTheirEvents() {
        Guest guest = new Guest();
        GuestThread thread = new GuestThread("worker");
        VMDeathEvent death = fake(VMDeathEvent.class, "death", (name, arguments) -> null);
        VMDisconnectEvent disconnect = fake(VMDisconnectEvent.class, "disconnect", (name, arguments) -> null);
        int all = EventRequest.SUSPEND_ALL;
        assertThat(GuestInvocation.terminal(set(guest, "death", all, death).set())).isTrue();
        assertThat(GuestInvocation.terminal(set(guest, "disconnect", 0, disconnect).set())).isTrue();
        assertThat(GuestInvocation.terminal(set(guest, "bp", all, breakpoint(thread)).set())).isFalse();
        assertThat(GuestInvocation.threadOf(set(guest, "bp", all, breakpoint(thread)).set()))
                .isSameAs(thread.reference);
        assertThat(GuestInvocation.threadOf(set(guest, "prepare", all, prepare(thread)).set()))
                .isSameAs(thread.reference);
        assertThat(GuestInvocation.threadOf(set(guest, "start", all, threadStart()).set())).isNull();
        assertThat(GuestInvocation.threadOf(set(guest, "empty", all).set())).isNull();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Sets raised during a call

    @Test
    void theInvokingThreadsSetsAreHandledAndResumedDuringTheCall() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        List<ClassPrepareEvent> admitted = Collections.synchronizedList(new ArrayList<>());
        ClassPrepareEvent prepared = prepare(main);
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(main));
        Sent cpe = set(guest, "prepare", EventRequest.SUSPEND_ALL, prepared);
        try (GuestInvocation.Scope scope = guest.open(admitted::add)) {
            assertThat(call(scope, main, () -> {
                guest.deliver(bp);
                guest.deliver(cpe);
            })).isSameAs(RESULT);
            assertThat(admitted).containsExactly(prepared);
            assertThat(bp.resumes()).hasValue(1);
            assertThat(cpe.resumes()).hasValue(1);
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
        assertThat(main.suspends).hasValue(0);
    }

    @Test
    void anotherThreadsClassPrepareSetIsAdmittedAndResumed() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        List<ClassPrepareEvent> admitted = Collections.synchronizedList(new ArrayList<>());
        Sent cpe = set(guest, "prepare", EventRequest.SUSPEND_ALL, prepare(worker));
        try (GuestInvocation.Scope scope = guest.open(admitted::add)) {
            call(scope, main, () -> guest.deliver(cpe));
            assertThat(admitted).hasSize(1);
            assertThat(cpe.resumes()).hasValue(1);
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    @Test
    void anotherThreadsSuspendingSetIsHeldThenRestoredAndServedFirst() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent all = set(guest, "all", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent own = set(guest, "own", EventRequest.SUSPEND_EVENT_THREAD, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.deliver(all);
                guest.deliver(own);
            });
            assertThat(worker.suspends).as("held").hasValue(2);
            assertThat(all.resumes()).hasValue(1);
            assertThat(own.resumes()).hasValue(1);
            scope.settle();
            // The SUSPEND_ALL set suspends the whole guest again; the hold stands in for the event thread's.
            assertThat(guest.suspends).hasValue(1);
            assertThat(worker.resumes).hasValue(1);
            assertThat(drainDeferred(guest.vm)).containsExactly(all.set(), own.set());
        } // try
        assertThat(all.resumes()).as("close leaves the sets the loop took to the loop").hasValue(1);
        assertThat(guest.resumes).hasValue(0);
    }

    @Test
    void nonSuspendingAndThreadlessSetsAreDeferredOrResumed() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent quiet = set(guest, "quiet", EventRequest.SUSPEND_NONE, breakpoint(worker));
        Sent start = set(guest, "start", EventRequest.SUSPEND_ALL, threadStart());
        Sent quietStart = set(guest, "quiet start", EventRequest.SUSPEND_NONE, threadStart());
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.deliver(quiet);
                guest.deliver(start);
                guest.deliver(quietStart);
            });
            assertThat(start.resumes()).hasValue(1);
            assertThat(drainDeferred(guest.vm)).containsExactly(quiet.set(), quietStart.set());
        } // try
        assertThat(quiet.resumes()).hasValue(0);
        assertThat(worker.suspends).hasValue(0);
    }

    /**
     * The loop's own class-prepare events go to the scope's handler. The invoking thread's watchpoint set, which
     * suspends nothing, is recorded and not resumed. A set deferred while no call runs that suspends nothing, or that
     * has no thread, is not held when the next call begins, and the loop takes it as it arrived.
     */
    @Test
    void setsThatSuspendNothingAreNeitherResumedNorHeld() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        List<ClassPrepareEvent> admitted = Collections.synchronizedList(new ArrayList<>());
        EventRequest unwatched = fake(EventRequest.class, "unwatched", (name, arguments) -> null);
        ModificationWatchpointEvent store = fake(ModificationWatchpointEvent.class, "store", (name, arguments) ->
                switch (name) {
                case "thread" -> main.reference;
                case "request" -> unwatched;
                default -> throw new UnsupportedOperationException(name);
                });
        Sent own = set(guest, "own store", EventRequest.SUSPEND_NONE, store);
        Sent quiet = set(guest, "quiet", EventRequest.SUSPEND_NONE, breakpoint(worker));
        Sent threadless = set(guest, "threadless", EventRequest.SUSPEND_NONE, threadStart());
        try (GuestInvocation.Scope scope = guest.open(admitted::add)) {
            ClassPrepareEvent loaded = prepare(main);
            scope.prepared(loaded);
            assertThat(admitted).containsExactly(loaded);
            call(scope, main, () -> guest.deliver(own));
            assertThat(own.resumes()).as("suspends nothing").hasValue(0);
            guest.deliver(quiet);
            guest.deliver(threadless);
            call(scope, main, () -> { });
            assertThat(worker.suspends).as("not held").hasValue(0);
            assertThat(drainDeferred(guest.vm)).containsExactly(quiet.set(), threadless.set());
        } // try
        assertThat(quiet.resumes()).hasValue(0);
        assertThat(threadless.resumes()).hasValue(0);
    }

    /**
     * A set held during one call of a capture is still held when the capture's next call begins: it is not held a
     * second time, but it starts that call's limits, and the loop takes it once with its suspension restored.
     */
    @Test
    void aSetHeldDuringOneCallStaysHeldThroughTheNext() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        main.status = ThreadReference.THREAD_STATUS_MONITOR;
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> guest.hold(held));
            guest.at(GuestInvocation.STALL_LIMIT_MILLIS);
            call(scope, main, () -> {
                guest.at(2 * GuestInvocation.STALL_LIMIT_MILLIS - 1);
                guest.checked();
                assertThat(worker.resumes).as("held for the stall limit from this call").hasValue(0);
            });
            assertThat(worker.suspends).as("held once").hasValue(1);
            assertThat(drainDeferred(guest.vm)).containsExactly(held.set());
        } // try
        assertThat(worker.resumes).as("restored for the loop").hasValue(1);
    }

    @Test
    void aTerminalSetReplacesEveryEarlierDeferredSet() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent death = set(guest, "death", EventRequest.SUSPEND_ALL, fake(VMDeathEvent.class, "death",
                (name, arguments) -> null));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.deliver(bp);
                guest.queue.add(death.set());
            });
            assertThat(drainDeferred(guest.vm)).containsExactly(death.set());
        } // try
        assertThat(death.resumes()).as("the loop handles the death set itself").hasValue(0);
    }

    @Test
    void setsQueuedWhenTheCallReturnsAreHandledBeforeItReturns() throws Exception {
        Guest guest = new Guest();
        guest.late = true;
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        List<ClassPrepareEvent> admitted = Collections.synchronizedList(new ArrayList<>());
        Sent cpe = set(guest, "prepare", EventRequest.SUSPEND_ALL, prepare(main));
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(admitted::add)) {
            call(scope, main, () -> {
                guest.queue.add(cpe.set());
                guest.queue.add(bp.set());
            });
            assertThat(admitted).hasSize(1);
            assertThat(cpe.resumes()).hasValue(1);
            assertThat(worker.suspends).as("held").hasValue(1);
            assertThat(drainDeferred(guest.vm)).containsExactly(bp.set());
        } // try
    }

    @Test
    void aDisconnectedGuestEndsTheHelpersWorkWithoutFailingTheCall() throws Exception {
        // The helper is already waiting when the guest disconnects, so only its drain after the call sees it.
        Guest late = new Guest();
        late.late = true;
        try (GuestInvocation.Scope scope = late.open(IGNORE)) {
            assertThat(call(scope, new GuestThread("main"), () -> {
                await("the helper's wait", () -> late.lateWaits.get() > 0);
                late.disconnect();
            })).isSameAs(RESULT);
            assertThat(call(scope, new GuestThread("main"), () -> { })).isSameAs(RESULT);
            assertThat(drainDeferred(late.vm)).isEmpty();
        } // try
        // The helper waits for the next set during the call and sees the disconnection there.
        Guest waiting = new Guest();
        try (GuestInvocation.Scope scope = waiting.open(IGNORE)) {
            assertThat(call(scope, new GuestThread("main"), () -> {
                waiting.disconnect();
                waiting.goneSeen.await();
            })).isSameAs(RESULT);
            assertThat(call(scope, new GuestThread("main"), () -> { })).isSameAs(RESULT);
            assertThat(drainDeferred(waiting.vm)).isEmpty();
        } // try
    }

    @Test
    void handlerFailuresFailTheCallAfterItReturns() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        AtomicInteger admissions = new AtomicInteger();
        GuestInvocation.ClassPrepareHandler failing = event -> {
            switch (admissions.incrementAndGet()) {
            case 1 -> throw new AbsentInformationException("no lines");
            case 2 -> throw new IllegalArgumentException("second");
            case 3 -> throw new IllegalStateException("third");
            default -> throw new VMDisconnectedException();
            } // switch
        };
        Sent first = set(guest, "first", EventRequest.SUSPEND_ALL, prepare(main));
        Sent second = set(guest, "second", EventRequest.SUSPEND_ALL, prepare(main));
        Sent third = set(guest, "third", EventRequest.SUSPEND_ALL, prepare(main));
        Sent gone = set(guest, "gone", EventRequest.SUSPEND_ALL, prepare(main));
        try (GuestInvocation.Scope scope = guest.open(failing)) {
            assertThatThrownBy(() -> call(scope, main, () -> {
                guest.deliver(first);
                guest.deliver(second);
            })).isInstanceOf(IllegalStateException.class).hasMessage("Failed to admit a prepared class")
                    .hasCauseInstanceOf(AbsentInformationException.class);
            assertThat(first.resumes()).hasValue(1);
            assertThat(second.resumes()).hasValue(1);
            assertThatThrownBy(() -> call(scope, main, () -> guest.deliver(third)))
                    .isInstanceOf(IllegalStateException.class).hasMessage("third");
            assertThat(call(scope, main, () -> guest.deliver(gone))).isSameAs(RESULT);
        } // try
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Sets raised between calls, and the hold and stall limits

    /**
     * Sets that arrive after a call, before the loop settles, stay deferred with their own suspension; the next call
     * holds the suspending ones that have a thread. That call keeps running until it has held them for the hold limit:
     * the held class-prepare set is admitted, the other held set is dropped, a later suspending set is resumed and
     * dropped, and sets that were never held stay deferred for the loop. The loop's trace session is told that sets
     * were dropped.
     */
    @Test
    void heldThreadsAreReleasedWhenACallHoldsThemForTheHoldLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        List<ClassPrepareEvent> admitted = Collections.synchronizedList(new ArrayList<>());
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent cpe = set(guest, "prepare", EventRequest.SUSPEND_ALL, prepare(worker));
        Sent quiet = set(guest, "quiet", EventRequest.SUSPEND_NONE, breakpoint(worker));
        Sent quietStart = set(guest, "quiet start", EventRequest.SUSPEND_NONE, threadStart());
        Sent later = set(guest, "later", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (TraceSession session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, false);
                GuestInvocation.Scope scope = guest.open(admitted::add)) {
            call(scope, main, () -> { });
            for (Sent sent : List.of(bp, cpe, quiet, quietStart)) {
                guest.deliver(sent);
            } // for
            call(scope, main, () -> {
                assertThat(worker.suspends).as("held when the call began").hasValue(2);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS - 1);
                guest.checked();
                assertThat(worker.resumes).as("held until the limit").hasValue(0);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS);
                await("the release", () -> worker.resumes.get() == 2);
                guest.deliver(later);
            });
            assertThat(admitted).hasSize(1);
            assertThat(bp.resumes()).hasValue(1);
            assertThat(cpe.resumes()).hasValue(1);
            assertThat(later.resumes()).hasValue(1);
            scope.settle();
            assertThat(guest.suspends).as("nothing left to restore").hasValue(0);
            assertThat(drainDeferred(guest.vm)).containsExactly(quiet.set(), quietStart.set());
            call(scope, main, () -> { });
            assertThat(session.result("modern", null, null).diagnostics())
                    .filteredOn(message -> message.contains("released without capture")).hasSize(1);
        } // try
    }

    /**
     * The invoking thread's own sets show that the call progresses, so they restart the hold limit, which bounds only
     * a stretch without them; however slowly they arrive, the event limit, which counts them, releases the held thread
     * once the call has raised that many while holding it. The helper counts each set as it handles it, so sets that
     * never let the queue go idle cannot postpone the release.
     */
    @Test
    void theCallsOwnSetsRestartTheHoldLimitAndCountTowardTheEventLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        long limit = GuestInvocation.HOLD_LIMIT_MILLIS;
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.hold(held);
                guest.at(limit - 1);
                guest.deliver(set(guest, "own", EventRequest.SUSPEND_ALL, breakpoint(main)));
                guest.at(2 * limit - 2);
                guest.checked();
                assertThat(worker.resumes).as("the call's own set restarted the hold limit").hasValue(0);
                for (int i = 2; i < GuestInvocation.EVENT_LIMIT; i++) {
                    guest.deliver(set(guest, "own", EventRequest.SUSPEND_ALL, breakpoint(main)));
                } // for
                guest.checked();
                assertThat(worker.resumes).as("held below the event limit").hasValue(0);
                guest.deliver(set(guest, "own", EventRequest.SUSPEND_ALL, breakpoint(main)));
                await("the release at the event limit", () -> worker.resumes.get() == 1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    @Test
    void aSecondHeldSetKeepsTheFirstSetsHoldTime() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent first = set(guest, "first", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent second = set(guest, "second", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.hold(first);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS / 2);
                guest.deliver(second);
                guest.checked();
                assertThat(worker.resumes).as("both held").hasValue(0);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS);
                await("both released at the first set's limit", () -> worker.resumes.get() == 2);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    /**
     * A call whose thread is blocked, waiting, or sleeping, and raises no events, shows no progress: once it has shown
     * none for the stall limit, the held thread is released, long before the hold limit.
     */
    @Test
    void aCallThatStallsReleasesHeldThreadsAtTheStallLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        main.status = ThreadReference.THREAD_STATUS_MONITOR;
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.hold(held);
                guest.at(GuestInvocation.STALL_LIMIT_MILLIS - 1);
                guest.checked();
                assertThat(worker.resumes).as("held while the stall is short").hasValue(0);
                assertThat(main.statusReads.get()).as("the status was polled").isPositive();
                guest.at(GuestInvocation.STALL_LIMIT_MILLIS);
                await("the release", () -> worker.resumes.get() == 1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    /**
     * A call whose thread is running progresses even when it raises no events, however slowly the guest runs: the
     * held thread stays held past the stall limit, and once the call's thread stops running, the stall limit counts
     * from the last poll that found it running.
     */
    @Test
    void aRunningCallKeepsHeldThreadsPastTheStallLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        long stall = GuestInvocation.STALL_LIMIT_MILLIS;
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.hold(held);
                guest.at(2 * stall);
                guest.checked();
                assertThat(worker.resumes).as("held while the call runs").hasValue(0);
                main.status = ThreadReference.THREAD_STATUS_WAIT;
                guest.at(3 * stall - 1);
                guest.checked();
                assertThat(worker.resumes).as("held until the stall limit after the last progress").hasValue(0);
                guest.at(3 * stall);
                await("the release", () -> worker.resumes.get() == 1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    /**
     * A call that was already sleeping before another thread was held was not waiting for that thread: the stall limit
     * counts from the hold, so the held thread is kept for the whole limit rather than released at once.
     */
    @Test
    void aCallAlreadyStalledWhenAThreadIsHeldKeepsItForTheStallLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        main.status = ThreadReference.THREAD_STATUS_SLEEPING;
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        long stall = GuestInvocation.STALL_LIMIT_MILLIS;
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.at(2 * stall);
                guest.hold(held);
                assertThat(worker.resumes).as("held although the call already slept").hasValue(0);
                guest.at(3 * stall - 1);
                guest.checked();
                assertThat(worker.resumes).as("held until the stall limit after the hold").hasValue(0);
                guest.at(3 * stall);
                await("the release", () -> worker.resumes.get() == 1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    /**
     * A call that lets only its thread run and stalls, as a flush waiting for a lock that a suspended thread holds
     * does, lets every other thread run once it has shown no progress for the stall limit: each is resumed once, and
     * suspended again when the call returns, before the call's acknowledgement. A thread that has ended needs neither,
     * and a thread that cannot be suspended again is left as it is. Other threads' events during the rest of the call
     * are held as during any other call.
     */
    @Test
    void aSingleThreadedCallThatStallsLetsTheOtherThreadsRunUntilItReturns() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        GuestThread ended = new GuestThread("ended");
        GuestThread vanishing = new GuestThread("vanishing");
        ended.resumeFailure = new ObjectCollectedException();
        vanishing.suspendFailure = new VMDisconnectedException();
        guest.threads = List.of(main.reference, worker.reference, ended.reference, vanishing.reference);
        main.status = ThreadReference.THREAD_STATUS_MONITOR;
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            assertThat(call(scope, main, false, true, () -> {
                guest.at(GuestInvocation.STALL_LIMIT_MILLIS - 1);
                guest.checked();
                assertThat(worker.resumes).as("suspended while the stall is short").hasValue(0);
                guest.at(GuestInvocation.STALL_LIMIT_MILLIS);
                await("the others run", () -> worker.resumes.get() == 1 && vanishing.resumes.get() == 1);
                guest.hold(held);
                assertThat(worker.resumes).as("let run once").hasValue(1);
                assertThat(worker.suspends).as("held at its event").hasValue(1);
            })).isSameAs(RESULT);
            assertThat(main.resumes).as("the invoking thread").hasValue(0);
            assertThat(main.suspends).hasValue(0);
            assertThat(worker.suspends).as("held, then suspended again").hasValue(2);
            assertThat(ended.suspends).as("never resumed").hasValue(0);
            assertThat(drainDeferred(guest.vm)).containsExactly(held.set());
        } // try
    }

    /**
     * A call that lets only its thread run keeps the other threads suspended while it returns promptly or keeps
     * raising events of its own, however long it runs.
     */
    @Test
    void aSingleThreadedCallThatRaisesItsOwnEventsLetsNoOtherThreadRun() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        guest.threads = List.of(main.reference, worker.reference);
        long stall = GuestInvocation.STALL_LIMIT_MILLIS;
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, false, true, () -> { });
            call(scope, main, false, true, () -> {
                guest.at(stall - 1);
                guest.checked();
                Sent own = set(guest, "own", EventRequest.SUSPEND_ALL, breakpoint(main));
                guest.deliver(own);
                await("its own set resumed", () -> own.resumes().get() == 1);
                guest.at(2 * stall - 2);
                guest.checked();
            });
        } // try
        assertThat(worker.resumes).hasValue(0);
        assertThat(worker.suspends).hasValue(0);
    }

    /**
     * JDWP reports an invoking thread as running until its call raises an event of its own, so a platform thread's
     * status field, which shows that it is blocked, decides: the held thread is released at the stall limit. A
     * runnable status field, a thread without a {@code holder}, as a virtual thread is, and a {@code holder} without
     * the field leave the JDWP status, so the held thread is kept past the stall limit.
     */
    @Test
    void aPlatformThreadsStatusFieldShowsThatTheInvokingThreadIsBlocked() throws Exception {
        long stall = GuestInvocation.STALL_LIMIT_MILLIS;
        Guest guest = new Guest();
        GuestThread blocked = new GuestThread("blocked").threadStatus(0x401);
        GuestThread worker = new GuestThread("worker");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, blocked, () -> {
                guest.hold(held);
                guest.at(stall);
                await("the release", () -> worker.resumes.get() == 1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
        GuestThread virtual = new GuestThread("virtual");
        virtual.holderless = true;
        for (GuestThread caller : List.of(new GuestThread("runnable").threadStatus(0x5), virtual,
                new GuestThread("other holder").daemon(false))) {
            Guest other = new Guest();
            GuestThread kept = new GuestThread("worker");
            Sent waiting = set(other, "held", EventRequest.SUSPEND_ALL, breakpoint(kept));
            try (GuestInvocation.Scope scope = other.open(IGNORE)) {
                call(scope, caller, () -> {
                    other.hold(waiting);
                    other.at(2 * stall);
                    other.checked();
                    assertThat(kept.resumes).as(caller.reference.toString()).hasValue(0);
                });
                assertThat(drainDeferred(other.vm)).as(caller.reference.toString()).containsExactly(waiting.set());
            } // try
        } // for
    }

    /**
     * A status that cannot be read counts as progress, so only the hold limit releases the held thread; a guest that
     * has disconnected ends the helper's work, and the held set is left for the loop, which sees the disconnection.
     */
    @Test
    void anUnreadableStatusLeavesOnlyTheHoldLimit() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        main.status = new IllegalStateException("unreadable");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = guest.open(IGNORE)) {
            call(scope, main, () -> {
                guest.hold(held);
                guest.at(2 * GuestInvocation.STALL_LIMIT_MILLIS);
                guest.checked();
                assertThat(worker.resumes).as("held").hasValue(0);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS);
                await("the release", () -> worker.resumes.get() == 1);
            });
        } // try
        Guest gone = new Guest();
        GuestThread caller = new GuestThread("main");
        GuestThread stuck = new GuestThread("worker");
        caller.status = new VMDisconnectedException();
        Sent stranded = set(gone, "stranded", EventRequest.SUSPEND_ALL, breakpoint(stuck));
        try (GuestInvocation.Scope scope = gone.open(IGNORE)) {
            assertThat(call(scope, caller, () -> {
                gone.hold(stranded);
                gone.at(GuestInvocation.STALL_LIMIT_MILLIS);
                await("the status read", () -> caller.statusReads.get() == 1);
            })).isSameAs(RESULT);
            assertThat(drainDeferred(gone.vm)).containsExactly(stranded.set());
        } // try
        assertThat(stuck.resumes).as("restored for the loop, not released").hasValue(1);
        assertThat(gone.suspends).hasValue(1);
    }

    /**
     * A set the loop keeps is held like any other, whether it was deferred before the call or arrived during it, even
     * while the helper releases the other held threads, but it is never released or dropped: the loop takes it after
     * the capture, with its suspension restored. A kept set alone does not start the hold limit.
     */
    @Test
    void aKeptSetIsHeldUntilTheLoopTakesItAndNeverDropped() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread harness = new GuestThread("harness");
        GuestThread worker = new GuestThread("worker");
        Sent early = set(guest, "early sentinel", EventRequest.SUSPEND_ALL, breakpoint(harness));
        Sent late = set(guest, "late sentinel", EventRequest.SUSPEND_ALL, breakpoint(harness));
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent after = set(guest, "after", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Set<EventSet> sentinels = Set.of(early.set(), late.set());
        try (GuestInvocation.Scope scope = guest.open(IGNORE, sentinels::contains)) {
            call(scope, main, () -> { });
            guest.deliver(early);
            call(scope, main, () -> {
                assertThat(harness.suspends).as("held when the call began").hasValue(1);
                guest.at(GuestInvocation.HOLD_LIMIT_MILLIS);
                guest.deliver(bp);
                guest.checked();
                assertThat(worker.resumes).as("the hold limit counts from the first released set").hasValue(0);
                guest.at(2 * GuestInvocation.HOLD_LIMIT_MILLIS);
                await("the release", () -> worker.resumes.get() == 1);
                guest.deliver(late);
                guest.deliver(after);
            });
            assertThat(after.resumes()).as("dropped").hasValue(1);
            assertThat(harness.suspends).hasValue(2);
            assertThat(harness.resumes).as("kept").hasValue(0);
            scope.settle();
            assertThat(guest.suspends).as("both sentinels restored").hasValue(2);
            assertThat(drainDeferred(guest.vm)).containsExactly(early.set(), late.set());
        } // try
    }

    /**
     * The loops keep the exit of the job's outermost main call and, on a reusable guest, the job-completion sentinel.
     * The outermost call is the one a dedicated guest's launcher makes natively, with no frame below it, or the one a
     * reusable guest's harness makes reflectively; a main call that the program makes, recursively or from another
     * thread, is not kept. A stack that cannot be read keeps the exit.
     */
    @Test
    void theLoopsKeepTheOutermostMainExitAndTheJobCompletionSentinel() {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        int all = EventRequest.SUSPEND_ALL;
        Method entry = method("Main", "main", "([Ljava/lang/String;)V");
        Predicate<List<StackFrame>> kept = frames -> {
            main.frames = frames;
            return DebugTraceHelper.exitsMain(set(guest, "main exit", all, threadStart(), exit(main, entry)).set(),
                    "Main");
        };
        assertThat(kept.test(List.of(frame("Main")))).as("a dedicated guest's native call").isTrue();
        assertThat(kept.test(List.of(frame("Main"), frame("java.lang.invoke.LambdaForm$MH/0x01"),
                frame("jdk.internal.reflect.DirectMethodHandleAccessor"), frame("java.lang.reflect.Method"),
                frame("cs1302.tracer.internal.guest.GuestHarness"), frame("java.lang.Thread"))))
                .as("a reusable guest's reflective call").isTrue();
        assertThat(kept.test(List.of(frame("Main"), frame("Main")))).as("a recursive call").isFalse();
        assertThat(kept.test(List.of(frame("Main"), frame("Worker"), frame("java.lang.Thread"))))
                .as("a call from another thread").isFalse();
        main.frames = new IncompatibleThreadStateException();
        assertThat(DebugTraceHelper.exitsMain(set(guest, "main exit", all, exit(main, entry)).set(), "Main"))
                .as("an unreadable stack").isTrue();
        main.frames = new ObjectCollectedException();
        assertThat(DebugTraceHelper.exitsMain(set(guest, "main exit", all, exit(main, entry)).set(), "Main"))
                .as("an unreadable stack").isTrue();
        assertThat(DebugTraceHelper.exitsMain(set(guest, "helper exit", all, exit(main, method("Main", "helper",
                "()V"))).set(), "Main")).isFalse();
        assertThat(DebugTraceHelper.exitsMain(set(guest, "other main exit", all, exit(main, method("Other", "main",
                "()V"))).set(), "Main")).isFalse();
        assertThat(DebugTraceHelper.exitsMain(set(guest, "bp", all, breakpoint(main)).set(), "Main")).isFalse();
        Location sentinel = fake(Location.class, "sentinel", (name, arguments) -> null);
        Location elsewhere = fake(Location.class, "elsewhere", (name, arguments) -> null);
        assertThat(PersistentGuestSession.reaches(set(guest, "sentinel", all, threadStart(),
                breakpointAt(main, sentinel)).set(), sentinel)).isTrue();
        assertThat(PersistentGuestSession.reaches(set(guest, "elsewhere", all, breakpointAt(main, elsewhere)).set(),
                sentinel)).isFalse();
        assertThat(PersistentGuestSession.reaches(set(guest, "exit", all, exit(main, entry)).set(), sentinel))
                .isFalse();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Quiet calls

    /** Guest threads in the groups a JVM gives them, and the requests of a job. */
    private static final class Job {
        final ThreadGroupReference system = group("system", null);
        final ThreadGroupReference main = group("main", system);
        final GuestThread caller = new GuestThread("main", main);
        final GuestThread harness = new GuestThread("harness", main);
        final GuestThread worker = new GuestThread("worker", main);
        final GuestThread carrier = new GuestThread("carrier", group("CarrierThreads", system));
        final List<ThreadReference> jvm = List.of(new GuestThread("Reference Handler", system).reference,
                new GuestThread("Common-Cleaner", group("InnocuousThreadGroup", system)).reference,
                new GuestThread("ended", null).reference,
                new GuestThread("collected", new ObjectCollectedException()).reference);
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        final List<EventRequest> requests;
        final Pausable pausable;

        Job(String failOn, RuntimeException failure) {
            requests = List.of(request(BreakpointRequest.class, "bp", true, log, failOn, failure),
                    request(MethodExitRequest.class, "exit", true, log, failOn, failure),
                    request(ExceptionRequest.class, "exception", true, log, failOn, failure),
                    request(BreakpointRequest.class, "disabled", false, log),
                    request(ClassPrepareRequest.class, "prepare", true, log),
                    request(ModificationWatchpointRequest.class, "watch", true, log));
            pausable = new Pausable(() -> requests, thread -> !thread.equals(harness.reference));
        }

        Job() {
            this(null, null);
        }

        /** Lets the guest's live threads be the JVM's, the caller, and the given ones. */
        void alive(Guest guest, GuestThread... others) {
            List<ThreadReference> threads = new ArrayList<>(jvm);
            threads.add(caller.reference);
            for (GuestThread other : others) {
                threads.add(other.reference);
            } // for
            guest.threads = threads;
        }
    }

    private static final List<String> PAUSED = List.of("bp.disable", "exit.disable", "exception.disable");

    private static final List<String> RESUMED = List.of("bp.disable", "exit.disable", "exception.disable",
            "bp.enable", "exit.enable", "exception.enable");

    /** What a pause does to the thread-start request it adds: one that suspends only the starting thread. */
    private static final List<String> WATCHED = List.of("create", "setSuspendPolicy:" + EventRequest
            .SUSPEND_EVENT_THREAD, "enable", "delete:watch");

    /** A quiet call made through the scope, which records the request log while it runs. */
    private static List<String> quietly(GuestInvocation.Scope scope, Job job) throws Exception {
        List<String> during = new ArrayList<>();
        assertThat(scope.call(job.caller.reference, true, true, false, () -> {
            during.addAll(job.log);
            return RESULT;
        })).isSameAs(RESULT);
        return during;
    }

    /**
     * While no thread of the job but the caller is alive, a quiet call pauses the job's enabled breakpoint,
     * method-exit, and exception requests and enables them again when it returns. JVM system threads, threads that
     * have ended, and threads that the loop says run no job code, such as a reusable guest's harness, do not count.
     */
    @Test
    void aQuietCallPausesTheJobsRequestsWhileNoOtherJobThreadIsAlive() throws Exception {
        Guest guest = new Guest();
        Job job = new Job();
        job.alive(guest, job.harness);
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            assertThat(quietly(scope, job)).isEqualTo(PAUSED);
            assertThat(job.log).isEqualTo(RESUMED);
        } // try
        assertThat(guest.watch).isEqualTo(WATCHED);
    }

    /**
     * A thread that starts during a paused call ends the pause while its start still suspends it, so the requests are
     * enabled before it runs and it raises their events like any other thread; the call enables nothing again when it
     * returns. A set without a thread start, and the start of a thread that runs no job code, such as a reusable
     * guest's harness, leave the pause in place. A start without a thread ends it too.
     */
    @Test
    void aThreadStartedDuringAPausedCallEndsThePause() throws Exception {
        Guest guest = new Guest();
        Job job = new Job();
        job.alive(guest);
        GuestThread started = new GuestThread("started", job.main);
        int thread = EventRequest.SUSPEND_EVENT_THREAD;
        Sent harness = set(guest, "harness start", thread, threadStart(job.harness));
        Sent start = set(guest, "start", thread, prepare(job.worker), threadStart(started));
        Sent unnamed = set(guest, "unnamed start", thread, threadStart());
        List<List<String>> seen = new ArrayList<>();
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            call(scope, job.caller, true, () -> {
                guest.deliver(harness);
                seen.add(List.copyOf(job.log));
                guest.deliver(start);
                seen.add(List.copyOf(job.log));
            });
            assertThat(job.log).isEqualTo(RESUMED);
            job.log.clear();
            call(scope, job.caller, true, () -> guest.deliver(unnamed));
            assertThat(job.log).isEqualTo(RESUMED);
        } // try
        assertThat(seen).containsExactly(PAUSED, RESUMED);
        for (Sent sent : List.of(harness, start, unnamed)) {
            assertThat(sent.resumes()).as(sent.set().toString()).hasValue(1);
        } // for
        assertThat(guest.watch).isEqualTo(List.of(WATCHED, WATCHED).stream().flatMap(List::stream).toList());
    }

    /** When the guest already has an enabled thread-start request, a pause adds none of its own; a disabled one does not count. */
    @Test
    void aPauseAddsNoThreadStartRequestWhenTheLoopHasOne() throws Exception {
        Guest guest = new Guest();
        Job job = new Job();
        job.alive(guest);
        guest.starts = List.of(request(ThreadStartRequest.class, "loop start", true, job.log));
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            assertThat(quietly(scope, job)).isEqualTo(PAUSED);
        } // try
        assertThat(guest.watch).isEmpty();
        guest.starts = List.of(request(ThreadStartRequest.class, "disabled start", false, job.log));
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            quietly(scope, job);
        } // try
        assertThat(guest.watch).isEqualTo(WATCHED);
    }

    /**
     * A JVM system thread is a daemon in a top-level group or the innocuous-thread group; a thread the program creates
     * in such a group is not a daemon, so it counts as a job thread and a quiet call pauses nothing while it is alive.
     * A thread whose daemon status cannot be read counts by its group alone.
     */
    @Test
    void aNonDaemonThreadInTheSystemGroupIsAJobThread() throws Exception {
        Job job = new Job();
        GuestThread program = new GuestThread("program", job.system).daemon(false);
        assertThat(GuestInvocation.systemThread(program.reference)).isFalse();
        assertThat(GuestInvocation.systemThread(new GuestThread("jvm", job.system).daemon(true).reference)).isTrue();
        assertThat(GuestInvocation.systemThread(new GuestThread("cleaner", group("InnocuousThreadGroup",
                job.system)).daemon(false).reference)).isFalse();
        GuestThread noHolder = new GuestThread("no holder", job.system);
        noHolder.holder = fake(BooleanValue.class, "not a holder", (method, arguments) -> false);
        assertThat(GuestInvocation.systemThread(noHolder.reference)).isTrue();
        assertThat(GuestInvocation.systemThread(new GuestThread("no daemon", job.system).daemon((Value) null)
                .reference)).isTrue();
        assertThat(GuestInvocation.systemThread(job.worker.reference)).isFalse();
        Guest guest = new Guest();
        job.alive(guest, program);
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            assertThat(quietly(scope, job)).isEmpty();
        } // try
    }

    /**
     * Another thread that can run the job's code, including a virtual thread's carrier, can raise the job's events
     * during the call, so a quiet call pauses nothing then; nor does a call that is not quiet, or a scope with nothing
     * to pause.
     */
    @Test
    void aQuietCallPausesNothingWhileAnotherJobThreadIsAlive() throws Exception {
        Guest guest = new Guest();
        Job job = new Job();
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, job.pausable)) {
            for (GuestThread other : List.of(job.worker, job.carrier)) {
                job.alive(guest, other);
                assertThat(quietly(scope, job)).as(other.reference.name()).isEmpty();
            } // for
            job.alive(guest);
            call(scope, job.caller, () -> { });
        } // try
        assertThat(job.log).isEmpty();
        List<Integer> options = new ArrayList<>();
        Method toArray = method("Bag", "toArray", "()[Ljava/lang/Object;");
        Method getKey = method("java.util.HashMap$Node", "getKey", "()Ljava/lang/Object;");
        GuestInvocation.Scope nothing = guest.open(IGNORE);
        try {
            // No other job thread alive: quiet calls run single-threaded even when nothing is paused.
            job.alive(guest);
            assertThat(GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, toArray,
                    List.of(), 0)).isSameAs(RESULT);
            // Platform accessors passed to invokeQuietly fast-path single-threaded even when another thread is alive.
            job.alive(guest, job.worker);
            assertThat(GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, getKey,
                    List.of(), 0)).isSameAs(RESULT);
            // With another job thread alive, non-platform quiet calls keep the caller's options.
            assertThat(GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, toArray,
                    List.of(), 0)).isSameAs(RESULT);
            assertThat(GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, toArray,
                    List.of(), ObjectReference.INVOKE_SINGLE_THREADED)).isSameAs(RESULT);
        } finally {
            nothing.close();
        } // try
        assertThat(GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, toArray, List.of(),
                0)).as("without a scope").isSameAs(RESULT);
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED,
                ObjectReference.INVOKE_SINGLE_THREADED, 0, ObjectReference.INVOKE_SINGLE_THREADED, 0);
    }

    /**
     * A quiet batch checks for other job threads and pauses requests once across multiple quiet calls, re-enables them
     * once on close, and drops single-threaded isolation for later calls in the batch if a job thread starts or a solo
     * call stalls and shares. Without a scope, opening a quiet batch is a no-op.
     */
    @Test
    void aQuietBatchPausesOnceAndDropsIsolationAfterThreadStartOrShare() throws Exception {
        Guest guest = new Guest();
        Job job = new Job();
        Method getKey = method("MyEntry", "getKey", "()Ljava/lang/Object;");
        // Without a scope, quiet() is a no-op.
        GuestInvocation.quiet(guest.vm, job.caller.reference).close();

        // Isolated batch: pauses once across two quiet calls and upgrades both to single-threaded.
        job.alive(guest);
        List<Integer> options = new ArrayList<>();
        GuestInvocation.Scope isolatedScope = guest.open(IGNORE, set -> false, job.pausable);
        try {
            GuestInvocation.Quiet batch = GuestInvocation.quiet(guest.vm, job.caller.reference);
            try {
                GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, getKey, List.of(), 0);
                assertThat(job.log).isEqualTo(PAUSED);
                GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, getKey, List.of(), 0);
                assertThat(job.log).isEqualTo(PAUSED);
            } finally {
                batch.close();
            } // try
            assertThat(job.log).isEqualTo(RESUMED);
        } finally {
            isolatedScope.close();
        } // try
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED,
                ObjectReference.INVOKE_SINGLE_THREADED);
        assertThat(guest.watch).isEqualTo(WATCHED);

        // If another job thread starts during a batch call, later calls in the batch keep caller's options.
        job.log.clear();
        options.clear();
        job.alive(guest);
        GuestThread started = new GuestThread("started", job.main);
        Sent start = set(guest, "start", EventRequest.SUSPEND_EVENT_THREAD, threadStart(started));
        ObjectReference starter = fake(ObjectReference.class, "starter", (method, args) -> {
            if (method.equals("virtualMachine")) {
                return guest.vm;
            } // if
            if (method.equals("invokeMethod")) {
                options.add((Integer) args[3]);
                guest.deliver(start);
                return RESULT;
            } // if
            return null;
        });
        GuestInvocation.Scope startScope = guest.open(IGNORE, set -> false, job.pausable);
        try {
            GuestInvocation.Quiet batch = GuestInvocation.quiet(guest.vm, job.caller.reference);
            try {
                GuestInvocation.invokeQuietly(starter, job.caller.reference, getKey, List.of(), 0);
                GuestInvocation.invokeQuietly(receiver(guest, options), job.caller.reference, getKey, List.of(), 0);
            } finally {
                batch.close();
            } // try
        } finally {
            startScope.close();
        } // try
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED, 0);

        // If a solo call inside a batch stalls and shares, later calls in the batch keep caller's options.
        options.clear();
        Guest sharing = new Guest();
        GuestThread sys = new GuestThread("sys", job.system);
        sharing.threads = List.of(job.caller.reference, sys.reference);
        ObjectReference stalling = fake(ObjectReference.class, "stalling", (method, args) -> {
            if (method.equals("virtualMachine")) {
                return sharing.vm;
            } // if
            if (method.equals("invokeMethod")) {
                options.add((Integer) args[3]);
                sharing.at(GuestInvocation.STALL_LIMIT_MILLIS);
                await("sys resumed", () -> sys.resumes.get() == 1);
                return RESULT;
            } // if
            return null;
        });
        GuestInvocation.Scope shareScope = sharing.open(IGNORE, set -> false, job.pausable);
        try {
            GuestInvocation.Quiet batch = GuestInvocation.quiet(sharing.vm, job.caller.reference);
            try {
                GuestInvocation.invokeQuietly(stalling, job.caller.reference, getKey, List.of(), 0);
                GuestInvocation.invokeQuietly(receiver(sharing, options), job.caller.reference, getKey, List.of(), 0);
            } finally {
                batch.close();
            } // try
        } finally {
            shareScope.close();
        } // try
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED, 0);
        assertThat(sys.suspends.get()).isEqualTo(1);
    }

    /**
     * Paused requests are enabled again when the call fails, and when pausing one fails, the ones already paused are
     * enabled again; a guest that has disconnected needs none enabled.
     */
    @Test
    void pausedRequestsAreEnabledAgainWhenTheCallOrThePauseFails() throws Exception {
        Guest guest = new Guest();
        Job failing = new Job();
        failing.alive(guest);
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, failing.pausable)) {
            IllegalStateException thrown = new IllegalStateException("call");
            assertThatThrownBy(() -> scope.call(failing.caller.reference, true, true, false, () -> {
                throw thrown;
            })).isSameAs(thrown);
        } // try
        assertThat(failing.log).isEqualTo(RESUMED);
        IllegalStateException refused = new IllegalStateException("refused");
        Job partial = new Job("exit.disable", refused);
        partial.alive(guest);
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, partial.pausable)) {
            assertThatThrownBy(() -> quietly(scope, partial)).isSameAs(refused);
        } // try
        assertThat(partial.log).containsExactly("bp.disable", "bp.enable");
        Job late = new Job("bp.enable", new VMDisconnectedException());
        late.alive(guest);
        try (GuestInvocation.Scope scope = guest.open(IGNORE, set -> false, late.pausable)) {
            assertThat(quietly(scope, late)).as("the guest disconnected when the call ended").isEqualTo(PAUSED);
        } // try
        assertThat(late.log).isEqualTo(PAUSED);
    }

    /** A dedicated guest pauses every breakpoint, method-exit, and exception request, whatever thread could raise it. */
    @Test
    void aDedicatedGuestPausesAllItsRequests() {
        List<String> log = new ArrayList<>();
        BreakpointRequest bp = request(BreakpointRequest.class, "bp", true, log);
        MethodExitRequest exit = request(MethodExitRequest.class, "exit", true, log);
        ExceptionRequest exception = request(ExceptionRequest.class, "exception", true, log);
        EventRequestManager manager = fake(EventRequestManager.class, "manager", (name, arguments) -> switch (name) {
        case "breakpointRequests" -> List.of(bp);
        case "methodExitRequests" -> List.of(exit);
        case "exceptionRequests" -> List.of(exception);
        default -> throw new UnsupportedOperationException(name);
        });
        VirtualMachine vm = fake(VirtualMachine.class, "vm", (name, arguments) -> manager);
        Pausable dedicated = Pausable.dedicated(vm);
        assertThat(List.<EventRequest>copyOf(dedicated.requests().get())).containsExactly(bp, exit, exception);
        assertThat(dedicated.threads().test(new GuestThread("worker").reference)).isTrue();
        assertThat(Pausable.NONE.requests().get()).isEmpty();
        assertThat(Pausable.NONE.threads().test(new GuestThread("worker").reference)).isTrue();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Close

    @Test
    void closeReleasesSetsTheLoopNeverTook() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent raw = set(guest, "raw", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent gone = set(guest, "gone", EventRequest.SUSPEND_NONE, new VMDisconnectedException(), breakpoint(worker));
        GuestInvocation.Scope scope = guest.open(IGNORE);
        call(scope, main, () -> guest.deliver(held));
        guest.deliver(raw);
        guest.deliver(gone);
        Thread.currentThread().interrupt();
        scope.close();
        assertThat(Thread.interrupted()).as("close keeps the caller's interrupt").isTrue();
        assertThat(worker.resumes).as("the held thread").hasValue(1);
        assertThat(raw.resumes()).hasValue(1);
        assertThat(GuestInvocation.nextDeferred(guest.vm)).isNull();
    }

    @Test
    void closeWithoutACallHasNoHelperToEnd() {
        Guest guest = new Guest();
        GuestInvocation.open(guest.vm, IGNORE, set -> false, Pausable.NONE).close();
        assertThat(GuestInvocation.nextDeferred(guest.vm)).isNull();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Job class registration

    @Test
    void registeringAClassTwiceCreatesNoRequests() throws Exception {
        VirtualMachine vm = fake(VirtualMachine.class, "vm", (name, arguments) -> {
            throw new UnsupportedOperationException(name);
        });
        ReferenceType type = fake(ReferenceType.class, "Cell", (name, arguments) -> {
            throw new UnsupportedOperationException(name);
        });
        assertThat(JobClassRegistration.register(vm, type, List.of(), null, Set.of(type))).isEmpty();
    }
}
