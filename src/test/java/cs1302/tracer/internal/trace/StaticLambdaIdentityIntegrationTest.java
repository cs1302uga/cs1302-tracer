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
import org.junit.jupiter.params.provider.FieldSource;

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

    /** A deadline short enough that a stalled guest call fails the trace quickly instead of hanging the test. */
    private static final TraceLimits STALL_DEADLINE = TraceLimits.unlimited().toBuilder().timeoutMillis(20_000)
            .build();

    /**
     * Trusted collection inspection calls {@code toArray} on {@code Bag}, whose {@code get} first reads
     * {@code Ops.F}, so {@code Ops}'s static initializer runs inside that guest call. The watchpoint does not suspend
     * the guest, so the call completes; its event waits in the queue until the capture ends, and later steps show the
     * text because {@code F} keeps the initializer's object. Main never touches {@code Ops} itself.
     */
    private static final String COLLECTION_SOURCE = """
            import java.util.AbstractList;
            import java.util.function.IntUnaryOperator;
            public class Main {
                public static void main(String[] args) {
                    Bag bag = new Bag();
                    int size = bag.size();
                    System.out.println(size);
                }
            }
            interface Ops { IntUnaryOperator F = x -> x + 1; }
            class Bag extends AbstractList<Integer> implements Ops {
                public Integer get(int i) { return F.applyAsInt(i); }
                public int size() { return 2; }
            }
            """;

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aStaticInitializerRunByTrustedCollectionInspectionIsRecordedWithoutStalling(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(COLLECTION_SOURCE).format(format)
                .chronological(true).inspection(InspectionPolicy.TRUSTED).limits(STALL_DEADLINE).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("2" + System.lineSeparator());
        assertCollectionInitializerRecorded(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(), format);
    }

    /** Before inspection first meets the bag, {@code Ops.F} has no text; once it has run, every step shows it. */
    private static void assertCollectionInitializerRecorded(JsonObject trace, TraceFormat format) {
        List<String> f = new ArrayList<>();
        for (JsonElement step : StaticScopeIntegrationTest.steps(trace, format)) {
            if (StaticScopeIntegrationTest.records(step, format).stream().anyMatch(r -> r.startsWith("Ops.F="))) {
                f.add(label(step.getAsJsonObject(), "Ops.F", format));
            } // if
        } // for
        int shown = f.indexOf(lambda("x + 1"));
        assertThat(shown).as("%s: %s", format, f).isPositive();
        assertThat(f.subList(0, shown)).as("%s: %s", format, f).noneMatch(label -> label.startsWith("λ"));
        assertThat(f.subList(shown, f.size())).as("%s: %s", format, f).containsOnly(lambda("x + 1"));
    }

    /**
     * Trusted inspection of {@code Main}'s locals calls guest methods that {@code TRIGGER} selects: a user map's
     * {@code entrySet}, its entry set's {@code toArray}, an entry's {@code getKey} or {@code getValue}, the
     * {@code getRGB} override of a {@link java.awt.Color} subclass whose own {@code value} field hides
     * {@code Color}'s, or the {@code flush} of a {@code PrintStream} subclass installed with {@code System.setOut}.
     * The selected method reads {@code Ops.F} first, so {@code Ops}'s static initializer runs inside the guest call
     * made while capturing line A. Every class is prepared before that capture, and breakpoints stop only in
     * {@code main}, so the static lambda watchpoint is the only request those calls can raise. Inspection calls run
     * after the capture at A has read {@code F}, so A shows no reconstructed text; the flush runs before, and A shows
     * the text on the initializer's object: the call records its store before it returns. B and C, after
     * {@code main} has used {@code F}'s initializer object, show it.
     */
    private static final String INVOCATION_SOURCE = """
            import java.awt.Color;
            import java.io.FileDescriptor;
            import java.io.FileOutputStream;
            import java.io.PrintStream;
            import java.util.AbstractMap;
            import java.util.AbstractSet;
            import java.util.Iterator;
            import java.util.List;
            import java.util.Map;
            import java.util.Set;
            import java.util.function.IntUnaryOperator;
            public class Main {
                static final String TRIGGER = "@";
                public static void main(String[] args) {
                    Table table = new Table();
                    Tint tint = TRIGGER.equals("getRGB") ? new Tint() : null;
                    if (TRIGGER.equals("flush")) System.setOut(new Out());
                    int before = 1; // A
                    int after = Ops.F.applyAsInt(before); // B
                    System.out.println(after); // C
                }
            }
            interface Ops { IntUnaryOperator F = x -> x + 1; }
            class Table extends AbstractMap<String, Integer> implements Ops {
                private final Cells cells = new Cells();
                public Set<Map.Entry<String, Integer>> entrySet() {
                    if (Main.TRIGGER.equals("entrySet")) F.applyAsInt(0);
                    return cells;
                }
            }
            class Cells extends AbstractSet<Map.Entry<String, Integer>> {
                private final Cell cell = new Cell();
                public Iterator<Map.Entry<String, Integer>> iterator() { return List.of((Map.Entry<String, Integer>) cell).iterator(); }
                public int size() { return 1; }
                public Object[] toArray() {
                    if (Main.TRIGGER.equals("toArray")) Ops.F.applyAsInt(0);
                    return new Object[] { cell };
                }
            }
            class Cell implements Map.Entry<String, Integer> {
                public String getKey() { if (Main.TRIGGER.equals("getKey")) Ops.F.applyAsInt(0); return "k"; }
                public Integer getValue() { if (Main.TRIGGER.equals("getValue")) Ops.F.applyAsInt(0); return 1; }
                public Integer setValue(Integer value) { return value; }
            }
            class Tint extends Color implements Ops {
                final Object value = "shade";
                Tint() { super(1, 2, 3); }
                @Override public int getRGB() { if (Main.TRIGGER.equals("getRGB")) F.applyAsInt(0); return super.getRGB(); }
            }
            class Out extends PrintStream implements Ops {
                Out() { super(new FileOutputStream(FileDescriptor.out), true); }
                @Override public void flush() { if (Main.TRIGGER.equals("flush")) F.applyAsInt(0); super.flush(); }
            }
            """;

    /** Guest calls that {@code TRIGGER} can select in {@link #INVOCATION_SOURCE}. */
    private static final List<String> TRIGGERS = List.of("entrySet", "toArray", "getKey", "getValue", "getRGB",
            "flush");

    private static String invocationSource(String trigger) {
        return INVOCATION_SOURCE.replace("\"@\"", "\"" + trigger + "\"");
    }

    /** Returns the one-based line of the first source line containing a marker. */
    private static int lineOf(String marker) {
        List<String> lines = INVOCATION_SOURCE.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(marker)) {
                return i + 1;
            } // if
        } // for
        throw new AssertionError(marker);
    }

    private static List<String> invocationBreakpoints() {
        return List.of(lineOf("// A"), lineOf("// B"), lineOf("// C")).stream().map(String::valueOf).toList();
    }

    /**
     * Selected breakpoints on both dedicated event loops, latest-hit selection and chronological selection, for each
     * guest call in {@link #TRIGGERS}. {@code Ops} is already prepared when the call runs its static initializer.
     */
    @ParameterizedTest
    @FieldSource("TRIGGERS")
    void aStaticInitializerRunByATrustedGuestCallOnAPreparedClassIsRecordedWithoutStalling(String trigger) {
        for (TraceFormat format : TraceFormat.values()) {
            for (boolean chronological : new boolean[] { false, true }) {
                TraceOutcome outcome = Tracer.trace(TraceRequest.builder(invocationSource(trigger)).format(format)
                        .breakpoints(invocationBreakpoints()).accumulate(true).chronological(chronological)
                        .inspection(InspectionPolicy.TRUSTED).limits(STALL_DEADLINE).build());
                String context = trigger + " " + format + (chronological ? " chronological" : " selected");
                assertThat(outcome.complete()).as("%s: %s", context, outcome.json()).isTrue();
                assertThat(outcome.stdout()).as(context).isEqualTo("2" + System.lineSeparator());
                assertInvocationInitializerRecorded(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(),
                        format, chronological, context);
            } // for
        } // for
    }

    private static void assertInvocationInitializerRecorded(JsonObject trace, TraceFormat format,
            boolean chronological, String context) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        List<Integer> lines = new ArrayList<>();
        List<String> f = new ArrayList<>();
        for (JsonElement step : steps) {
            lines.add(step.getAsJsonObject().get("line").getAsInt());
            f.add(label(step.getAsJsonObject(), "Ops.F", format));
        } // for
        List<Integer> expected = new ArrayList<>(List.of(lineOf("// A"), lineOf("// B"), lineOf("// C")));
        if (chronological) {
            expected.add(lineOf("// C") + 1); // Chronological capture adds main's exit, on the line after C.
        } // if
        assertThat(lines).as(context).isEqualTo(expected);
        // Inspection calls run after statics are read, while Ops is not yet initialized, so A shows F as null. The
        // flush runs before statics are read, and the call's store is recorded before the call returns, so A shows
        // the text on the initializer's own object.
        assertThat(f.get(0)).as("%s, the capture whose guest call stored F: %s", context, f)
                .isEqualTo(context.startsWith("flush") ? lambda("x + 1") : "null");
        assertThat(f.subList(1, f.size())).as("%s: %s", context, f).containsOnly(lambda("x + 1"));
    }

    /**
     * The same guest calls on a reused batch guest, one job per trigger in alternating formats, then the collection
     * case and the identity program: each job completes, records its own initializer object, and later jobs are not
     * affected by earlier ones.
     */
    @Test
    @Timeout(400)
    void aPreparedClassInitializedByATrustedGuestCallOnAReusedGuestIsRecordedWithoutStalling() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        JsonObject limits = new JsonObject();
        limits.addProperty("timeoutMillis", STALL_DEADLINE.timeoutMillis());
        for (int i = 0; i < TRIGGERS.size(); i++) {
            JsonObject job = new JsonObject();
            job.addProperty("id", TRIGGERS.get(i));
            job.addProperty("source", invocationSource(TRIGGERS.get(i)));
            job.addProperty("format", i % 2 == 0 ? "modern" : "pytutor");
            JsonArray breakpoints = new JsonArray();
            invocationBreakpoints().forEach(breakpoints::add);
            job.add("breakpoints", breakpoints);
            job.addProperty("accumulateBreakpoints", true);
            job.add("limits", limits);
            jobs.add(job);
        } // for
        JsonObject collection = StaticScopeIntegrationTest.job("collection", COLLECTION_SOURCE, "pytutor");
        collection.add("limits", limits);
        jobs.add(collection);
        jobs.add(StaticScopeIntegrationTest.job("identity", SOURCE, "modern"));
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
        for (int i = 0; i < TRIGGERS.size(); i++) {
            TraceFormat format = i % 2 == 0 ? TraceFormat.MODERN : TraceFormat.PYTUTOR;
            assertInvocationInitializerRecorded(results.get(i).getAsJsonObject("trace"), format, false,
                    TRIGGERS.get(i) + " batch");
        } // for
        assertCollectionInitializerRecorded(results.get(TRIGGERS.size()).getAsJsonObject("trace"),
                TraceFormat.PYTUTOR);
        assertThat(states(results.get(TRIGGERS.size() + 1).getAsJsonObject("trace"), TraceFormat.MODERN))
                .isEqualTo(expected(TraceFormat.MODERN));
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
