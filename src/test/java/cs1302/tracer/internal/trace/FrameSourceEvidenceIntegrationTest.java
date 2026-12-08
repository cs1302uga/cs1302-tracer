package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceOutcome;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * End-to-end integration tests verifying that frame-local source evidence ({@code final} flags, reconstructed local
 * lambda bodies, and allocation-site reified types) matches JDI's binary declaring names and erased binary parameter
 * names across formats, inspection policies, dedicated/batch guests, and multithread capture.
 */
@Timeout(180)
class FrameSourceEvidenceIntegrationTest {

    private static final String SOURCE = """
            package p;
            import java.util.List;
            import java.util.function.IntUnaryOperator;

            class Pair<K, V> {
                K key;
                V value;
                Pair(K key, V value) {
                    this.key = key;
                    this.value = value;
                }
            }

            public class Main {
                static class Inner {
                    int work() {
                        final int nestedFinal = 7;
                        IntUnaryOperator nestedFn = x -> x + nestedFinal;
                        Pair<String, Integer> pair = new Pair<>("ok", nestedFn.applyAsInt(1));
                        return pair.value;
                    }
                }
                static int withList(List<String> items) {
                    final int listFinal = items.size();
                    IntUnaryOperator listFn = x -> x + listFinal;
                    return listFn.applyAsInt(2);
                }
                static int withNested(Inner in) {
                    final int nestedParamFinal = in.work();
                    IntUnaryOperator nestedParamFn = x -> x + nestedParamFinal;
                    return nestedParamFn.applyAsInt(3);
                }
                static int withNestedVarargs(Inner... ins) {
                    final int varargsFinal = ins.length;
                    IntUnaryOperator varargsFn = x -> x + varargsFinal;
                    return varargsFn.applyAsInt(4);
                }
                static <T> int withTypeVar(T val) {
                    final int tvFinal = val.toString().length();
                    IntUnaryOperator tvFn = x -> x + tvFinal;
                    return tvFn.applyAsInt(5);
                }
                static int run() {
                    final int outerFinal = 6;
                    IntUnaryOperator outerFn = x -> x + outerFinal;
                    int[] out = new int[1];
                    Runnable r = new Runnable() {
                        @Override
                        public void run() {
                            out[0] = outerFn.applyAsInt(1);
                        }
                    };
                    r.run();
                    return out[0];
                }
                public static void main(String[] args) {
                    Inner in = new Inner();
                    int total = withList(List.of("a", "b"))
                            + withNested(in)
                            + withNestedVarargs(in)
                            + withTypeVar("xyz")
                            + run();
                    System.out.println(total);
                }
            }
            """;

    private static final String EXPECTED_STDOUT = "35" + System.lineSeparator();

