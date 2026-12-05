package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.*;

import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HarnessFrameFilterTest {
    private static final String HARNESS = "cs1302.tracer.internal.guest.GuestHarness";
    private final ClassLoaderReference harnessLoader = mirror(ClassLoaderReference.class, Map.of());
    private final ClassLoaderReference jobLoader = mirror(ClassLoaderReference.class, Map.of());

    /** A frame in the named method of a type with the given loader; a null loader means the bootstrap loader. */
    private static StackFrame frame(String type, String method, ClassLoaderReference loader) {
        var attributes = new HashMap<String, Object>(Map.of("name", type));
        attributes.put("classLoader", loader);
        var mirrorMethod = mirror(Method.class,
                Map.of("name", method, "declaringType", mirror(ReferenceType.class, attributes)));
        return mirror(StackFrame.class, Map.of("location", mirror(Location.class, Map.of("method", mirrorMethod))));
    }

    private static List<Boolean> flags(boolean[] hidden) {
        var result = new ArrayList<Boolean>();
        for (boolean flag : hidden)
            result.add(flag);
        return result;
    }

    @Test
    void harnessInitializationFramesAreMarkedBelowStaticInitializer() {
        var frames = List.of(frame("Main", "<clinit>", jobLoader), frame("java.lang.Class", "forName", null),
                frame("java.lang.Class", "forName", null), frame(HARNESS, "lambda$runJob$0", harnessLoader),
                frame(HARNESS + "$$Lambda/0x1", "run", harnessLoader), frame("java.lang.Thread", "run", null));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, true, true, false, false, false);
    }

    @Test
    void jdkFramesCalledBySubmittedCodeStayVisibleWhileHarnessInvocationFramesAreMarked() {
        var frames = List.of(frame("Other", "<clinit>", jobLoader), frame("java.lang.Class", "forName", null),
                frame("Main", "main", jobLoader), frame("java.lang.invoke.LambdaForm$DMH/0x2", "invokeStatic", null),
                frame("jdk.internal.reflect.DirectMethodHandleAccessor", "invoke", null),
                frame("java.lang.reflect.Method", "invoke", null), frame(HARNESS, "invokeMain", harnessLoader));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, false, false, true, true, true, false);
    }

    @Test
    void instanceMainConstructionFramesAreMarked() {
        var frames = List.of(frame("Main", "<init>", jobLoader),
                frame("java.lang.reflect.Constructor", "newInstance", null), frame(HARNESS, "invokeMain", harnessLoader));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, true, false);
    }

    @Test
    void exceptionReportingFramesAboveSubmittedOverridesStayVisible() {
        var frames = List.of(frame("Boom", "getMessage", jobLoader),
                frame("java.lang.Throwable", "getLocalizedMessage", null),
                frame("java.lang.Throwable", "toString", null), frame("java.lang.String", "valueOf", null),
                frame("java.io.PrintStream", "println", null), frame("java.lang.Throwable", "printStackTrace", null),
                frame(HARNESS, "reportStudentException", harnessLoader));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, false, false, false, false, false, false);
    }

    @ParameterizedTest
    @CsvSource({ "java.lang.Class, forName, true", "java.lang.Class, getMethod, false",
        "java.lang.reflect.Method, invoke, true", "java.lang.reflect.Method, getName, false",
        "java.lang.reflect.Constructor, newInstance, true", "java.lang.reflect.Constructor, getName, false",
        "java.lang.Throwable, printStackTrace, false" })
    void onlyStartupCallsFromTheHarnessMarkTheirRun(String owner, String method, boolean startup) {
        var frames = List.of(frame("Main", "run", jobLoader), frame(owner, method, null),
                frame(HARNESS, "runJob", harnessLoader));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, startup, false);
    }

    @Test
    void submittedClassNamedLikeHarnessDoesNotHideItsJdkCallees() {
        var frames = List.of(frame("Main", "<clinit>", jobLoader), frame("java.lang.Class", "forName", null),
                frame(HARNESS, "main", jobLoader));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, harnessLoader)))
                .containsExactly(false, false, false);
    }

    @Test
    void dedicatedGuestsWithoutHarnessLoaderMarkNothing() {
        var frames = List.of(frame("Main", "<clinit>", jobLoader), frame("java.lang.Class", "forName", null));
        assertThat(flags(SnapshotCapture.harnessCalledFrames(frames, null))).containsExactly(false, false);
        assertThat(SnapshotCapture.harnessCalledFrames(List.of(), harnessLoader)).isEmpty();
    }
}
