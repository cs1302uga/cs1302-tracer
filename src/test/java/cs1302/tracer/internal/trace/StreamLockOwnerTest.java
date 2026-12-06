package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InterfaceType;
import com.sun.jdi.Location;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests, with fake JDI mirrors, for the checks that let a capture skip flushing the standard streams:
 * {@link SnapshotCapture#usingStreams}, which finds another thread running an output stream or writer method or
 * owning such an object's monitor, and {@link SnapshotCapture#flushable}, which reads the internal lock that JDKs such
 * as Java 21 give an exact print stream along the chain of streams that a standard stream writes to, and refuses a
 * chain that ends at a JDK stream other than a file stream.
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

    /** An object of a type, whose fields hold values by name. */
    private static ObjectReference object(ClassType type, Map<String, Value> values) {
        return (ObjectReference) Proxy.newProxyInstance(ObjectReference.class.getClassLoader(),
                new Class<?>[] { ObjectReference.class }, (self, method, arguments) -> switch (method.getName()) {
                case "toString" -> type.name() + " object";
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                case "referenceType" -> type;
                case "getValue" -> values.get(arguments[0].toString().substring(arguments[0].toString()
                        .lastIndexOf('.') + 1));
                default -> throw new UnsupportedOperationException(type.name() + "." + method.getName());
                });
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
     * A subclass leaves the internal lock null, and a JDK without it, or a stream of another class, has no such field:
     * they lock monitors, which {@link SnapshotCapture#usingStreams} checks, so no internal owner is named.
     */
    @Test
    void aStreamWithoutAnInternalLockNamesNoOwner() {
        ClassType printStream = type(PRINT_STREAM, null, "lock");
        ClassType subclass = type("cs1302.tracer.internal.guest.GuestHarness$1", printStream);
        assertThat(SnapshotCapture.streamLockOwner(object(subclass, Map.of()))).isNull();
        assertThat(SnapshotCapture.streamLockOwner(object(type(PRINT_STREAM, null), Map.of()))).isNull();
        assertThat(SnapshotCapture.streamLockOwner(object(type("Other", null), Map.of()))).isNull();
    }

    @Test
    void anOwnerThatCannotBeReadIsNoOwner() {
        ObjectReference unreadable = (ObjectReference) Proxy.newProxyInstance(ObjectReference.class.getClassLoader(),
                new Class<?>[] { ObjectReference.class }, (self, method, arguments) -> {
                    throw new IllegalStateException("collected");
                });
        assertThat(SnapshotCapture.streamLockOwner(unreadable)).isNull();
    }

    // -------------------------------------------------------------------------------------------------------------
    // Chains of print streams

    private static final ClassType FILTER = type("java.io.FilterOutputStream", null, "out");

    /** A print stream that writes to another object through {@code FilterOutputStream.out}, with an internal lock. */
    private static ObjectReference wrapping(ThreadReference owner, Value inner) {
        ClassType ownable = type(OWNABLE, null, "exclusiveOwnerThread");
        Map<String, Value> ownerField = new HashMap<>();
        ownerField.put("exclusiveOwnerThread", owner);
        ObjectReference sync = object(type(REENTRANT_LOCK + "$NonfairSync", type(REENTRANT_LOCK + "$Sync", ownable)),
                ownerField);
        ObjectReference reentrant = object(type(REENTRANT_LOCK, null, "sync"), Map.of("sync", sync));
        ObjectReference internal = object(type(INTERNAL_LOCK, null, "lock"), Map.of("lock", reentrant));
        Map<String, Value> fields = new HashMap<>();
        fields.put("lock", internal);
        fields.put("out", inner);
        return object(type(PRINT_STREAM, FILTER, "lock"), fields);
    }

    /** A class that the program defines, through a class loader other than the boot loader. */
    private static ClassType programType(String name, ClassType superclass) {
        ClassLoaderReference loader = fake(ClassLoaderReference.class, "app loader", Map.of());
        return (ClassType) Proxy.newProxyInstance(ClassType.class.getClassLoader(), new Class<?>[] { ClassType.class },
                (self, method, arguments) -> switch (method.getName()) {
                case "toString", "name" -> name;
                case "equals" -> self == arguments[0];
                case "hashCode" -> System.identityHashCode(self);
                case "superclass" -> superclass;
                case "classLoader" -> loader;
                default -> null;
                });
    }

    /**
     * The flush of a stream that wraps another waits for the inner stream's lock as well as its own, so another
     * thread's hold on either refuses it, while the flushing thread's own hold does not. The walk ends at an object
     * that is not a filter stream, at a filter stream that writes to nothing, and at a stream that the chain reaches
     * again.
     */
    @Test
    void aLockAnywhereInTheStreamsChainIsSeen() {
        ThreadReference flusher = fake(ThreadReference.class, "flusher", Map.of());
        ObjectReference file = object(type("java.io.FileOutputStream", OUTPUT_STREAM), Map.of());
        assertThat(SnapshotCapture.flushable(wrapping(null, wrapping(PRINTER, file)), flusher)).isFalse();
        assertThat(SnapshotCapture.flushable(wrapping(PRINTER, null), flusher)).isFalse();
        assertThat(SnapshotCapture.flushable(wrapping(null, wrapping(flusher, file)), flusher))
                .as("held by the flushing thread").isTrue();
        assertThat(SnapshotCapture.flushable(wrapping(null, wrapping(null, file)), flusher)).isTrue();
        Map<String, Value> cycle = new HashMap<>();
        ObjectReference looping = object(programType("Looping", type(PRINT_STREAM, FILTER, "lock")), cycle);
        cycle.put("out", looping);
        assertThat(SnapshotCapture.flushable(looping, flusher)).as("a cycle").isTrue();
    }

    /**
     * A chain that ends at a JDK stream other than a file stream, such as a pipe whose reader may be the flushing
     * thread itself, or at a JDK filter stream that writes to nothing, is not flushed: its output cannot reach the
     * job's output. One that ends at a file stream, including the subclass that Java 25 gives the standard streams,
     * or at a program's own stream, is flushed.
     */
    @Test
    void onlyAChainEndingAtAFileOrAProgramsStreamIsFlushed() {
        ThreadReference flusher = fake(ThreadReference.class, "flusher", Map.of());
        ObjectReference pipe = object(type("java.io.PipedOutputStream", OUTPUT_STREAM), Map.of());
        ObjectReference bytes = object(type("java.io.ByteArrayOutputStream", OUTPUT_STREAM), Map.of());
        ObjectReference own = object(programType("Tee", OUTPUT_STREAM), Map.of());
        ClassType fileStream = type("java.io.FileOutputStream", OUTPUT_STREAM);
        ObjectReference file = object(fileStream, Map.of());
        ObjectReference standard = object(type("java.lang.System$Out", fileStream), Map.of());
        assertThat(SnapshotCapture.flushable(wrapping(null, wrapping(null, pipe)), flusher)).as("pipe").isFalse();
        assertThat(SnapshotCapture.flushable(wrapping(null, bytes), flusher)).as("bytes").isFalse();
        assertThat(SnapshotCapture.flushable(wrapping(null, null), flusher)).as("nothing").isFalse();
        assertThat(SnapshotCapture.flushable(wrapping(null, own), flusher)).as("own").isTrue();
        assertThat(SnapshotCapture.flushable(wrapping(null, file), flusher)).as("file").isTrue();
        assertThat(SnapshotCapture.flushable(wrapping(null, standard), flusher)).as("standard").isTrue();
    }

    /**
     * A capture flushes a standard stream unless another thread holds a lock in its chain or the chain ends away from
     * a file: such a flush is skipped without looking up its {@code flush} method, and a stream that a field does not
     * hold is not flushed.
     */
    @Test
    void aCaptureSkipsTheFlushOfALockedStream() throws Exception {
        ThreadReference flusher = fake(ThreadReference.class, "flusher", Map.of());
        java.lang.reflect.Method flush = SnapshotCapture.class.getDeclaredMethod("flushPrintStreamField",
                ReferenceType.class, String.class, ThreadReference.class);
        flush.setAccessible(true);
        ObjectReference pipe = object(type("java.io.PipedOutputStream", OUTPUT_STREAM), Map.of());
        for (Value held : new Value[] { wrapping(PRINTER, null), wrapping(null, pipe), null }) {
            List<String> asked = Collections.synchronizedList(new ArrayList<>());
            Field field = fake(Field.class, "out", Map.of());
            ReferenceType system = (ReferenceType) Proxy.newProxyInstance(ReferenceType.class.getClassLoader(),
                    new Class<?>[] { ReferenceType.class }, (self, method, arguments) -> {
                        asked.add(method.getName());
                        return switch (method.getName()) {
                        case "fieldByName" -> field;
                        case "getValue" -> held;
                        default -> null;
                        };
                    });
            flush.invoke(null, system, "out", flusher);
            assertThat(asked).as("held: " + held).containsExactly("fieldByName", "getValue");
        } // for
    }

    // -------------------------------------------------------------------------------------------------------------
    // Threads using streams

    private static final ClassType OBJECT = type("java.lang.Object", null);
    private static final ClassType OUTPUT_STREAM = type("java.io.OutputStream", OBJECT);
    private static final ClassType PRINT = type(PRINT_STREAM, type("java.io.FilterOutputStream", OUTPUT_STREAM));
    private static final ClassType PRINT_WRITER = type("java.io.PrintWriter", type("java.io.Writer", OBJECT));
    private static final ClassType MAIN = type("Main", OBJECT);

    /** A stack frame in a method that a type declares. */
    private static StackFrame frame(ReferenceType type) {
        Location location = fake(Location.class, type + " location", Map.of("declaringType", type));
        return fake(StackFrame.class, type + " frame", Map.of("location", location));
    }

    /** A thread whose stack is the given frames, or that fails to report them, and that owns no monitor. */
    private static ThreadReference thread(String label, Object frames) {
        return thread(label, frames, List.of());
    }

    /** A thread whose stack and owned monitors are given, or that fails to report them. */
    private static ThreadReference thread(String label, Object frames, Object monitors) {
        return fake(ThreadReference.class, label, Map.of("frames", frames, "ownedMonitors", monitors));
    }

    /**
     * A thread with a frame in a method of a subclass of {@code OutputStream} or {@code Writer} is using a stream,
     * wherever the frame is on its stack. Frames of other classes, of interfaces, and threads whose stack cannot be
     * read do not count.
     */
    @Test
    void aThreadRunningAStreamOrWriterMethodIsUsingAStream() {
        InterfaceType iface = fake(InterfaceType.class, "Iface", Map.of());
        ThreadReference idle = thread("idle", List.of(frame(MAIN), frame(MAIN), frame(iface)));
        assertThat(SnapshotCapture.usingStreams(List.of())).isFalse();
        assertThat(SnapshotCapture.usingStreams(List.of(idle, thread("running", new IncompatibleThreadStateException()),
                thread("ended", new ObjectCollectedException())))).isFalse();
        assertThat(SnapshotCapture.usingStreams(List.of(idle, thread("printer", List.of(frame(MAIN), frame(PRINT),
                frame(MAIN)))))).isTrue();
        assertThat(SnapshotCapture.usingStreams(List.of(thread("writer", List.of(frame(PRINT_WRITER)))))).isTrue();
        assertThat(SnapshotCapture.usingStreams(List.of(thread("stream", List.of(frame(OUTPUT_STREAM)))))).isTrue();
    }

    /**
     * A thread outside stream methods that owns a stream's or writer's monitor, as a thread in a {@code synchronized}
     * block on {@code System.out} does, virtual or not, is using a stream; one that owns only other monitors is not,
     * nor is one whose monitors cannot be read, because it is running, has ended, or the guest cannot report them.
     */
    @Test
    void aThreadOwningAStreamsMonitorIsUsingAStream() {
        List<StackFrame> outside = List.of(frame(MAIN));
        ObjectReference lock = object(OBJECT, Map.of());
        assertThat(SnapshotCapture.usingStreams(List.of(thread("synchronized", outside, List.of(lock,
                object(PRINT, Map.of())))))).isTrue();
        assertThat(SnapshotCapture.usingStreams(List.of(thread("writer", outside, List.of(object(PRINT_WRITER,
                Map.of()))))))
                .isTrue();
        assertThat(SnapshotCapture.usingStreams(List.of(thread("other", outside, List.of(lock)),
                thread("running", outside, new IncompatibleThreadStateException()),
                thread("unsupported", outside, new UnsupportedOperationException())))).isFalse();
    }

    /**
     * While another live thread runs a stream method or owns a stream's monitor, a capture flushes neither standard
     * stream, even when neither stream's internal lock names an owner, as for a stream that {@code System.out} wraps
     * or a virtual owner on Java 23 and later; otherwise it goes on to flush them. Every other thread counts, whatever
     * its group: a JVM system thread, such as the finalizer, can print while it runs a program's {@code finalize}.
     */
    @Test
    void aCaptureFlushesNeitherStreamWhileAnotherThreadUsesOne() throws Exception {
        for (String using : List.of("writing", "owning", "neither")) {
            List<String> asked = Collections.synchronizedList(new ArrayList<>());
            ReferenceType system = (ReferenceType) Proxy.newProxyInstance(ReferenceType.class.getClassLoader(),
                    new Class<?>[] { ReferenceType.class }, (self, method, arguments) -> {
                        asked.add(method.getName());
                        return method.getName().equals("toString") ? "System" : null;
                    });
            ThreadReference printer = fake(ThreadReference.class, "Finalizer", Map.of("frames",
                    using.equals("writing") ? List.of(frame(PRINT)) : List.of(frame(MAIN)), "ownedMonitors",
                    using.equals("owning") ? List.of(object(PRINT, Map.of())) : List.of()));
            ThreadReference capturing = fake(ThreadReference.class, "main", Map.of("isSuspended", true));
            VirtualMachine vm = fake(VirtualMachine.class, "vm", Map.of("classesByName", List.of(system),
                    "allThreads", List.of(capturing, printer)));
            java.lang.reflect.Method flush = SnapshotCapture.class.getDeclaredMethod("flushTargetStreams",
                    VirtualMachine.class, ThreadReference.class);
            flush.setAccessible(true);
            flush.invoke(null, vm, capturing);
            assertThat(asked).as(using).isEqualTo(using.equals("neither") ? List.of("fieldByName", "fieldByName")
                    : List.of());
        } // for
    }
}
