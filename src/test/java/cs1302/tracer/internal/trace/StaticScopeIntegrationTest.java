package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceOutcome;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Real-guest tests for static-field scope: each captured static field is listed once, under the submitted class that
 * declares it, in every capture path and serializer. The source covers a hiding field, a private supertype field,
 * hidden static lambdas, same-named interface constants, and submitted subclasses of JDK classes.
 */
@Timeout(180)
class StaticScopeIntegrationTest {

    /** Shared with the committed {@code static_scope_*} fixtures. */
    private static final String SOURCE = readSource();

    private static final String BASE_LAMBDA = "int applyAsInt(int x) {\n    return x + 100;\n}";

    private static final String CHILD_LAMBDA = "int applyAsInt(int x) {\n    return x * 2;\n}";

    /** Final statics in both formats; lambda references are replaced by their reconstructed source body. */
    private static final List<String> EXPECTED = List.of("Base.X=1", "Base.P=1", "Base.F=λ" + BASE_LAMBDA,
            "Both.S=3", "Child.X=2", "Child.P=2", "Child.F=λ" + CHILD_LAMBDA, "I1.K=1", "I2.K=2", "MyEx.OWN=4",
            "Worker.OWN=5");

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/StaticScope.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    }

    static JsonArray steps(JsonObject trace, TraceFormat format) {
        return trace.getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace");
    }

    /** Describes a static value without opaque heap identities. */
    static String describe(JsonElement value, JsonObject heap, TraceFormat format) {
        if (value == null || value.isJsonNull()) {
            return "null";
        } // if
        if (format == TraceFormat.MODERN && value.isJsonObject()) {
            JsonObject object = heap.getAsJsonObject(value.getAsJsonObject().get("ref").getAsString());
            // Envelopes keep null optional properties that ordinary CLI JSON omits.
            JsonElement sam = object.get("sam");
            return sam != null && !sam.isJsonNull() ? "λ" + sam.getAsString() : object.get("kind").getAsString();
        } // if
        if (format == TraceFormat.PYTUTOR && value.isJsonArray()) {
            JsonArray object = heap.getAsJsonArray(value.getAsJsonArray().get(1).getAsString());
            return object.get(0).getAsString().equals("JAVA_LAMBDA") ? "λ" + object.get(1).getAsString()
                    : object.get(0).getAsString();
        } // if
        return value.getAsString();
    }

    /** Returns one step's statics as {@code name=value} records, after checking that the names are unique. */
    static List<String> records(JsonElement step, TraceFormat format) {
        JsonObject object = step.getAsJsonObject();
        List<String> names = StaticOrderIntegrationTest.staticNames(step, format);
        List<String> records = new ArrayList<>();
        JsonObject heap = object.getAsJsonObject("heap");
        if (format == TraceFormat.MODERN) {
            for (JsonElement variable : object.getAsJsonArray("statics")) {
                JsonObject field = variable.getAsJsonObject();
                records.add(field.get("name").getAsString() + "=" + describe(field.get("value"), heap, format));
            } // for
        } else {
            JsonObject globals = object.getAsJsonObject("globals");
            names.forEach(name -> records.add(name + "=" + describe(globals.get(name), heap, format)));
        } // if
        return records;
    }

    static List<List<String>> allRecords(JsonObject trace, TraceFormat format) {
        List<List<String>> records = new ArrayList<>();
        steps(trace, format).forEach(step -> records.add(records(step, format)));
        assertThat(records).isNotEmpty();
        return records;
    }

    static List<String> lastRecords(JsonObject trace, TraceFormat format) {
        return allRecords(trace, format).getLast();
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void everyStaticIsListedOnceUnderItsDeclaringClass(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true).build());
        assertThat(outcome.traceJson()).as(outcome.json()).isNotNull();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        List<String> finalNames = EXPECTED.stream().map(item -> item.substring(0, item.indexOf('='))).toList();
        List<List<String>> steps = allRecords(trace, format);
        for (List<String> step : steps) {
            List<String> names = step.stream().map(item -> item.substring(0, item.indexOf('='))).toList();
            assertThat(names).as("each step lists the final names in order")
                    .isEqualTo(finalNames.stream().filter(names::contains).toList());
        } // for
        // Base and Child are prepared before main initializes them, so earlier steps show default values.
        assertThat(steps).anySatisfy(step -> assertThat(step).contains("Base.X=0", "Child.F=null"));
        assertThat(steps.getLast()).containsExactlyElementsOf(EXPECTED);
    }

    static JsonObject job(String id, String source, String format) {
        JsonObject job = new JsonObject();
        job.addProperty("id", id);
        job.addProperty("source", source);
        job.addProperty("format", format);
        job.addProperty("allBreakpoints", true);
        return job;
    }

    @Test
    void reusedBatchGuestAndMultithreadCaptureListTheSameScope() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        jobs.add(job("scope-modern", SOURCE, "modern"));
        jobs.add(job("scope-pytutor", SOURCE, "pytutor"));
        jobs.add(job("order", Files.readString(Path.of("examples/regression/sources/StaticOrder.java")), "modern"));
        jobs.add(job("scope-modern-again", SOURCE, "modern"));
        jobs.add(job("scope-pytutor-again", SOURCE, "pytutor"));
        // Multithread jobs use a dedicated guest and retire the reused one, so this job runs last.
        JsonObject threads = job("threads", SOURCE, "modern");
        threads.addProperty("multithread", true);
        jobs.add(threads);
        StringBuilder input = new StringBuilder();
        jobs.forEach(job -> input.append(job).append('\n'));

        StringWriter output = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 100, 1, false)) {
            batch.processStream(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)), output);
        } // try
        List<JsonObject> results = output.toString().lines()
                .map(line -> JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("result")).toList();
        assertThat(results).hasSize(jobs.size());
        results.forEach(result -> assertThat(result.get("complete").getAsBoolean()).as(result.toString()).isTrue());
        List<JsonObject> traces = results.stream().map(result -> result.getAsJsonObject("trace")).toList();

        TraceFormat[] formats = { TraceFormat.MODERN, TraceFormat.PYTUTOR };
        for (int i = 0; i < formats.length; i++) {
            assertThat(lastRecords(traces.get(i), formats[i])).containsExactlyElementsOf(EXPECTED);
            assertThat(allRecords(traces.get(i + 3), formats[i])).as("later job on the reused guest")
                    .isEqualTo(allRecords(traces.get(i), formats[i]));
        } // for
        JsonArray orderSteps = steps(traces.get(2), TraceFormat.MODERN);
        assertThat(StaticOrderIntegrationTest.staticNames(orderSteps.get(orderSteps.size() - 1), TraceFormat.MODERN))
                .containsExactlyElementsOf(StaticOrderIntegrationTest.EXPECTED);
        assertThat(lastRecords(traces.get(5), TraceFormat.MODERN)).as("multithread capture")
                .containsExactlyElementsOf(EXPECTED);
    }

    @Test
    void binaryDependencySupertypeStaticsAreNotListed(@TempDir Path root) throws Exception {
        Path sources = Files.createDirectories(root.resolve("source/dependency"));
        Files.writeString(sources.resolve("Lib.java"),
                "package dependency; public class Lib { public static int SHARED = 5; protected static int KEPT = 6; }");
        Files.writeString(sources.resolve("Limits.java"), "package dependency; public interface Limits { int MAX = 9; }");
        Path classes = Files.createDirectories(root.resolve("classes"));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-g", "-d",
                classes.toString(), sources.resolve("Lib.java").toString(), sources.resolve("Limits.java").toString()))
                .isZero();
        String source = """
                import dependency.Lib;
                import dependency.Limits;
                public class Main {
                    public static void main(String[] args) {
                        Sub.touch();
                        System.out.println(Sub.SHARED + Sub.MAX + Sub.OWN);
                    }
                }
                class Sub extends Lib implements Limits { static int OWN = 1; static void touch() { } }
                """;
        for (TraceFormat format : TraceFormat.values()) {
            TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(format).build(),
                    TraceClassPath.builder().addPath(classes).build());
            assertThat(outcome.complete()).as(outcome.json()).isTrue();
            assertThat(outcome.stdout()).isEqualTo("15" + System.lineSeparator());
            JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
            assertThat(lastRecords(trace, format)).containsExactly("Sub.OWN=1");
        } // for
    }
}
