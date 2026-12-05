package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceLimits;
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
 * Real-guest tests for static lambda identity: a static field shows its reconstructed lambda initializer text only
 * while it holds the object that initializer stored. Reassignment to a named class, to another static's lambda
 * declared on the same or a different line, to {@code null}, and back to the original object are covered under both
 * inspection policies, with selected breakpoints, on a reused batch guest across consecutive jobs, and with
 * multithread capture. The committed {@code static_lambda_identity_*} fixtures cover the CLI.
 */
@Timeout(180)
class StaticLambdaIdentityIntegrationTest {

    /** Shared with the committed {@code static_lambda_identity_*} fixtures. */
    private static final String SOURCE = readSource();

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/StaticLambdaIdentity.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    }

    private static String lambda(String body) {
        return "λint applyAsInt(int x) {\n    return " + body + ";\n}";
    }

    private static List<String> statics(String k, String h, String t, String f) {
        return List.of("StaticLambdaIdentity.K=" + k, "StaticLambdaIdentity.H=" + h, "StaticLambdaIdentity.T=" + t,
                "StaticLambdaIdentity.F=" + f);
    }

    /**
     * Distinct consecutive static states. The static block has run {@code T = K} by the time main starts; main then
     * stores a {@code Twice}, {@code H}'s object, {@code null}, {@code K}'s object into {@code H}, and the original.
     */
    private static List<List<String>> expected(TraceFormat format) {
        String twice = format == TraceFormat.MODERN ? "object" : "INSTANCE";
        String times5 = lambda("x * 5");
        String minus1 = lambda("x - 1");
        String plus1 = lambda("x + 1");
        return List.of(statics(times5, minus1, lambda("x + 10"), "null"), statics(times5, minus1, times5, plus1),
                statics(times5, minus1, times5, twice), statics(times5, minus1, times5, minus1),
                statics(times5, minus1, times5, "null"), statics(times5, times5, times5, "null"),
                statics(times5, times5, times5, plus1));
    }

    /** Collapses repeated states, such as the steps inside a constructor or lambda body. */
    private static List<List<String>> states(JsonObject trace, TraceFormat format) {
        List<List<String>> states = new ArrayList<>();
        for (List<String> step : StaticScopeIntegrationTest.allRecords(trace, format)) {
            // Multithread capture starts with a thread-start step that precedes class preparation.
            if (!step.isEmpty() && (states.isEmpty() || !states.getLast().equals(step))) {
                states.add(step);
            } // if
        } // for
        return states;
    }

    @ParameterizedTest
    @EnumSource(InspectionPolicy.class)
    void staticLambdaTextFollowsTheInitializersObject(InspectionPolicy policy) {
        for (TraceFormat format : TraceFormat.values()) {
            TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true)
                    .inspection(policy).build());
            assertThat(outcome.complete()).as(outcome.json()).isTrue();
            assertThat(outcome.stdout()).isEqualTo("2 5 5" + System.lineSeparator());
            JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
            assertThat(states(trace, format)).as("%s %s", format, policy).isEqualTo(expected(format));
        } // for
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void selectedBreakpointsUseTheIdentityRecordedDuringInitialization(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format)
                .breakpoints(List.of("12", "16")).accumulate(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        List<List<String>> expected = expected(format);
        assertThat(atLine(trace, format, 12)).isEqualTo(expected.get(2));
        assertThat(atLine(trace, format, 16)).isEqualTo(expected.get(6));
    }

    /** Returns the statics of the first step at a line; no snapshot precedes it, not even during initialization. */
    private static List<String> atLine(JsonObject trace, TraceFormat format, int line) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        assertThat(steps.get(0).getAsJsonObject().get("line").getAsInt()).isEqualTo(12);
        for (JsonElement step : steps) {
            if (step.getAsJsonObject().get("line").getAsInt() == line) {
                return StaticScopeIntegrationTest.records(step, format);
            } // if
        } // for
        throw new AssertionError("no step at line " + line);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void otherLambdasOfTheDeclaringClassStayOrdinaryObjects(TraceFormat format) {
        String source = """
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static IntUnaryOperator F = x -> x + 1;
                    static IntUnaryOperator G = x -> x - 1; static { G = x -> x * 7; }
                    public static void main(String[] args) {
                        F = y -> y * 3;
                        F = x -> x + 1;
                        System.out.println(F.applyAsInt(1) + G.applyAsInt(1));
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        List<String> f = new ArrayList<>();
        List<String> g = new ArrayList<>();
        for (JsonElement step : StaticScopeIntegrationTest.steps(trace, format)) {
            f.add(label(step.getAsJsonObject(), "Main.F", format));
            g.add(label(step.getAsJsonObject(), "Main.G", format));
        } // for
        String hidden = "Main$$Lambda";
        f.removeIf("null"::equals);
        g.removeIf("null"::equals);
        int reassigned = f.indexOf(f.stream().filter(label -> label.startsWith(hidden)).findFirst().orElseThrow());
        assertThat(f.subList(0, reassigned)).isNotEmpty().containsOnly(lambda("x + 1"));
        // Main stores a lambda from another line, then one with identical text: neither is the initializer's object.
        assertThat(f.subList(reassigned, f.size())).allMatch(label -> label.startsWith(hidden));
        assertThat(f.subList(reassigned, f.size()).stream().distinct()).hasSize(2);
        // The static block replaces G's initializer object before main starts, so no captured step shows its text.
        assertThat(g).isNotEmpty().allMatch(label -> label.startsWith(hidden));
    }

    /**
     * A static block on {@code F}'s declarator line stores another lambda before the initializer's store. Both are
     * static initializer stores at that line, so the watchpoint could not tell them apart; source analysis therefore
     * does not reconstruct {@code F}, and {@code F = SAVED} does not show {@code x + 1} on the block's object.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void anEarlierStoreOnTheDeclaratorLineIsNeverTakenForTheInitializers(TraceFormat format) {
        String source = """
                import java.util.function.IntUnaryOperator;
                public class Main {
                    static IntUnaryOperator SAVED;
                    static { Main.F = y -> y * 3; SAVED = Main.F; } static IntUnaryOperator F = x -> x + 1;
                    public static void main(String[] args) {
                        F = SAVED;
                        System.out.println(F.applyAsInt(1));
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("3" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        List<String> f = new ArrayList<>();
        for (JsonElement step : StaticScopeIntegrationTest.steps(trace, format)) {
            f.add(label(step.getAsJsonObject(), "Main.F", format));
        } // for
        assertThat(f).isNotEmpty().allMatch(label -> label.startsWith("Main$$Lambda"));
    }

    /**
     * Assignments inside a static lambda's own body run in its implementation method, not the static initializer, so
     * they neither hide the field's text nor make its initializer's store ambiguous.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void assignmentsInsideTheInitializerLambdaKeepItsText(TraceFormat format) {
        String source = """
                import java.util.function.IntBinaryOperator;
                public class Main {
                    static IntBinaryOperator max = (a, b) -> {
                        int max = a;
                        if (b > max) max = b;
                        return max;
                    };
                    public static void main(String[] args) {
                        System.out.println(max.applyAsInt(1, 2));
                    }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(format).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        assertThat(label(steps.get(steps.size() - 1).getAsJsonObject(), "Main.max", format)).startsWith("λ");
    }

    /**
     * Trusted inspection calls {@code toArray} on the collection, which runs {@code Ops}'s static initializer inside
     * the guest call. The watchpoint is paused with the other requests for that call, so the trace neither stalls
     * until its deadline nor records the store; {@code Ops.F} then shows no reconstructed text.
     */
    @Test
    void aStaticInitializerRunByTrustedCollectionInspectionDoesNotStallTheTrace() {
        String source = """
                import java.util.AbstractList;
                import java.util.function.IntUnaryOperator;
                public class Main {
                    public static void main(String[] args) {
                        Bag bag = new Bag();
                        System.out.println(bag.size());
                    }
                }
                interface Ops { IntUnaryOperator F = x -> x + 1; }
                class Bag extends AbstractList<Integer> implements Ops {
                    public Integer get(int i) { return F.applyAsInt(i); }
                    public int size() { return 2; }
                }
                """;
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN)
                .chronological(true).inspection(InspectionPolicy.TRUSTED)
                .limits(TraceLimits.unlimited().toBuilder().timeoutMillis(60_000).build()).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("2" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, TraceFormat.MODERN);
        assertThat(label(steps.get(steps.size() - 1).getAsJsonObject(), "Ops.F", TraceFormat.MODERN))
                .doesNotStartWith("λ");
    }

    /** Returns a static's lambda text or its heap type label, including hidden lambda class names. */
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
    }

    @Test
    void reusedBatchGuestAndMultithreadCaptureScopeIdentityToEachJob() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        jobs.add(StaticScopeIntegrationTest.job("identity-modern", SOURCE, "modern"));
        jobs.add(fields(StaticScopeIntegrationTest.job("identity-pytutor", SOURCE, "pytutor")));
        jobs.add(StaticScopeIntegrationTest.job("other",
                Files.readString(Path.of("examples/regression/sources/StaticLambdaScope.java")), "modern"));
        jobs.add(fields(StaticScopeIntegrationTest.job("identity-modern-again", SOURCE, "modern")));
        jobs.add(StaticScopeIntegrationTest.job("identity-pytutor-again", SOURCE, "pytutor"));
        // Multithread jobs use a dedicated guest and retire the reused one, so this job runs last.
        JsonObject threads = StaticScopeIntegrationTest.job("threads", SOURCE, "modern");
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
            assertThat(states(traces.get(i), formats[i])).as("first job").isEqualTo(expected(formats[i]));
            assertThat(states(traces.get(i + 3), formats[i])).as("later job on the reused guest")
                    .isEqualTo(expected(formats[i]));
        } // for
        assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(2), TraceFormat.MODERN))
                .as("an unrelated job between them keeps its own lambdas")
                .contains("StaticLambdaScope$Inner.F=" + lambda("x + 1"))
                .noneMatch(record -> record.startsWith("StaticLambdaIdentity"));
        assertThat(states(traces.get(5), TraceFormat.MODERN)).as("multithread capture")
                .isEqualTo(expected(TraceFormat.MODERN));
    }

    private static JsonObject fields(JsonObject job) {
        job.addProperty("inspection", "FIELDS");
        return job;
    }
}
