package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import com.sun.jdi.Field;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodExitRequest;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class InputObservationTest {
    @Test
    void unavailableInitialInputIdentityIsResolvedOnLaterReads() {
        var input = mirror(ObjectReference.class, Map.of());
        var metadata = new java.util.HashMap<String, Object>();
        var vm = mirror(VirtualMachine.class, metadata);
        var observation = new InputObservation("x");
        observation.start(vm);
        var system = mirror(ReferenceType.class,
                Map.of("fieldByName", mirror(Field.class, Map.of()), "getValue", input));
        metadata.put("classesByName", List.of(system));
        var method = mirror(Method.class, Map.of("name", "read", "declaringType",
                mirror(ReferenceType.class, Map.of("name", "java.io.InputStream")), "argumentTypeNames", List.of()));
        var event = mirror(MethodExitEvent.class, Map.of("method", method, "virtualMachine", vm,
                "thread", mirror(ThreadReference.class, Map.of("frames",
                        List.of(mirror(StackFrame.class, Map.of("thisObject", input))))),
                "returnValue", mirror(IntegerValue.class, Map.of("value", 120))));
        observation.record(event);
        assertThat(observation.consumed()).isEqualTo("x");
        assertThat(observation.offset()).isEqualTo(1);
    }

    @Test
    void rawReadsAdvanceOnlyCompleteUtf8CharactersAndJobsStartFresh() {
        var input = mirror(ObjectReference.class, Map.of());
        var system = mirror(ReferenceType.class,
                Map.of("fieldByName", mirror(Field.class, Map.of()), "getValue", input));
        var vm = mirror(VirtualMachine.class, Map.of("classesByName", List.of(system)));
        var method = mirror(Method.class, Map.of("name", "read", "declaringType",
                mirror(ReferenceType.class, Map.of("name", "java.io.InputStream")), "argumentTypeNames", List.of()));
        var frame = mirror(StackFrame.class, Map.of("thisObject", input));
        var event = mirror(MethodExitEvent.class, Map.of("method", method, "virtualMachine", vm,
                "thread", mirror(ThreadReference.class, Map.of("frames", List.of(frame))),
                "returnValue", mirror(IntegerValue.class, Map.of("value", 195))));
        var observation = new InputObservation("éx");
        observation.start(vm);
        observation.record(event);
        assertThat(observation.consumed()).isEmpty();
        observation.record(event);
        assertThat(observation.consumed()).isEqualTo("é");
        assertThat(observation.offset()).isEqualTo(1);
        var nextJob = new InputObservation("éx");
        nextJob.start(vm);
        assertThat(nextJob.consumed()).isEmpty();
        assertThat(nextJob.offset()).isZero();
    }

    private record RecordedRequest(MethodExitRequest proxy, List<String> classFilters,
            List<ObjectReference> instanceFilters, AtomicBoolean enabled, AtomicInteger disableCalls) {}

    private static RecordedRequest recordedRequest(boolean throwOnDisable) {
        var classFilters = new ArrayList<String>();
        var instanceFilters = new ArrayList<ObjectReference>();
        var enabled = new AtomicBoolean();
        var disableCalls = new AtomicInteger();
        var proxy = (MethodExitRequest) Proxy.newProxyInstance(MethodExitRequest.class.getClassLoader(),
                new Class<?>[] { MethodExitRequest.class }, (self, method, args) -> switch (method.getName()) {
                case "addClassFilter" -> {
                    classFilters.add((String) args[0]);
                    yield null;
                }
                case "addInstanceFilter" -> {
                    instanceFilters.add((ObjectReference) args[0]);
                    yield null;
                }
                case "enable" -> {
                    enabled.set(true);
                    yield null;
                }
                case "disable" -> {
                    disableCalls.incrementAndGet();
                    enabled.set(false);
                    if (throwOnDisable) {
                        throw new VMDisconnectedException();
                    }
                    yield null;
                }
                case "isEnabled" -> enabled.get();
                default -> null;
                });
        return new RecordedRequest(proxy, classFilters, instanceFilters, enabled, disableCalls);
    }

    @Test
    void emptyStdinSkipsRequestsAndSystemInputLookup() {
        var calls = new AtomicInteger();
        var vm = (VirtualMachine) Proxy.newProxyInstance(VirtualMachine.class.getClassLoader(),
                new Class<?>[] { VirtualMachine.class }, (self, method, args) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("Unexpected VM call: " + method.getName());
                });
        for (String stdin : new String[] { "", null }) {
            var observation = new InputObservation(stdin);
            var registered = new ArrayList<EventRequest>();
            observation.registerRequests(vm, registered);
            observation.start(vm);
            observation.ensureStreamRequests(vm);
            assertThat(registered).isEmpty();
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void nonEmptyStdinFiltersStreamsToSystemInAndDisablesOnExhaustion() {
        var input = mirror(ObjectReference.class, Map.of());
        var system = mirror(ReferenceType.class,
                Map.of("fieldByName", mirror(Field.class, Map.of()), "getValue", input));
        var created = new ArrayList<RecordedRequest>();
        var manager = (EventRequestManager) Proxy.newProxyInstance(EventRequestManager.class.getClassLoader(),
                new Class<?>[] { EventRequestManager.class }, (self, method, args) -> {
                    if (method.getName().equals("createMethodExitRequest")) {
                        // First request throws on disable to verify cleanup continues for all others.
                        var rec = recordedRequest(created.isEmpty());
                        created.add(rec);
                        return rec.proxy();
                    }
                    return null;
                });
        var metadata = new java.util.HashMap<String, Object>();
        metadata.put("eventRequestManager", manager);
        var vm = mirror(VirtualMachine.class, metadata);

        // Dedicated-guest path: System.in is null at registerRequests, then available at class prepare.
        var dedicated = new InputObservation("x");
        var dedicatedList = new ArrayList<EventRequest>();
        dedicated.registerRequests(vm, dedicatedList);
        assertThat(dedicatedList).hasSize(3);
        assertThat(created).extracting(r -> r.classFilters().getFirst())
                .containsExactly("java.util.Scanner", "java.io.BufferedReader", "java.lang.IO");
        assertThat(created).allSatisfy(r -> assertThat(r.instanceFilters()).isEmpty());
        dedicated.ensureStreamRequests(vm);
        assertThat(dedicatedList).hasSize(3);

        metadata.put("classesByName", List.of(system));
        dedicated.ensureStreamRequests(vm);
        assertThat(dedicatedList).hasSize(5);
        assertThat(created.subList(3, 5)).extracting(r -> r.classFilters().getFirst())
                .containsExactly("java.io.InputStream", "java.io.BufferedInputStream");
        assertThat(created.subList(3, 5)).allSatisfy(r -> assertThat(r.instanceFilters()).containsExactly(input));

        // Second ensureStreamRequests is a no-op once stream requests are installed.
        dedicated.ensureStreamRequests(vm);
        assertThat(dedicatedList).hasSize(5);

        // Exhausting stdin disables all active requests even when one disable() throws.
        var readMethod = mirror(Method.class, Map.of("name", "read", "declaringType",
                mirror(ReferenceType.class, Map.of("name", "java.io.BufferedInputStream")),
                "argumentTypeNames", List.of()));
        var readEvent = mirror(MethodExitEvent.class, Map.of("method", readMethod, "virtualMachine", vm,
                "thread", mirror(ThreadReference.class, Map.of("frames",
                        List.of(mirror(StackFrame.class, Map.of("thisObject", input))))),
                "returnValue", mirror(IntegerValue.class, Map.of("value", 120))));
        dedicated.record(readEvent);
        assertThat(dedicated.consumed()).isEqualTo("x");
        assertThat(created).allSatisfy(r -> {
            assertThat(r.enabled()).isFalse();
            assertThat(r.disableCalls()).hasValue(1);
        });
        dedicated.ensureStreamRequests(vm);
        assertThat(dedicatedList).hasSize(5);

        // Reusable-guest path: System.in is already initialized when registerRequests runs.
        created.clear();
        var reusable = new InputObservation("hi");
        var reusableList = new ArrayList<EventRequest>();
        reusable.registerRequests(vm, reusableList);
        assertThat(reusableList).hasSize(5);
        assertThat(created.subList(3, 5)).allSatisfy(r -> assertThat(r.instanceFilters()).containsExactly(input));
    }
}
