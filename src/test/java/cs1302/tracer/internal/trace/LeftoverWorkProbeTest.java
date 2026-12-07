package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.assertThat;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link LeftoverWorkProbe} and the session reading it feeds.
 */
class LeftoverWorkProbeTest {

    private static Field finalizerField(boolean isStatic, String typeName) {
        return mirror(Field.class, Map.of("isStatic", isStatic, "typeName", typeName));
    } // finalizerField

    private static ReferenceType finalizerType(Field field, List<Method> methods, Object unfinalized) {
        var values = new java.util.HashMap<String, Object>();
        values.put("fieldByName", field);
        values.put("methodsByName", methods);
        values.put("getValue", unfinalized);
        return mirror(ReferenceType.class, values);
    } // finalizerType

    private static ReferenceType goodType(Object unfinalized) {
        return finalizerType(finalizerField(true, LeftoverWorkProbe.FINALIZER_CLASS),
                List.of(mirror(Method.class, Map.of())), unfinalized);
    } // goodType

    private static VirtualMachine vm(List<ReferenceType> types, AtomicReference<List<ThreadReference>> threads) {
        return (VirtualMachine) Proxy.newProxyInstance(VirtualMachine.class.getClassLoader(),
                new Class<?>[] { VirtualMachine.class }, (self, method, args) -> switch (method.getName()) {
                    case "classesByName" -> types;
                    case "allThreads" -> threads.get();
                    case "equals" -> self == args[0];
                    case "hashCode" -> System.identityHashCode(self);
                    default -> null;
                });
    } // vm

    private static ThreadReference thread(List<StackFrame> frames) {
        return mirror(ThreadReference.class, Map.of("frames", frames));
    } // thread

    private static StackFrame frame(ReferenceType declaringType) {
        return mirror(StackFrame.class,
                Map.of("location", mirror(Location.class, Map.of("declaringType", declaringType))));
    } // frame

