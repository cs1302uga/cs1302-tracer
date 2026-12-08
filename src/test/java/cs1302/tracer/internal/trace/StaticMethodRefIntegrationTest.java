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
import cs1302.tracer.api.TypeStyle;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * End-to-end integration tests for reconstructing static-field method-reference initializers as pass-through SAM
 * lambdas across formats, inspection policies, type styles, dedicated/batch guests, breakpoints, and multithread
 * capture.
 */
@Timeout(180)
class StaticMethodRefIntegrationTest {

    private static final String SOURCE = readSource();

    private static final String EXPECTED_STDOUT = "-3 4 -1 0 3" + System.lineSeparator();

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/StaticMethodRef.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    } // readSource

    private static String absLambda() {
        return "λint applyAsInt(int arg0) {\n    return Math.abs(arg0);\n}";
    } // absLambda

    private static String cmpLambda(TypeStyle style) {
        String integer = style == TypeStyle.SIMPLE ? "Integer" : "java.lang.Integer";
        return "λint compare(" + integer + " arg0, " + integer + " arg1) {\n    return arg0.compareTo(arg1);\n}";
    } // cmpLambda

    private static String listLambda(TypeStyle style) {
        String list = style == TypeStyle.SIMPLE ? "ArrayList<String>" : "java.util.ArrayList<java.lang.String>";
        return "λ" + list + " get() {\n    return new ArrayList<>();\n}";
    } // listLambda

    private static String arrLambda() {
        return "λint[] apply(int arg0) {\n    return new int[arg0];\n}";
    } // arrLambda

    private static String lenLambda() {
        return "λint getAsInt() {\n    return STR.length();\n}";
    } // lenLambda

    private static String outLambda(TypeStyle style) {
        String string = style == TypeStyle.SIMPLE ? "String" : "java.lang.String";
        return "λvoid accept(" + string + " arg0) {\n    System.out.println(arg0);\n}";
    } // outLambda

    private static List<String> statics(String str, String abs, TypeStyle style) {
        return List.of("StaticMethodRef.STR=" + str, "StaticMethodRef.ABS=" + abs,
                "StaticMethodRef.CMP=" + cmpLambda(style), "StaticMethodRef.LIST=" + listLambda(style),
                "StaticMethodRef.ARR=" + arrLambda(), "StaticMethodRef.LEN=" + lenLambda(),
                "StaticMethodRef.OUT=" + outLambda(style));
    } // statics

    private static List<List<String>> states(JsonObject trace, TraceFormat format) {
        List<List<String>> states = new ArrayList<>();
        for (List<String> step : StaticScopeIntegrationTest.allRecords(trace, format)) {
            if (!step.isEmpty() && (states.isEmpty() || !states.getLast().equals(step))) {
                states.add(step);
            } // if
        } // for
        return states;
    } // states

    @ParameterizedTest
    @EnumSource(InspectionPolicy.class)
    void reconstructsAllStaticMethodReferenceFormsAndTracksIdentity(InspectionPolicy policy) {
        for (TraceFormat format : TraceFormat.values()) {
            TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true)
                    .inspection(policy).build());
            assertThat(outcome.complete()).as(outcome.json()).isTrue();
            assertThat(outcome.stdout()).isEqualTo(EXPECTED_STDOUT);
            JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
            String neg = format == TraceFormat.MODERN ? "object" : "INSTANCE";
            String str = format == TraceFormat.MODERN ? "string" : "INSTANCE";
            List<List<String>> expected = List.of(
                    statics(str, absLambda(), TypeStyle.FQN),
                    statics(str, neg, TypeStyle.FQN),
                    statics(str, "null", TypeStyle.FQN),
                    statics(str, absLambda(), TypeStyle.FQN));
            List<List<String>> postInit = states(trace, format).stream()
                    .filter(step -> !step.contains("StaticMethodRef.OUT=null"))
                    .toList();
            assertThat(postInit).as("%s %s", format, policy).isEqualTo(expected);
        } // for
    } // reconstructsAllStaticMethodReferenceFormsAndTracksIdentity

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void simpleTypeStyleFormatsMethodReferenceSignatures(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).typeStyle(TypeStyle.SIMPLE)
                .build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo(EXPECTED_STDOUT);
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        List<String> finalStatics = StaticScopeIntegrationTest.records(steps.get(steps.size() - 1), format);
        String str = format == TraceFormat.MODERN ? "string" : "INSTANCE";
        assertThat(finalStatics).isEqualTo(statics(str, absLambda(), TypeStyle.SIMPLE));
    } // simpleTypeStyleFormatsMethodReferenceSignatures

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void selectedBreakpointsUseRecordedMethodReferenceIdentity(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format)
                .breakpoints(List.of("21", "24")).accumulate(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        String neg = format == TraceFormat.MODERN ? "object" : "INSTANCE";
        String str = format == TraceFormat.MODERN ? "string" : "INSTANCE";
        assertThat(recordsAtLine(steps, format, 21)).isEqualTo(statics(str, neg, TypeStyle.FQN));
        assertThat(recordsAtLine(steps, format, 24)).isEqualTo(statics(str, absLambda(), TypeStyle.FQN));
    } // selectedBreakpointsUseRecordedMethodReferenceIdentity

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void reassignedMethodReferenceKeepsOrdinaryHiddenObjectLabel(TraceFormat format) {
        String source = """
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static IntUnaryOperator F = Math::abs;
                    public static void main(String[] args) {
                        F = Math::negateExact;
                        System.out.println(F.applyAsInt(5));
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("-5" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        String lastLabel = label(steps.get(steps.size() - 1).getAsJsonObject(), "Main.F", format);
        assertThat(lastLabel).startsWith("Main$$Lambda");
    } // reassignedMethodReferenceKeepsOrdinaryHiddenObjectLabel

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void consecutiveBatchJobsKeepMethodReferenceIdentitiesIsolated(TraceFormat format) throws Exception {
        String secondSource = """
                import java.util.function.IntUnaryOperator;
                public class StaticMethodRef {
                    static IntUnaryOperator ABS = Math::negateExact;
                    public static void main(String[] args) {
                        System.out.println(ABS.applyAsInt(4));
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

        JsonArray steps1 = StaticScopeIntegrationTest.steps(results.get(0).getAsJsonObject("trace"), format);
        assertThat(label(steps1.get(steps1.size() - 1).getAsJsonObject(), "StaticMethodRef.ABS", format))
                .isEqualTo(absLambda());

        JsonArray steps2 = StaticScopeIntegrationTest.steps(results.get(1).getAsJsonObject("trace"), format);
        assertThat(label(steps2.get(steps2.size() - 1).getAsJsonObject(), "StaticMethodRef.ABS", format))
                .isEqualTo("λint applyAsInt(int arg0) {\n    return Math.negateExact(arg0);\n}");
    } // consecutiveBatchJobsKeepMethodReferenceIdentitiesIsolated

    @Test
    void multithreadCaptureReconstructsStaticMethodReferences() {
        String source = """
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static IntUnaryOperator ABS = Math::abs;
                    public static void main(String[] args) throws Exception {
                        int[] out = new int[1];
                        Thread t = new Thread(() -> out[0] = ABS.applyAsInt(-7));
                        t.start();
                        t.join();
                        System.out.println(out[0]);
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).multithread(true)
                .build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("7" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, TraceFormat.MODERN);
        assertThat(label(steps.get(steps.size() - 1).getAsJsonObject(), "Main.ABS", TraceFormat.MODERN))
                .isEqualTo(absLambda());
    } // multithreadCaptureReconstructsStaticMethodReferences

    @Test
    void nestedRecordAndMultiDimArrayConstructorsWorkEndToEnd() {
        String source = """
                import java.util.function.BiFunction;
                import java.util.function.Function;
                import java.util.function.IntFunction;
                import java.util.function.Supplier;
                public class Main {
                    static class Box<T> {
                        final T value;
                        Box(T value) { this.value = value; }
                    }
                    record Pair(int a, int b) {}
                    static Function<String, Box<String>> MK_BOX = Box::new;
                    static BiFunction<Integer, Integer, Pair> MK_PAIR = Pair::new;
                    static IntFunction<int[]> MK_ARR = int[]::new;
                    static IntFunction<int[][]> MK_GRID = int[][]::new;
                    static Supplier<StringBuilder> MK_SB = StringBuilder::new;
                    public static void main(String[] args) {
                        Box<String> box = MK_BOX.apply("ok");
                        Pair pair = MK_PAIR.apply(4, 2);
                        int[] arr = MK_ARR.apply(2);
                        int[][] grid = MK_GRID.apply(3);
                        StringBuilder sb = MK_SB.get();
                        sb.append(box.value).append(':').append(pair.a() + pair.b()).append(':')
                                .append(arr.length).append(':').append(grid.length);
                        System.out.println(sb.toString());
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("ok:6:2:3" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, TraceFormat.MODERN);
        JsonObject last = steps.get(steps.size() - 1).getAsJsonObject();
        assertThat(label(last, "Main.MK_BOX", TraceFormat.MODERN))
                .isEqualTo("λMain.Box<java.lang.String> apply(java.lang.String arg0) {\n    return new Box<>(arg0);\n}");
        assertThat(label(last, "Main.MK_PAIR", TraceFormat.MODERN))
                .isEqualTo("λMain.Pair apply(java.lang.Integer arg0, java.lang.Integer arg1) {\n"
                        + "    return new Pair(arg0, arg1);\n}");
        assertThat(label(last, "Main.MK_ARR", TraceFormat.MODERN))
                .isEqualTo("λint[] apply(int arg0) {\n    return new int[arg0];\n}");
        assertThat(label(last, "Main.MK_GRID", TraceFormat.MODERN))
                .isEqualTo("λint[][] apply(int arg0) {\n    return new int[arg0][];\n}");
        assertThat(label(last, "Main.MK_SB", TraceFormat.MODERN))
                .isEqualTo("λjava.lang.StringBuilder get() {\n    return new StringBuilder();\n}");
    } // nestedRecordAndMultiDimArrayConstructorsWorkEndToEnd

    private static List<String> recordsAtLine(JsonArray steps, TraceFormat format, int line) {
        for (JsonElement step : steps) {
            if (step.getAsJsonObject().get("line").getAsInt() == line) {
                return StaticScopeIntegrationTest.records(step, format);
            } // if
        } // for
        throw new AssertionError("no step at line " + line);
    } // recordsAtLine

    private static String label(JsonObject step, String name, TraceFormat format) {
        JsonObject heap = step.getAsJsonObject("heap");
        if (format == TraceFormat.MODERN) {
            for (JsonElement variable : step.getAsJsonArray("statics")) {
                JsonObject field = variable.getAsJsonObject();
                if (field.get("name").getAsString().equals(name)) {
                    JsonElement value = field.get("value");
                    if (value == null || value.isJsonNull()) {
                        return "null";
                    } // if
                    JsonObject object = heap.getAsJsonObject(value.getAsJsonObject().get("ref").getAsString());
                    JsonElement sam = object.get("sam");
                    return sam != null && !sam.isJsonNull() ? "λ" + sam.getAsString()
                            : object.get("type").getAsString();
                } // if
            } // for
            throw new AssertionError(name);
        } // if
        JsonElement value = step.getAsJsonObject("globals").get(name);
        if (!value.isJsonArray()) {
            return "null";
        } // if
        JsonArray reference = value.getAsJsonArray();
        JsonArray object = heap.getAsJsonArray(reference.get(1).getAsString());
        return object.get(0).getAsString().equals("JAVA_LAMBDA") ? "λ" + object.get(1).getAsString()
                : object.get(1).getAsString();
    } // label

} // StaticMethodRefIntegrationTest
