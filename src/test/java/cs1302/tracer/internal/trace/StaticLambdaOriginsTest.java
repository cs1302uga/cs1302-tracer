package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.sun.jdi.Field;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ModificationWatchpointRequest;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for recording and matching the object a static lambda initializer stored. */
class StaticLambdaOriginsTest {

    /** {@code F}'s declarator spans lines 2-3 and {@code G}'s is on line 4; a static block precedes them on line 1. */
    private static final SourceAnalysis ANALYSIS = SourceAnalysis.from(List.of(new JavaParser(
            new ParserConfiguration().setLanguageLevel(LanguageLevel.JAVA_21)
                    .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver())))
            .parse("""
                    class Main { static { }
                        static java.util.function.IntUnaryOperator F =
                            x -> x + 1;
                        static java.util.function.IntUnaryOperator G = x -> x + 2;
                    }
                    """).getResult().orElseThrow()));

    /** A JDI object whose listed methods answer from {@code values} and whose other methods fail. */
    private static <T> T strict(Class<T> type, Map<String, Object> values) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (self, method, arguments) -> {
                    if (method.getName().equals("equals")) {
                        return self == arguments[0];
                    } // if
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(self);
                    } // if
                    if (!values.containsKey(method.getName())) {
                        throw new AssertionError("unexpected call: " + method.getName());
                    } // if
                    return values.get(method.getName());
                }));
    }

    /** A guest VM whose request manager creates stateful watchpoint requests. */
    private static final class Guest {
        final List<ModificationWatchpointRequest> requests = new ArrayList<>();
        final VirtualMachine vm;

        Guest(boolean canWatch) {
            EventRequestManager manager = (EventRequestManager) Proxy.newProxyInstance(
                    EventRequestManager.class.getClassLoader(), new Class<?>[] { EventRequestManager.class },
                    (self, method, arguments) -> switch (method.getName()) {
                    case "createModificationWatchpointRequest" -> {
                        ModificationWatchpointRequest request = request((Field) arguments[0]);
                        requests.add(request);
                        yield request;
                    }
                    case "modificationWatchpointRequests" -> List.copyOf(requests);
                    default -> throw new AssertionError(method.getName());
                    });
            vm = strict(VirtualMachine.class, Map.of("canWatchFieldModification", canWatch,
                    "eventRequestManager", manager));
        }

        Field field(ReferenceType type) {
            return strict(Field.class, Map.of("virtualMachine", vm, "declaringType", type));
        }
    }

    /**
     * A stateful watchpoint request. Disabling a disabled request fails, as JDI fails for a deleted one, so a test
     * detects an event handled after its request was disabled or deleted.
     */
    private static ModificationWatchpointRequest request(Field field) {
        Map<Object, Object> properties = new HashMap<>();
        boolean[] enabled = { false };
        int[] policy = { EventRequest.SUSPEND_ALL };
        return (ModificationWatchpointRequest) Proxy.newProxyInstance(
                ModificationWatchpointRequest.class.getClassLoader(),
                new Class<?>[] { ModificationWatchpointRequest.class }, (self, method, arguments) -> {
                    switch (method.getName()) {
                    case "putProperty" -> {
                        properties.put(arguments[0], arguments[1]);
                        return null;
                    }
                    case "getProperty" -> {
                        return properties.get(arguments[0]);
                    }
                    case "enable" -> {
                        enabled[0] = true;
                        return null;
                    }
                    case "disable" -> {
                        if (!enabled[0]) {
                            throw new com.sun.jdi.request.InvalidRequestStateException("deleted");
                        } // if
                        enabled[0] = false;
                        return null;
                    }
                    case "setSuspendPolicy" -> {
                        policy[0] = (Integer) arguments[0];
                        return null;
                    }
                    case "suspendPolicy" -> {
                        return policy[0];
                    }
                    case "isEnabled" -> {
                        return enabled[0];
                    }
                    case "field" -> {
                        return field;
                    }
                    case "equals" -> {
                        return self == arguments[0];
                    }
                    case "hashCode" -> {
                        return System.identityHashCode(self);
                    }
                    default -> throw new AssertionError(method.getName());
                    }
                });
    }

    private static ModificationWatchpointEvent store(EventRequest request, Field field, Location location,
            ObjectReference value) {
        return strict(ModificationWatchpointEvent.class,
                Map.of("request", request, "field", field, "location", location, "valueToBe", value));
    }

    private static Location location(ReferenceType type, boolean staticInitializer, int line) {
        return mirror(Location.class, Map.of("declaringType", type, "lineNumber", line, "method",
                mirror(Method.class, Map.of("isStaticInitializer", staticInitializer))));
    }

    @Test
    void typesWithoutReconstructedInitializersAreNotWatched() {
        ReferenceType other = strict(ReferenceType.class, Map.of("name", "Other"));
        VirtualMachine untouched = strict(VirtualMachine.class, Map.of());
        assertThat(StaticLambdaOrigins.watch(untouched, other, ANALYSIS)).isEmpty();
        assertThat(StaticLambdaOrigins.watch(untouched, other, SourceAnalysis.empty())).isEmpty();
    }

    @Test
    void withoutFieldWatchpointsNothingIsWatchedOrMatched() {
        Guest guest = new Guest(false);
        ReferenceType main = strict(ReferenceType.class, Map.of("name", "Main"));
        assertThat(StaticLambdaOrigins.watch(guest.vm, main, ANALYSIS)).isEmpty();
        assertThat(guest.requests).isEmpty();
        assertThat(StaticLambdaOrigins.holdsInitializer(guest.field(main), mirror(ObjectReference.class, Map.of())))
                .isFalse();
    }

    @Test
    void eachExistingInitializedFieldGetsAnEnabledRequest() {
        Guest guest = new Guest(true);
        Field f = guest.field(strict(ReferenceType.class, Map.of()));
        Map<String, Object> answers = new HashMap<>();
        answers.put("name", "Main");
        answers.put("fieldByName", null);
        ReferenceType missing = strict(ReferenceType.class, answers);
        assertThat(StaticLambdaOrigins.watch(guest.vm, missing, ANALYSIS)).as("fields absent from the class").isEmpty();

        ReferenceType main = (ReferenceType) Proxy.newProxyInstance(ReferenceType.class.getClassLoader(),
                new Class<?>[] { ReferenceType.class }, (self, method, arguments) -> switch (method.getName()) {
                case "name" -> "Main";
                case "fieldByName" -> arguments[0].equals("F") ? f : null;
                default -> throw new AssertionError(method.getName());
                });
        List<EventRequest> requests = StaticLambdaOrigins.watch(guest.vm, main, ANALYSIS);
        assertThat(requests).containsExactlyElementsOf(guest.requests).hasSize(1);
        assertThat(requests.getFirst().isEnabled()).isTrue();
        assertThat(requests.getFirst().suspendPolicy()).as("a store must never stop a guest call")
                .isEqualTo(EventRequest.SUSPEND_NONE);
        assertThat(((ModificationWatchpointRequest) requests.getFirst()).field()).isSameAs(f);
    }

    @Test
    void onlyTheInitializersOwnStoreIsRecorded() {
        Guest guest = new Guest(true);
        Field[] fields = new Field[2];
        ReferenceType main = (ReferenceType) Proxy.newProxyInstance(ReferenceType.class.getClassLoader(),
                new Class<?>[] { ReferenceType.class }, (self, method, arguments) -> switch (method.getName()) {
                case "name" -> "Main";
                case "fieldByName" -> arguments[0].equals("F") ? fields[0] : fields[1];
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> throw new AssertionError(method.getName());
                });
        fields[0] = guest.field(main);
        fields[1] = guest.field(main);
        Field f = fields[0];
        List<EventRequest> requests = StaticLambdaOrigins.watch(guest.vm, main, ANALYSIS);
        assertThat(requests).hasSize(2);
        EventRequest watch = requests.stream().filter(r -> ((ModificationWatchpointRequest) r).field() == f)
                .findFirst().orElseThrow();
        ReferenceType helper = strict(ReferenceType.class, Map.of());
        ObjectReference before = mirror(ObjectReference.class, Map.of());
        ObjectReference initializer = mirror(ObjectReference.class, Map.of());
        ObjectReference later = mirror(ObjectReference.class, Map.of());

        StaticLambdaOrigins.record(store(mirror(ModificationWatchpointRequest.class, Map.of()), f,
                location(main, true, 3), later));
        StaticLambdaOrigins.record(store(watch, f, location(main, false, 3), later));
        StaticLambdaOrigins.record(store(watch, f, location(helper, true, 3), later));
        StaticLambdaOrigins.record(store(watch, f, location(main, true, 1), before));
        StaticLambdaOrigins.record(store(watch, f, location(main, true, 4), later));
        assertThat(watch.isEnabled()).as("other stores leave the request waiting").isTrue();
        assertThat(StaticLambdaOrigins.holdsInitializer(f, before)).isFalse();
        assertThat(StaticLambdaOrigins.holdsInitializer(f, later)).isFalse();

        StaticLambdaOrigins.record(store(watch, f, location(main, true, 3), initializer));
        assertThat(watch.isEnabled()).as("the initializer's store ends the watch").isFalse();
        assertThat(StaticLambdaOrigins.holdsInitializer(f, initializer)).isTrue();
        assertThat(StaticLambdaOrigins.holdsInitializer(f, later)).isFalse();
        assertThat(StaticLambdaOrigins.holdsInitializer(fields[1], initializer))
                .as("another field's request has its own origin").isFalse();
        assertThat(StaticLambdaOrigins.holdsInitializer(guest.field(main), initializer))
                .as("an unwatched field").isFalse();

        // Without suspension, another store can be queued before the request is disabled; it changes nothing, and
        // the disabled (possibly deleted) request is not disabled again.
        StaticLambdaOrigins.record(store(watch, f, location(main, true, 3), later));
        assertThat(StaticLambdaOrigins.holdsInitializer(f, initializer)).isTrue();
        assertThat(StaticLambdaOrigins.holdsInitializer(f, later)).isFalse();
    }
}
