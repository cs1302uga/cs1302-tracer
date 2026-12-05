package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InvalidTypeException;
import com.sun.jdi.InvocationException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceSession;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link GuestInvocation} with fake JDI mirrors: events raised while a guest call runs are handled on
 * the calling thread, suspending sets are resumed so the call can return, and call failures keep their JDI types.
 */
@Timeout(30)
class GuestInvocationTest {

    /** Answers a mirror's methods from a function of the method name and arguments. */
    @FunctionalInterface
    private interface Answer {
        Object answer(String name, Object[] arguments) throws Throwable;
    }

    private static <T> T fake(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (self, method, arguments) -> switch (method.getName()) {
                case "toString" -> type.getSimpleName();
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> answer.answer(method.getName(), arguments);
                }));
    }

    /** A VM whose queue returns queued sets in order, then waits out each poll. */
    private static final class Guest {
        final Deque<EventSet> queue = new ArrayDeque<>();
        final VirtualMachine vm;

        Guest() {
            EventQueue events = fake(EventQueue.class, (name, arguments) -> {
                EventSet next;
                synchronized (queue) {
                    next = queue.poll();
                }
                if (next == null) {
                    Thread.sleep((Long) arguments[0]);
                }
                return next;
            });
            vm = fake(VirtualMachine.class, (name, arguments) -> name.equals("eventQueue") ? events : null);
        }

        void offer(EventSet set) {
            synchronized (queue) {
                queue.add(set);
            }
        }
    }

    private static EventSet set(int policy, Runnable resume, Event... events) {
        List<Event> list = List.of(events);
        return fake(EventSet.class, (name, arguments) -> switch (name) {
        case "iterator" -> list.iterator();
        case "suspendPolicy" -> policy;
        case "resume" -> {
            resume.run();
            yield null;
        }
        default -> throw new UnsupportedOperationException(name);
        });
    }

    private static ObjectReference receiver(VirtualMachine vm, Answer invoke) {
        return fake(ObjectReference.class, (name, arguments) -> switch (name) {
        case "virtualMachine" -> vm;
        case "invokeMethod" -> invoke.answer(name, arguments);
        default -> throw new UnsupportedOperationException(name);
        });
    }

    private static Value call(ObjectReference receiver) throws Exception {
        return GuestInvocation.invoke(receiver, null, null, List.of(), 0);
    }

    private static final Value RESULT = fake(Value.class, (name, arguments) -> null);

    @Test
    void callsWithoutAScopeRunOnTheCallingThread() throws Exception {
        Thread caller = Thread.currentThread();
        assertThat(call(receiver(null, (name, arguments) -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return RESULT;
        }))).isSameAs(RESULT);
    }

    @Test
    void callsForAnotherGuestRunOnTheCallingThread() throws Exception {
        Thread caller = Thread.currentThread();
        GuestInvocation.Scope scope = GuestInvocation.open(new Guest().vm, event -> {});
        try {
            assertThat(call(receiver(new Guest().vm, (name, arguments) -> {
                assertThat(Thread.currentThread()).isSameAs(caller);
                return RESULT;
            }))).isSameAs(RESULT);
        } finally {
            scope.close();
        }
    }

    /**
     * The call waits until the calling thread has admitted the prepared class and resumed the guest; a breakpoint
     * in a suspending set is resumed without being handed to the loop, and a non-suspending set is not resumed.
     */
    @Test
    void eventsRaisedDuringACallAreHandledAndResumedOnTheCallingThread() throws Exception {
        Guest guest = new Guest();
        CountDownLatch resumed = new CountDownLatch(2);
        AtomicInteger noneResumes = new AtomicInteger();
        ClassPrepareEvent prepared = fake(ClassPrepareEvent.class, (name, arguments) -> null);
        BreakpointEvent breakpoint = fake(BreakpointEvent.class, (name, arguments) -> null);
        EventRequest unwatched = fake(EventRequest.class, (name, arguments) -> null);
        ModificationWatchpointEvent store = fake(ModificationWatchpointEvent.class,
                (name, arguments) -> name.equals("request") ? unwatched : null);
        guest.offer(set(EventRequest.SUSPEND_NONE, noneResumes::incrementAndGet, store));
        guest.offer(set(EventRequest.SUSPEND_ALL, resumed::countDown, prepared));
        guest.offer(set(EventRequest.SUSPEND_EVENT_THREAD, resumed::countDown, breakpoint));
        List<Event> admitted = new ArrayList<>();
        List<Thread> handlers = new ArrayList<>();
        Thread caller = Thread.currentThread();
        List<Thread> callers = new ArrayList<>();
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {
            admitted.add(event);
            handlers.add(Thread.currentThread());
            // A guest call made while handling an event runs directly.
            try {
                assertThat(call(receiver(guest.vm, (name, arguments) -> RESULT))).isSameAs(RESULT);
            } catch (Exception unexpected) {
                throw new AssertionError(unexpected);
            }
        });
        try {
            ObjectReference receiver = receiver(guest.vm, (name, arguments) -> {
                callers.add(Thread.currentThread());
                assertThat(resumed.await(10, TimeUnit.SECONDS)).isTrue();
                return RESULT;
            });
            assertThat(call(receiver)).isSameAs(RESULT);
            // The scope reuses its helper thread.
            assertThat(call(receiver)).isSameAs(RESULT);
        } finally {
            scope.close();
        }
        assertThat(admitted).containsExactly(prepared);
        assertThat(handlers).containsExactly(caller);
        assertThat(callers).hasSize(2).doesNotContain(caller);
        assertThat(callers.get(0)).isSameAs(callers.get(1));
        assertThat(noneResumes).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(classes = { VMDeathEvent.class, VMDisconnectEvent.class })
    void aGuestThatDiesDuringACallIsNotResumedAndTheCallFails(Class<? extends Event> ending) {
        Guest guest = new Guest();
        CountDownLatch died = new CountDownLatch(1);
        AtomicInteger resumes = new AtomicInteger();
        EventSet death = set(EventRequest.SUSPEND_ALL, resumes::incrementAndGet, fake(ending, (name, arguments) -> null));
        guest.offer(fake(EventSet.class, (name, arguments) -> {
            if (name.equals("iterator")) {
                died.countDown();
            }
            return EventSet.class.getMethod(name).invoke(death);
        }));
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {});
        try {
            assertThatThrownBy(() -> call(receiver(guest.vm, (name, arguments) -> {
                assertThat(died.await(10, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(20);
                throw new VMDisconnectedException();
            }))).isInstanceOf(VMDisconnectedException.class);
        } finally {
            scope.close();
        }
        assertThat(resumes).hasValue(0);
    }

    @Test
    void callFailuresKeepTheirJdiTypes() {
        Guest guest = new Guest();
        ObjectReference thrown = fake(ObjectReference.class, (name, arguments) -> null);
        List<Throwable> failures = List.of(new InvalidTypeException(), new ClassNotLoadedException("C"),
                new IncompatibleThreadStateException(), new InvocationException(thrown), new IllegalStateException(),
                new AssertionError());
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {});
        try {
            for (Throwable failure : failures) {
                assertThatThrownBy(() -> call(receiver(guest.vm, (name, arguments) -> {
                    throw failure;
                }))).isSameAs(failure);
            }
            IOException unexpected = new IOException();
            assertThatThrownBy(() -> scope.invoke(() -> {
                throw unexpected;
            })).isInstanceOf(IllegalStateException.class).hasCause(unexpected);
        } finally {
            scope.close();
        }
    }

    @Test
    void aFailedAdmissionIsReportedAfterTheCallReturns() {
        for (Exception failure : List.of(new AbsentInformationException(), new IllegalArgumentException())) {
            Guest guest = new Guest();
            // Two admissions fail; the first failure is reported.
            CountDownLatch resumed = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                guest.offer(set(EventRequest.SUSPEND_ALL, resumed::countDown,
                        fake(ClassPrepareEvent.class, (name, arguments) -> null)));
            }
            List<Exception> failures = List.of(failure, new IllegalStateException("second"));
            AtomicInteger admissions = new AtomicInteger();
            GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {
                Exception next = failures.get(admissions.getAndIncrement());
                if (next instanceof AbsentInformationException absent) {
                    throw absent;
                }
                throw (RuntimeException) next;
            });
            try {
                var thrown = assertThatThrownBy(() -> call(receiver(guest.vm, (name, arguments) -> {
                    assertThat(resumed.await(10, TimeUnit.SECONDS)).isTrue();
                    return RESULT;
                })));
                if (failure instanceof RuntimeException) {
                    thrown.isSameAs(failure);
                } else {
                    thrown.isInstanceOf(IllegalStateException.class).hasCause(failure);
                }
            } finally {
                scope.close();
            }
        }
    }

    @Test
    void aStoppedSessionEndsTheWait() {
        Guest guest = new Guest();
        CountDownLatch release = new CountDownLatch(1);
        try (TraceSession session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, false)) {
            GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {});
            try {
                session.cancel();
                assertThatThrownBy(() -> call(receiver(guest.vm, (name, arguments) -> {
                    release.await();
                    return RESULT;
                }))).isInstanceOf(TraceSession.Stopped.class);
            } finally {
                release.countDown();
                scope.close();
            }
        }
    }

    @Test
    void anInterruptEndsTheWaitAndStaysSet() {
        Guest guest = new Guest();
        CountDownLatch release = new CountDownLatch(1);
        GuestInvocation.Scope scope = GuestInvocation.open(guest.vm, event -> {});
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> call(receiver(guest.vm, (name, arguments) -> {
                release.await();
                return RESULT;
            }))).isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            release.countDown();
            scope.close();
        }
    }

    @Test
    void closingAnInnerScopeRestoresTheOuterOne() throws Exception {
        Guest outer = new Guest();
        Thread caller = Thread.currentThread();
        GuestInvocation.Scope outerScope = GuestInvocation.open(outer.vm, event -> {});
        try {
            GuestInvocation.open(new Guest().vm, event -> {}).close();
            assertThat(call(receiver(outer.vm, (name, arguments) -> {
                assertThat(Thread.currentThread()).isNotSameAs(caller);
                return RESULT;
            }))).isSameAs(RESULT);
        } finally {
            outerScope.close();
        }
        assertThat(call(receiver(outer.vm, (name, arguments) -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return RESULT;
        }))).isSameAs(RESULT);
    }
}
