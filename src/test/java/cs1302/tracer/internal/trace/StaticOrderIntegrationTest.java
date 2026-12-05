package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Real-guest tests for the documented static-field presentation order across capture paths, serializers, and reused
 * batch guests. The sources prepare classes in an order that differs from the documented order.
 */
@Timeout(180)
class StaticOrderIntegrationTest {

    /**
     * Shared with the committed {@code static_order_*} fixtures. Classes are prepared Visa, PayPal, Zeta, Alpha; line
     * {@link #LAST_LINE} runs after all of them and is also the fixture breakpoint in {@code cases.json}.
     */
    private static final String SOURCE = readSource();

    private static final String LAST_LINE = "8";

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/StaticOrder.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    }

    private static final List<String> EXPECTED = List.of("PayPal.LABEL", "PayPal.FEE_PERCENTAGE",
            "PaymentProcessor.FEE_PERCENTAGE", "StaticOrder.counter", "StaticOrder$Alpha.A", "StaticOrder$Zeta.Z",
            "Visa.NETWORK", "Visa.FEE_PERCENTAGE");

    /** Prepares Zed before Ark, so prepare order is the reverse of the documented order. */
    private static final String OTHER_SOURCE = """
            public class Other {
                public static void main(String[] args) {
                    Zed.touch();
                    Ark.touch();
                    System.out.println(Zed.Q + Ark.R);
                }
            }
            class Zed { static int Q = 1; static void touch() { } }
            class Ark { static int R = 2; static void touch() { } }
            """;

    private static final String EXCEPTION_SOURCE = SOURCE.replace("System.out.println(counter);",
            "throw new IllegalStateException(\"boom \" + counter);");

    private static final String THREAD_SOURCE = SOURCE
            .replace("main(String[] args) {", "main(String[] args) throws InterruptedException {")
            .replace("        Visa.charge();\n", """
                            Thread worker = new Thread(() -> Visa.charge());
                            worker.start();
                            worker.join();
                    """);

    private static JsonArray steps(JsonObject trace, TraceFormat format) {
        return trace.getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace");
    }

    private static List<String> staticNames(JsonElement step, TraceFormat format) {
        JsonObject object = step.getAsJsonObject();
        List<String> names = new ArrayList<>();
        if (format == TraceFormat.MODERN) {
            object.getAsJsonArray("statics")
                    .forEach(variable -> names.add(variable.getAsJsonObject().get("name").getAsString()));
            return names;
        } // if
        object.getAsJsonArray("ordered_globals").forEach(name -> names.add(name.getAsString()));
        assertThat(List.copyOf(object.getAsJsonObject("globals").keySet())).as("globals key order")
                .containsExactlyElementsOf(names);
        if (object.has("globals_attrs")) {
            assertThat(List.copyOf(object.getAsJsonObject("globals_attrs").keySet())).as("globals_attrs key order")
                    .containsExactlyElementsOf(names);
        } // if
        return names;
    }

    private static List<String> lastStatics(JsonObject trace, TraceFormat format) {
        JsonArray steps = steps(trace, format);
        return staticNames(steps.get(steps.size() - 1), format);
    }

    private static JsonObject trace(TraceRequest request) {
        TraceOutcome outcome = Tracer.trace(request);
        assertThat(outcome.traceJson()).as(outcome.json()).isNotNull();
        return JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
    }

    /** Asserts that every step lists a subset of the expected names in the expected relative order. */
    private static void assertOrderedSubsequences(JsonObject trace, TraceFormat format, List<String> expected) {
        boolean grew = false;
        for (JsonElement step : steps(trace, format)) {
            List<String> names = staticNames(step, format);
            List<String> projected = expected.stream().filter(names::contains).toList();
            assertThat(names).as("step statics must follow the documented order").isEqualTo(projected);
            grew |= names.size() < expected.size();
        } // for
        assertThat(grew).as("some step precedes the preparation of a class").isTrue();
    }

    @Test
    void sharedSourceKeepsTheFixtureBreakpointOnTheLastStatement() {
        assertThat(SOURCE.lines().toList().get(Integer.parseInt(LAST_LINE) - 1).strip())
                .isEqualTo("System.out.println(counter);");
        assertThat(EXCEPTION_SOURCE).isNotEqualTo(SOURCE);
        assertThat(THREAD_SOURCE).contains("worker.join();").doesNotContain("        Visa.charge();\n");
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void breakpointAndMainExitSnapshotsUseBinaryNameOrder(TraceFormat format) {
        var breakpoint = trace(TraceRequest.builder(SOURCE).format(format).breakpoints(List.of(LAST_LINE)).build());
        assertThat(lastStatics(breakpoint, format)).containsExactlyElementsOf(EXPECTED);
        var mainExit = trace(TraceRequest.builder(SOURCE).format(format).build());
        assertThat(lastStatics(mainExit, format)).containsExactlyElementsOf(EXPECTED);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void chronologicalSnapshotsInsertNewlyPreparedClassesAtTheirSortedPosition(TraceFormat format) {
        var trace = trace(TraceRequest.builder(SOURCE).format(format).chronological(true).build());
        assertOrderedSubsequences(trace, format, EXPECTED);
        assertThat(lastStatics(trace, format)).containsExactlyElementsOf(EXPECTED);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void exceptionSnapshotsUseBinaryNameOrder(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(EXCEPTION_SOURCE).format(format).build());
        assertThat(outcome.stopReason()).as(outcome.json()).isEqualTo("guest_exception");
        var trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        assertThat(lastStatics(trace, format)).containsExactlyElementsOf(EXPECTED);
    }

    @Test
    void multithreadSnapshotsUseBinaryNameOrder() {
        var trace = trace(TraceRequest.builder(THREAD_SOURCE).format(TraceFormat.MODERN).multithread(true).build());
        assertOrderedSubsequences(trace, TraceFormat.MODERN, EXPECTED);
        assertThat(lastStatics(trace, TraceFormat.MODERN)).containsExactlyElementsOf(EXPECTED);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void inheritedStaticsFollowOwnFieldsInJdiTraversalOrder(TraceFormat format) {
        String source = """
                public class Walk {
                    public static void main(String[] args) {
                        Leaf.touch();
                        System.out.println(Leaf.OWN);
                    }
                }
                interface Shape { int SIDES = 4; }
                class Base { static int BASE = 1; }
                class Leaf extends Base implements Shape {
                    static int OWN = 2;
                    static int SECOND = 3;
                    static void touch() { }
                }
                """;
        var trace = trace(TraceRequest.builder(source).format(format).build());
        assertThat(lastStatics(trace, format)).containsExactly("Base.BASE", "Leaf.OWN", "Leaf.SECOND", "Leaf.BASE",
                "Leaf.SIDES", "Shape.SIDES");
    }

    @Test
    void hiddenStaticsKeepDuplicateNamesAndPythonTutorKeepsTheLaterValue() {
        String source = """
                public class Hide {
                    public static void main(String[] args) {
                        System.out.println(Child.X);
                    }
                }
                class Base { static int X = 1; }
                class Child extends Base { static int X = 2; }
                """;
        var modern = trace(TraceRequest.builder(source).format(TraceFormat.MODERN).build());
        JsonArray modernSteps = steps(modern, TraceFormat.MODERN);
        List<String> values = new ArrayList<>();
        modernSteps.get(modernSteps.size() - 1).getAsJsonObject().getAsJsonArray("statics")
                .forEach(variable -> values.add(variable.getAsJsonObject().get("name").getAsString() + "="
                        + variable.getAsJsonObject().get("value").getAsString()));
        assertThat(values).containsExactly("Base.X=1", "Child.X=2", "Child.X=1");

        var pytutor = trace(TraceRequest.builder(source).format(TraceFormat.PYTUTOR).build());
        JsonArray pytutorSteps = steps(pytutor, TraceFormat.PYTUTOR);
        JsonObject last = pytutorSteps.get(pytutorSteps.size() - 1).getAsJsonObject();
        List<String> ordered = new ArrayList<>();
        last.getAsJsonArray("ordered_globals").forEach(name -> ordered.add(name.getAsString()));
        assertThat(ordered).containsExactly("Base.X", "Child.X", "Child.X");
        assertThat(List.copyOf(last.getAsJsonObject("globals").keySet())).containsExactly("Base.X", "Child.X");
        assertThat(last.getAsJsonObject("globals").get("Child.X").getAsInt()).isEqualTo(1);
    }

    private static List<String> staticRecords(JsonObject result, TraceFormat format) {
        List<String> records = new ArrayList<>();
        for (JsonElement step : steps(result.getAsJsonObject("trace"), format)) {
            JsonObject object = step.getAsJsonObject();
            records.add(format == TraceFormat.MODERN ? object.get("statics").toString()
                    : object.get("ordered_globals") + " " + object.get("globals") + " " + object.get("globals_attrs"));
        } // for
        assertThat(records).isNotEmpty();
        return records;
    }

    private static JsonObject job(String id, String source, String format) {
        JsonObject job = new JsonObject();
        job.addProperty("id", id);
        job.addProperty("source", source);
        job.addProperty("format", format);
        return job;
    }

    private static JsonObject breakpointJob(String id, String source, String format, String line) {
        JsonObject job = job(id, source, format);
        JsonArray breakpoints = new JsonArray();
        breakpoints.add(line);
        job.add("breakpoints", breakpoints);
        return job;
    }

    @Test
    void reusedBatchGuestOrdersEveryConsecutiveJobIdentically() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        jobs.add(breakpointJob("first-modern", SOURCE, "modern", LAST_LINE));
        jobs.add(breakpointJob("first-pytutor", SOURCE, "pytutor", LAST_LINE));
        JsonObject other = job("other", OTHER_SOURCE, "pytutor");
        other.addProperty("allBreakpoints", true);
        jobs.add(other);
        JsonObject chronological = job("chronological", SOURCE, "modern");
        chronological.addProperty("allBreakpoints", true);
        jobs.add(chronological);
        jobs.add(breakpointJob("again-modern", SOURCE, "modern", LAST_LINE));
        jobs.add(breakpointJob("again-pytutor", SOURCE, "pytutor", LAST_LINE));
        // Multithread jobs use a dedicated guest and retire the reused one, so this job runs last.
        JsonObject threads = job("threads", THREAD_SOURCE, "modern");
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

        for (int i : new int[] { 0, 4 }) {
            assertThat(lastStatics(results.get(i).getAsJsonObject("trace"), TraceFormat.MODERN))
                    .containsExactlyElementsOf(EXPECTED);
        } // for
        for (int i : new int[] { 1, 5 }) {
            assertThat(lastStatics(results.get(i).getAsJsonObject("trace"), TraceFormat.PYTUTOR))
                    .containsExactlyElementsOf(EXPECTED);
        } // for
        // The first job on a fresh guest and a later identical job on the same reused guest must agree. Heap IDs are
        // opaque and differ between jobs, so compare the reference-free static records of every step.
        assertThat(staticRecords(results.get(4), TraceFormat.MODERN))
                .isEqualTo(staticRecords(results.get(0), TraceFormat.MODERN));
        assertThat(staticRecords(results.get(5), TraceFormat.PYTUTOR))
                .isEqualTo(staticRecords(results.get(1), TraceFormat.PYTUTOR));

        JsonObject otherTrace = results.get(2).getAsJsonObject("trace");
        assertOrderedSubsequences(otherTrace, TraceFormat.PYTUTOR, List.of("Ark.R", "Zed.Q"));
        assertThat(lastStatics(otherTrace, TraceFormat.PYTUTOR)).containsExactly("Ark.R", "Zed.Q");

        for (int i : new int[] { 3, 6 }) {
            JsonObject trace = results.get(i).getAsJsonObject("trace");
            assertOrderedSubsequences(trace, TraceFormat.MODERN, EXPECTED);
            assertThat(lastStatics(trace, TraceFormat.MODERN)).containsExactlyElementsOf(EXPECTED);
        } // for
    }
}