    @ParameterizedTest
    @EnumSource(InspectionPolicy.class)
    void capturesFrameSourceEvidenceAcrossFormatsAndPolicies(InspectionPolicy policy) {
        for (TraceFormat format : TraceFormat.values()) {
            TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true)
                    .inspection(policy).build());
            assertThat(outcome.complete()).as(outcome.json()).isTrue();
            assertThat(outcome.stdout()).isEqualTo(EXPECTED_STDOUT);
            JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
            assertEvidencePresent(trace, format);
        } // for
    } // capturesFrameSourceEvidenceAcrossFormatsAndPolicies

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void consecutiveBatchJobsKeepFrameSourceEvidenceScoped(TraceFormat format) throws Exception {
        String secondSource = """
                package p;
                import java.util.List;
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static int withList(List<String> items) {
                        final int secondFinal = items.size();
                        IntUnaryOperator secondFn = x -> x * secondFinal;
                        return secondFn.applyAsInt(5);
                    }
                    public static void main(String[] args) {
                        System.out.println(withList(List.of("a", "b", "c")));
                    }
                }
                """;
        String formatName = format == TraceFormat.MODERN ? "modern" : "pytutor";
        String batchInput = StaticScopeIntegrationTest.job("job1", SOURCE, formatName) + "\n"
                + StaticScopeIntegrationTest.job("job2", secondSource, formatName) + "\n";
        StringWriter output = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 100, 1, false)) {
            batch.processStream(new ByteArrayInputStream(batchInput.getBytes(StandardCharsets.UTF_8)), output);
        } // try
        List<JsonObject> results = output.toString().lines()
                .map(line -> JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("result")).toList();
        assertThat(results).hasSize(2);
        results.forEach(result -> assertThat(result.get("complete").getAsBoolean()).as(result.toString()).isTrue());

        assertEvidencePresent(results.get(0).getAsJsonObject("trace"), format);

        JsonObject secondTrace = results.get(1).getAsJsonObject("trace");
        assertThat(findLocalLambda(secondTrace, format, "withList", "secondFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x * secondFinal"));
        assertThat(isLocalFinal(secondTrace, format, "withList", "secondFinal")).isTrue();
    } // consecutiveBatchJobsKeepFrameSourceEvidenceScoped

    @Test
    void multithreadCapturePreservesFrameSourceEvidence() {
        String source = """
                package p;
                import java.util.List;
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static class Worker {
                        int compute(List<String> items) {
                            final int workerFinal = items.size();
                            IntUnaryOperator workerFn = x -> x + workerFinal;
                            return workerFn.applyAsInt(10);
                        }
                    }
                    public static void main(String[] args) throws Exception {
                        int[] out = new int[1];
                        Worker w = new Worker();
                        Thread t = new Thread(() -> out[0] = w.compute(List.of("a", "b")));
                        t.start();
                        t.join();
                        System.out.println(out[0]);
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).multithread(true)
                .build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("12" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        assertThat(isLocalFinal(trace, TraceFormat.MODERN, "compute", "workerFinal")).isTrue();
        assertThat(findLocalLambda(trace, TraceFormat.MODERN, "compute", "workerFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + workerFinal"));
    } // multithreadCapturePreservesFrameSourceEvidence

    private static void assertEvidencePresent(JsonObject trace, TraceFormat format) {
        assertThat(findLocalLambda(trace, format, "work", "nestedFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + nestedFinal"));
        assertThat(findLocalLambda(trace, format, "withList", "listFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + listFinal"));
        assertThat(findLocalLambda(trace, format, "withNested", "nestedParamFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + nestedParamFinal"));
        assertThat(findLocalLambda(trace, format, "withNestedVarargs", "varargsFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + varargsFinal"));
        assertThat(findLocalLambda(trace, format, "withTypeVar", "tvFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + tvFinal"));
        assertThat(findLocalLambda(trace, format, "run", "outerFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("x + outerFinal"));

        assertThat(findConstructorThisType(trace, format, "Pair"))
                .hasValue("p.Pair<java.lang.String, java.lang.Integer>");

        assertThat(isLocalFinal(trace, format, "work", "nestedFinal")).isTrue();
        assertThat(isLocalFinal(trace, format, "withList", "listFinal")).isTrue();
        assertThat(isLocalFinal(trace, format, "withNested", "nestedParamFinal")).isTrue();
        assertThat(isLocalFinal(trace, format, "withNestedVarargs", "varargsFinal")).isTrue();
        assertThat(isLocalFinal(trace, format, "withTypeVar", "tvFinal")).isTrue();
        assertThat(isLocalFinal(trace, format, "run", "outerFinal")).isTrue();
    } // assertEvidencePresent

    private static boolean isLocalFinal(JsonObject trace, TraceFormat format, String methodName, String varName) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        for (JsonElement stepEl : steps) {
            JsonObject step = stepEl.getAsJsonObject();
            if (format == TraceFormat.MODERN) {
                for (JsonObject frame : modernFrames(step)) {
                    if (!methodName.equals(frame.get("methodName").getAsString())) {
                        continue;
                    } // if
                    for (JsonElement varEl : frame.getAsJsonArray("locals")) {
                        JsonObject local = varEl.getAsJsonObject();
                        if (varName.equals(local.get("name").getAsString())
                                && local.has("final") && local.get("final").getAsBoolean()) {
                            return true;
                        } // if
                    } // for
                } // for
            } else {
                for (JsonElement frameEl : step.getAsJsonArray("stack_to_render")) {
                    JsonObject frame = frameEl.getAsJsonObject();
                    if (!pytutorFrameMatches(frame, methodName)) {
                        continue;
                    } // if
                    JsonObject attrs = frame.getAsJsonObject("locals_attrs");
                    if (attrs != null && attrs.has(varName)) {
                        JsonObject varAttr = attrs.getAsJsonObject(varName);
                        if (varAttr.has("final") && varAttr.get("final").getAsBoolean()) {
                            return true;
                        } // if
                    } // if
                } // for
            } // if
        } // for
        return false;
    } // isLocalFinal

    private static Optional<String> findLocalLambda(JsonObject trace, TraceFormat format, String methodName,
            String varName) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        for (JsonElement stepEl : steps) {
            JsonObject step = stepEl.getAsJsonObject();
            JsonObject heap = step.getAsJsonObject("heap");
            if (format == TraceFormat.MODERN) {
                for (JsonObject frame : modernFrames(step)) {
                    if (!methodName.equals(frame.get("methodName").getAsString())) {
                        continue;
                    } // if
                    for (JsonElement varEl : frame.getAsJsonArray("locals")) {
                        JsonObject local = varEl.getAsJsonObject();
                        if (!varName.equals(local.get("name").getAsString())) {
                            continue;
                        } // if
                        JsonElement val = local.get("value");
                        if (val != null && val.isJsonObject() && val.getAsJsonObject().has("ref")) {
                            JsonObject obj = heap.getAsJsonObject(val.getAsJsonObject().get("ref").getAsString());
                            if (obj != null && obj.has("sam") && !obj.get("sam").isJsonNull()) {
                                return Optional.of(obj.get("sam").getAsString());
                            } // if
                        } // if
                    } // for
                } // for
            } else {
                for (JsonElement frameEl : step.getAsJsonArray("stack_to_render")) {
                    JsonObject frame = frameEl.getAsJsonObject();
                    if (!pytutorFrameMatches(frame, methodName)) {
                        continue;
                    } // if
                    JsonObject locals = frame.getAsJsonObject("encoded_locals");
                    if (locals != null && locals.has(varName) && locals.get(varName).isJsonArray()) {
                        JsonArray ref = locals.getAsJsonArray(varName);
                        if (ref.size() >= 2 && "REF".equals(ref.get(0).getAsString())) {
                            JsonArray obj = heap.getAsJsonArray(ref.get(1).getAsString());
                            if (obj != null && obj.size() >= 2 && "JAVA_LAMBDA".equals(obj.get(0).getAsString())) {
                                return Optional.of(obj.get(1).getAsString());
                            } // if
                        } // if
                    } // if
                } // for
            } // if
        } // for
        return Optional.empty();
    } // findLocalLambda

    private static Optional<String> findConstructorThisType(JsonObject trace, TraceFormat format, String contains) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        for (JsonElement stepEl : steps) {
            JsonObject step = stepEl.getAsJsonObject();
            JsonObject heap = step.getAsJsonObject("heap");
            if (format == TraceFormat.MODERN) {
                for (JsonObject frame : modernFrames(step)) {
                    if (!"<init>".equals(frame.get("methodName").getAsString()) || !frame.has("this")
                            || frame.get("this").isJsonNull()) {
                        continue;
                    } // if
                    JsonObject thisRef = frame.getAsJsonObject("this");
                    JsonObject obj = heap.getAsJsonObject(thisRef.get("ref").getAsString());
                    if (obj != null && obj.has("type") && obj.get("type").getAsString().contains(contains)) {
                        return Optional.of(obj.get("type").getAsString());
                    } // if
                } // for
            } else {
                for (JsonElement frameEl : step.getAsJsonArray("stack_to_render")) {
                    JsonObject frame = frameEl.getAsJsonObject();
                    if (!pytutorFrameMatches(frame, "<init>")) {
                        continue;
                    } // if
                    JsonObject attrs = frame.getAsJsonObject("locals_attrs");
                    if (attrs != null && attrs.has("this")) {
                        String type = attrs.getAsJsonObject("this").get("type").getAsString();
                        if (type.contains(contains)) {
                            return Optional.of(type);
                        } // if
                    } // if
                } // for
            } // if
        } // for
        return Optional.empty();
    } // findConstructorThisType

    private static boolean pytutorFrameMatches(JsonObject frame, String methodName) {
        String funcName = frame.get("func_name").getAsString();
        return funcName.equals(methodName) || funcName.startsWith(methodName + ":");
    } // pytutorFrameMatches

    private static List<JsonObject> modernFrames(JsonObject step) {
        JsonElement threads = step.get("threads");
        if (threads != null && threads.isJsonArray()) {
            return threads.getAsJsonArray().asList().stream()
                    .flatMap(t -> t.getAsJsonObject().getAsJsonArray("callStack").asList().stream())
                    .map(JsonElement::getAsJsonObject).toList();
        } // if
        return step.getAsJsonArray("callStack").asList().stream().map(JsonElement::getAsJsonObject).toList();
    } // modernFrames

} // FrameSourceEvidenceIntegrationTest