    @Test
    @DisplayName("an unverified probe and every missing JDK structure report UNKNOWN")
    void unverifiedAndMissingStructuresReportUnknown() {
        assertThat(LeftoverWorkProbe.UNVERIFIED.inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var noType = mirror(VirtualMachine.class, Map.of("classesByName", List.of()));
        assertThat(LeftoverWorkProbe.baseline(noType).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var noField = mirror(VirtualMachine.class, Map.of("classesByName",
                List.of(mirror(ReferenceType.class, Map.of()))));
        assertThat(LeftoverWorkProbe.baseline(noField).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var nonStatic = mirror(VirtualMachine.class, Map.of("classesByName", List.of(finalizerType(
                finalizerField(false, LeftoverWorkProbe.FINALIZER_CLASS),
                List.of(mirror(Method.class, Map.of())), null))));
        assertThat(LeftoverWorkProbe.baseline(nonStatic).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var wrongType = mirror(VirtualMachine.class, Map.of("classesByName", List.of(finalizerType(
                finalizerField(true, "java.lang.Object"), List.of(mirror(Method.class, Map.of())), null))));
        assertThat(LeftoverWorkProbe.baseline(wrongType).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var noMethod = mirror(VirtualMachine.class, Map.of("classesByName", List.of(finalizerType(
                finalizerField(true, LeftoverWorkProbe.FINALIZER_CLASS), List.of(), null))));
        assertThat(LeftoverWorkProbe.baseline(noMethod).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var broken = mirror(VirtualMachine.class, Map.of("classesByName", new IllegalStateException("gone")));
        assertThat(LeftoverWorkProbe.baseline(broken).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
    } // unverifiedAndMissingStructuresReportUnknown

    @Test
    @DisplayName("a guest with no new thread, nothing unfinalized, and no finalizer frame reports NONE")
    void cleanGuestReportsNone() {
        var baselineThread = thread(List.of(frame(mirror(ReferenceType.class, Map.of()))));
        var threads = new AtomicReference<List<ThreadReference>>(List.of(baselineThread));
        var probe = LeftoverWorkProbe.baseline(vm(List.of(goodType(null)), threads));
        assertThat(probe.inspect()).isEqualTo(LeftoverWork.NONE);
    } // cleanGuestReportsNone

    @Test
    @DisplayName("a live thread that was not in the baseline reports LIVE_THREAD")
    void newLiveThreadReportsLiveThread() {
        var baselineThread = thread(List.of());
        var threads = new AtomicReference<List<ThreadReference>>(List.of(baselineThread));
        var probe = LeftoverWorkProbe.baseline(vm(List.of(goodType(null)), threads));
        threads.set(List.of(baselineThread, thread(List.of())));
        assertThat(probe.inspect()).isEqualTo(LeftoverWork.LIVE_THREAD);
    } // newLiveThreadReportsLiveThread

    @Test
    @DisplayName("a non-null unfinalized head reports UNFINALIZED")
    void unfinalizedHeadReportsUnfinalized() {
        var threads = new AtomicReference<List<ThreadReference>>(List.of(thread(List.of())));
        var probe = LeftoverWorkProbe.baseline(
                vm(List.of(goodType(mirror(ObjectReference.class, Map.of()))), threads));
        assertThat(probe.inspect()).isEqualTo(LeftoverWork.UNFINALIZED);
    } // unfinalizedHeadReportsUnfinalized

    @Test
    @DisplayName("a Finalizer frame on a baseline thread reports FINALIZING")
    void finalizerFrameReportsFinalizing() {
        var type = goodType(null);
        var other = frame(mirror(ReferenceType.class, Map.of()));
        var threads = new AtomicReference<List<ThreadReference>>(List.of(thread(List.of(other, frame(type)))));
        var probe = LeftoverWorkProbe.baseline(vm(List.of(type), threads));
        assertThat(probe.inspect()).isEqualTo(LeftoverWork.FINALIZING);
    } // finalizerFrameReportsFinalizing

    @Test
    @DisplayName("a read that fails during inspection reports UNKNOWN")
    void failedInspectionReportsUnknown() {
        var calls = new AtomicInteger();
        var baselineThread = thread(List.of());
        var flaky = (VirtualMachine) Proxy.newProxyInstance(VirtualMachine.class.getClassLoader(),
                new Class<?>[] { VirtualMachine.class }, (self, method, args) -> switch (method.getName()) {
                    case "classesByName" -> List.of(goodType(null));
                    case "allThreads" -> {
                        if (calls.incrementAndGet() > 1) {
                            throw new IllegalStateException("gone");
                        } // if
                        yield List.of(baselineThread);
                    }
                    case "equals" -> self == args[0];
                    case "hashCode" -> System.identityHashCode(self);
                    default -> null;
                });
        assertThat(LeftoverWorkProbe.baseline(flaky).inspect()).isEqualTo(LeftoverWork.UNKNOWN);
        var stuckThreads = new AtomicReference<List<ThreadReference>>(List.of(
                mirror(ThreadReference.class, Map.of("frames", new IncompatibleThreadStateException("stuck")))));
        var unreadableFrames = LeftoverWorkProbe.baseline(vm(List.of(goodType(null)), stuckThreads));
        assertThat(unreadableFrames.inspect()).isEqualTo(LeftoverWork.UNKNOWN);
    } // failedInspectionReportsUnknown

    @Test
    @DisplayName("a session reports leftover work only after a non-NONE reading")
    void sessionReportsLeftoverWorkFromItsReading() throws Exception {
        var harnessType = mirror(ClassType.class, Map.of("fieldByName", mirror(Field.class, Map.of())));
        var vm = mirror(VirtualMachine.class, Map.of());
        var session = new PersistentGuestSession(vm, new StreamDrainer(InputStream.nullInputStream()),
                new StreamDrainer(InputStream.nullInputStream()), harnessType, null, null);
        assertThat(session.leftoverWork()).isEqualTo(LeftoverWork.NONE);
        assertThat(session.hasLeftoverWork()).isFalse();
        var reading = PersistentGuestSession.class.getDeclaredField("leftoverWork");
        reading.setAccessible(true);
        reading.set(session, LeftoverWork.LIVE_THREAD);
        assertThat(session.leftoverWork()).isEqualTo(LeftoverWork.LIVE_THREAD);
        assertThat(session.hasLeftoverWork()).isTrue();
    } // sessionReportsLeftoverWorkFromItsReading

} // LeftoverWorkProbeTest
