package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SnapshotCapture#streamLockOwner} with fake JDI mirrors: an exact print stream's internal lock
 * on JDKs that give it one, such as Java 21, and the monitor of a subclass or of a stream on JDKs without that lock.
 */
class StreamLockOwnerTest {

    private static final String PRINT_STREAM = "java.io.PrintStream";
    private static final String INTERNAL_LOCK = "jdk.internal.misc.InternalLock";
    private static final String REENTRANT_LOCK = "java.util.concurrent.locks.ReentrantLock";
    private static final String OWNABLE = "java.util.concurrent.locks.AbstractOwnableSynchronizer";

    private static final ThreadReference PRINTER = fake(ThreadReference.class, "printer", Map.of());

    private static <T> T fake(Class<T> type, String label, Map<String, Object> answers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (self, method, arguments) -> {
                    Object answer = switch (method.getName()) {
                    case "toString" -> label;
                    case "equals" -> self == arguments[0];
                    case "hashCode" -> System.identityHashCode(self);
                    default -> {
                        if (!answers.containsKey(method.getName())) {
                            throw new UnsupportedOperationException(label + "." + method.getName());
                        } // if
                        yield answers.get(method.getName());
                    } // default
                    };
                    if (answer instanceof Throwable failure) {
                        throw failure;
                    } // if
                    return answer;
                }));
    }

    /** A class that declares the named fields and extends a superclass, or none. */
    private static ClassType type(String name, ClassType superclass, String... fields) {
        Map<String, Object> answers = new HashMap<>();
        answers.put("name", name);
        answers.put("superclass", superclass);
        Map<String, Field> declared = new HashMap<>();
        for (String field : fields) {
            declared.put(field, fake(Field.class, name + "." + field, Map.of()));
        } // for
        return (ClassType) Proxy.newProxyInstance(ClassType.class.getClassLoader(), new Class<?>[] { ClassType.class },
                (self, method, arguments) -> switch (method.getName()) {
                case "toString" -> name;
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                case "fieldByName" -> declared.get((String) arguments[0]);
                default -> answers.get(method.getName());
                });
    }

    /** An object of a type, whose fields hold values by name, and whose monitor has an owner or a failure. */
    private static ObjectReference object(ClassType type, Map<String, Value> values, Object monitorOwner,
            boolean monitorInfo) {
        VirtualMachine vm = fake(VirtualMachine.class, "vm", Map.of("canGetMonitorInfo", monitorInfo));
        Map<String, Object> answers = new HashMap<>();
        answers.put("referenceType", type);
        answers.put("virtualMachine", vm);
        answers.put("owningThread", monitorOwner);
        return (ObjectReference) Proxy.newProxyInstance(ObjectReference.class.getClassLoader(),
                new Class<?>[] { ObjectReference.class }, (self, method, arguments) -> {
                    Object answer = switch (method.getName()) {
                    case "toString" -> type.name() + " object";
                    case "equals" -> self == arguments[0];
                    case "hashCode" -> System.identityHashCode(self);
                    case "getValue" -> values.get(arguments[0].toString().substring(arguments[0].toString()
                            .lastIndexOf('.') + 1));
                    default -> answers.get(method.getName());
                    };
                    if (answer instanceof Throwable failure) {
                        throw failure;
                    } // if
                    return answer;
                });
    }

    private static ObjectReference object(ClassType type, Map<String, Value> values) {
        return object(type, values, null, true);
    }

    /** An exact print stream whose internal lock is held by an owner, or by no thread. */
    private static ObjectReference lockedStream(ThreadReference owner) {
        ClassType ownable = type(OWNABLE, null, "exclusiveOwnerThread");
        Map<String, Value> ownerField = new HashMap<>();
        ownerField.put("exclusiveOwnerThread", owner);
        ObjectReference sync = object(type(REENTRANT_LOCK + "$NonfairSync", type(REENTRANT_LOCK + "$Sync", ownable)),
                ownerField);
        ObjectReference reentrant = object(type(REENTRANT_LOCK, null, "sync"), Map.of("sync", sync));
        ObjectReference internal = object(type(INTERNAL_LOCK, null, "lock"), Map.of("lock", reentrant));
        return object(type(PRINT_STREAM, null, "lock"), Map.of("lock", internal));
    }

    @Test
    void anExactStreamsInternalLockNamesItsOwner() {
        assertThat(SnapshotCapture.streamLockOwner(lockedStream(PRINTER))).isSameAs(PRINTER);
        assertThat(SnapshotCapture.streamLockOwner(lockedStream(null))).as("unlocked").isNull();
    }

    /** A lock whose layout differs from the expected one names no owner, as when a field is missing. */
    @Test
    void anInternalLockOfAnotherLayoutNamesNoOwner() {
        ObjectReference internal = object(type(INTERNAL_LOCK, null), Map.of());
        assertThat(SnapshotCapture.streamLockOwner(object(type(PRINT_STREAM, null, "lock"), Map.of("lock",
                internal)))).isNull();
    }

    /**
     * A subclass leaves the internal lock null, and a JDK without it has no such field: both lock the stream's
     * monitor, whose owner is read when the guest can report monitors.
     */
    @Test
    void aStreamWithoutAnInternalLockNamesItsMonitorsOwner() {
        ClassType printStream = type(PRINT_STREAM, null, "lock");
        ClassType subclass = type("cs1302.tracer.internal.guest.GuestHarness$1", printStream);
        assertThat(SnapshotCapture.streamLockOwner(object(subclass, Map.of(), PRINTER, true))).isSameAs(PRINTER);
        ClassType withoutLock = type(PRINT_STREAM, null);
        assertThat(SnapshotCapture.streamLockOwner(object(withoutLock, Map.of(), PRINTER, true))).isSameAs(PRINTER);
        assertThat(SnapshotCapture.streamLockOwner(object(withoutLock, Map.of(), PRINTER, false)))
                .as("monitors unavailable").isNull();
        ClassType other = type("Other", null);
        assertThat(SnapshotCapture.streamLockOwner(object(other, Map.of(), null, true))).as("unowned").isNull();
    }

    @Test
    void anOwnerThatCannotBeReadIsNoOwner() {
        ClassType withoutLock = type(PRINT_STREAM, null);
        assertThat(SnapshotCapture.streamLockOwner(object(withoutLock, Map.of(),
                new IncompatibleThreadStateException(), true))).isNull();
        assertThat(SnapshotCapture.streamLockOwner(object(withoutLock, Map.of(), new IllegalStateException(), true)))
                .isNull();
    }
}
