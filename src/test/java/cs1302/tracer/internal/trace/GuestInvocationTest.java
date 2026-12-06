package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ThreadStartEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceSession;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link GuestInvocation} with fake JDI mirrors. Each fake records the suspensions and resumptions the
 * scope makes, so the tests check the event policy, the suspend-count balance of held sets, and the helper's
 * lifecycle without a guest. Real-guest behavior is covered by the integration tests of the event loops.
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
        private final EventSet gone = fake(EventSet.class, "gone", (name, arguments) -> null);
        final CountDownLatch goneSeen = new CountDownLatch(1);

        Guest() {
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

    /** A guest thread that counts its suspensions and resumptions. */
    private static final class GuestThread {
        final AtomicInteger suspends = new AtomicInteger();
        final AtomicInteger resumes = new AtomicInteger();
        final ThreadReference reference;

        GuestThread(String name) {
            reference = fake(ThreadReference.class, name, (method, arguments) -> switch (method) {
            case "suspend" -> {
                suspends.incrementAndGet();
                yield null;
            }
            case "resume" -> {
                resumes.incrementAndGet();
                yield null;
            }
            case "name" -> name;
            default -> throw new UnsupportedOperationException(method);
            });
        }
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

    private static ClassPrepareEvent prepare(GuestThread thread) {
        return fake(ClassPrepareEvent.class, "prepare", (name, arguments) -> name.equals("thread") ? thread.reference
                : null);
    }

    private static ThreadStartEvent threadStart() {
        return fake(ThreadStartEvent.class, "thread start", (name, arguments) -> null);
    }

    private static final Value RESULT = fake(Value.class, "result", (name, arguments) -> null);

    private static final GuestInvocation.ClassPrepareHandler IGNORE = event -> { };

    /** A call that runs work on the event-loop thread, then returns {@link #RESULT}. */
    private static Value call(GuestInvocation.Scope scope, GuestThread thread, Work work) throws Exception {
        return scope.call(thread.reference, true, () -> {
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
        GuestInvocation.Scope scope = GuestInvocation.open(other.vm, IGNORE);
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
            { "java.lang.Double", "doubleValue", "()D" }, { "java.lang.Enum", "hashCode", "()I" } }) {
            assertThat(GuestInvocation.isPlatformAccessor(method(accessor[0], accessor[1], accessor[2])))
                    .as(String.join(".", accessor)).isTrue();
        } // for
        assertThat(GuestInvocation.isPlatformAccessor(method("java.lang.Integer", "hashCode", "()I"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("java.lang.Integer", "longValue", "()J"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("Color", "hashCode", "()I"))).isFalse();
        assertThat(GuestInvocation.isPlatformAccessor(method("java.util.Map", "size", "()I"))).isFalse();
    }

    @Test
    void platformAccessorsRunSingleThreadedAndOtherCallsKeepTheirOptions() throws Exception {
        Guest guest = new Guest();
        List<Integer> options = new ArrayList<>();
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE);
        try {
            GuestInvocation.invoke(receiver(guest, options), null, method("java.lang.Enum", "hashCode", "()I"),
                    List.of(), 0);
            GuestInvocation.invoke(receiver(guest, options), null, method("Box", "entrySet", "()Ljava/util/Set;"),
                    List.of(), 0);
        } finally {
            scope.close();
        } // try
        assertThat(options).containsExactly(ObjectReference.INVOKE_SINGLE_THREADED, 0);
    }

    @Test
    void closingAScopeRestoresTheScopeItWasOpenedIn() throws Exception {
        Guest outer = new Guest();
        Guest inner = new Guest();
        List<Integer> options = new ArrayList<>();
        Method intValue = method("java.lang.Integer", "intValue", "()I");
        GuestInvocation.Scope first = GuestInvocation.open(outer.vm, IGNORE);
        GuestInvocation.open(inner.vm, IGNORE).close();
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, admitted::add)) {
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, admitted::add)) {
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE)) {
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE)) {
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

    @Test
    void aTerminalSetReplacesEveryEarlierDeferredSet() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent bp = set(guest, "bp", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent death = set(guest, "death", EventRequest.SUSPEND_ALL, fake(VMDeathEvent.class, "death",
                (name, arguments) -> null));
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE)) {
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, admitted::add)) {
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
        Guest late = new Guest();
        late.late = true;
        try (GuestInvocation.Scope scope = GuestInvocation.open(late.vm, IGNORE)) {
            assertThat(call(scope, new GuestThread("main"), late::disconnect)).isSameAs(RESULT);
            assertThat(call(scope, new GuestThread("main"), () -> { })).isSameAs(RESULT);
            assertThat(drainDeferred(late.vm)).isEmpty();
        } // try
        // The helper waits for the next set during the call and sees the disconnection there.
        Guest waiting = new Guest();
        try (GuestInvocation.Scope scope = GuestInvocation.open(waiting.vm, IGNORE)) {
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
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, failing)) {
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
    // Sets raised between calls, and the hold limit

    /**
     * Sets that arrive after a call, before the loop settles, stay deferred with their own suspension; the next call
     * holds the suspending ones that have a thread. That call then outlasts the hold limit: the held class-prepare set
     * is admitted, the other held set is dropped, a later suspending set is resumed and dropped, and sets that were
     * never held stay deferred for the loop. The two dropped sets are reported to the loop's trace session.
     */
    @Test
    void heldThreadsAreReleasedWhenACallOutlastsTheHoldLimit() throws Exception {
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
                GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, admitted::add)) {
            call(scope, main, () -> { });
            for (Sent sent : List.of(bp, cpe, quiet, quietStart)) {
                guest.deliver(sent);
            } // for
            call(scope, main, () -> {
                assertThat(worker.suspends).as("held when the call began").hasValue(2);
                Thread.sleep(GuestInvocation.HOLD_LIMIT_MILLIS + 300);
                guest.deliver(later);
            });
            assertThat(admitted).hasSize(1);
            assertThat(worker.resumes).as("released").hasValue(2);
            assertThat(bp.resumes()).hasValue(1);
            assertThat(cpe.resumes()).hasValue(1);
            assertThat(later.resumes()).hasValue(1);
            scope.settle();
            assertThat(guest.suspends).as("nothing left to restore").hasValue(0);
            assertThat(drainDeferred(guest.vm)).containsExactly(quiet.set(), quietStart.set());
            call(scope, main, () -> { });
            assertThat(session.result("modern", null, null).diagnostics())
                    .filteredOn(message -> message.contains("released without capture"))
                    .singleElement().asString().startsWith("2 debugger event set(s)");
        } // try
    }

    /**
     * The invoking thread's own sets keep arriving after the hold limit has passed, so the helper never finds the
     * queue idle; it checks the limit after each set it handles, so the held thread is still released.
     */
    @Test
    void theCallsOwnSetsCannotPostponeTheRelease() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent held = set(guest, "held", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE)) {
            call(scope, main, () -> {
                guest.deliver(held);
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GuestInvocation.HOLD_LIMIT_MILLIS + 300);
                while (System.nanoTime() < end) {
                    guest.deliver(set(guest, "own", EventRequest.SUSPEND_ALL, breakpoint(main)));
                } // while
                assertThat(worker.resumes).as("released while the call's own sets kept arriving").hasValue(1);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
    }

    @Test
    void aSecondHeldSetKeepsTheFirstSetsReleaseTime() throws Exception {
        Guest guest = new Guest();
        GuestThread main = new GuestThread("main");
        GuestThread worker = new GuestThread("worker");
        Sent first = set(guest, "first", EventRequest.SUSPEND_ALL, breakpoint(worker));
        Sent second = set(guest, "second", EventRequest.SUSPEND_ALL, breakpoint(worker));
        try (GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE)) {
            call(scope, main, () -> {
                guest.deliver(first);
                Thread.sleep(GuestInvocation.HOLD_LIMIT_MILLIS / 2);
                guest.deliver(second);
                Thread.sleep(GuestInvocation.HOLD_LIMIT_MILLIS / 2 + 200);
                assertThat(worker.resumes).as("both released at the first set's limit").hasValue(2);
            });
            assertThat(drainDeferred(guest.vm)).isEmpty();
        } // try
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
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, IGNORE);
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
        GuestInvocation.open(guest.vm, IGNORE).close();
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
