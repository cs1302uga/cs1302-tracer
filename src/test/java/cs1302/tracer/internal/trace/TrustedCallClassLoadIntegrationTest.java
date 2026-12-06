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
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Real-guest tests for trusted inspection calls that are the first code to load, prepare, or initialize a submitted
 * class (issue #96). A submitted map's {@code entrySet} creates the first {@code Cell}, so {@code Cell}'s
 * class-prepare event, its breakpoints, and its static initializer all happen inside a guest call that heap
 * inspection makes while the event loop captures a snapshot. Every trace uses a finite deadline, so a stalled call
 * fails the test quickly instead of hanging it.
 */
@Timeout(240)
class TrustedCallClassLoadIntegrationTest {

    /** A deadline short enough that a stalled guest call fails the trace quickly. */
    private static final TraceLimits DEADLINE = TraceLimits.unlimited().toBuilder().timeoutMillis(20_000).build();

    /**
     * {@code Box} overrides {@code size}, so {@code main} never calls {@code entrySet}; only trusted inspection does.
     * Each marker is replaced by at most one line, so line numbers do not depend on the variant.
     */
    private static final String TEMPLATE = """
            import java.util.AbstractMap;
            import java.util.HashSet;
            import java.util.Map;
            import java.util.Set;
            import java.util.function.IntUnaryOperator;
            public class Main {
                public static void main(String[] args) {
                    /*PREPARE*/
                    Box box = new Box();
                    box.put("a", 1);
                    box.put("b", 2);
                    int n = box.size(); // A
                    /*USE*/
                    System.out.println(n);
                }
            }
            class Box extends AbstractMap<String, Integer> {
                private final String[] keys = new String[4];
                private final int[] values = new int[4];
                private int count;
                @Override public Integer put(String key, Integer value) {
                    keys[count] = key;
                    values[count] = value;
                    count++;
                    return null;
                }
                @Override public int size() { return count; }
                @Override public Set<Map.Entry<String, Integer>> entrySet() {
                    Set<Map.Entry<String, Integer>> entries = new HashSet<>();
                    for (int i = 0; i < count; i++) {
                        entries.add(new Cell(keys[i], values[i]));
                    }
                    return entries;
                }
            }
            class Cell implements Map.Entry<String, Integer> {
                /*STATIC_BLOCK*/
                /*STATIC_FIELD*/
                private final String key;
                private final int value;
                Cell(String key, int value) {
                    this.key = key;
                    this.value = value;
                }
                @Override public String getKey() { return key; }
                @Override public Integer getValue() {
                    return value; // CELL
                }
                @Override public Integer setValue(Integer v) { throw new UnsupportedOperationException(); }
            }
            """;

    /** S1: main never runs Cell code itself. */
    static final String S1 = TEMPLATE;

    /** S2/S3: after inspection has loaded Cell, main runs Cell's constructor and getValue. */
    static final String S2 = TEMPLATE.replace("/*USE*/", "n += new Cell(\"z\", 9).getValue();");

    /** S4: Cell has a static lambda field with a reconstructed initializer; main later reassigns it. */
    static final String S4 = TEMPLATE.replace("/*STATIC_FIELD*/", "static IntUnaryOperator F = x -> x + 1;")
            .replace("/*USE*/", "n += Cell.F.applyAsInt(0); Cell.F = y -> y * 2; n += Cell.F.applyAsInt(0);");

    /**
     * Over-threshold edge: main prepares Cell without initializing it, so its watchpoint exists before inspection;
     * Cell's static initializer, run by the inspection call, then stores to {@code F} 20,000 times on another line
     * before the initializer's own store, raising more watchpoint events than JDI queues before holding events.
     */
    static final String OVERLOAD = TEMPLATE.replace("/*PREPARE*/", "Cell.class.getDeclaredMethods();")
            .replace("/*STATIC_BLOCK*/", "static { for (int i = 0; i < 20_000; i++) F = y -> y; }")
            .replace("/*STATIC_FIELD*/", "static IntUnaryOperator F = x -> x + 1;")
            .replace("/*USE*/", "n += Cell.F.applyAsInt(0);");

    /** An unrelated program for the consecutive-job scenario. */
    private static final String UNRELATED = """
            public class Main {
                static int total;
                public static void main(String[] args) {
                    for (int i = 0; i < 3; i++) {
                        total += i;
                    }
                    System.out.println(total);
                }
            }
            """;

    /** Returns the one-based line of the first template line containing a marker. */
    static int lineOf(String marker) {
        List<String> lines = TEMPLATE.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(marker)) {
                return i + 1;
            } // if
        } // for
        throw new AssertionError(marker);
    }

    private static TraceOutcome trace(String source, TraceFormat format, InspectionPolicy policy) {
        return Tracer.trace(TraceRequest.builder(source).format(format).chronological(true).inspection(policy)
                .limits(DEADLINE).build());
    }

    private static JsonObject traceJson(TraceOutcome outcome) {
        return JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
    }

    private static List<Integer> lines(JsonObject trace, TraceFormat format) {
        List<Integer> lines = new ArrayList<>();
        for (JsonElement step : StaticScopeIntegrationTest.steps(trace, format)) {
            lines.add(step.getAsJsonObject().get("line").getAsInt());
        } // for
        return lines;
    }

    /** Asserts that the last step renders {@code box} by its two entries, which only entrySet can read. */
    private static void assertBoxIsAMap(JsonObject trace, TraceFormat format, String context) {
        JsonArray steps = StaticScopeIntegrationTest.steps(trace, format);
        JsonObject last = steps.get(steps.size() - 1).getAsJsonObject();
        String heap = last.getAsJsonObject("heap").toString();
        if (format == TraceFormat.MODERN) {
            // The modern format shows a submitted map as an object whose fields are its entries.
            assertThat(heap.split("\"type\":\"entry\"", -1)).as(context).hasSize(3);
            assertThat(heap).as(context).contains("\"value\":\"a\"").contains("\"value\":\"b\"");
        } else {
            assertThat(heap).as(context).contains("\"DICT\"").contains("\"a\"").contains("\"b\"");
        } // if
    }

    /** S1 on a dedicated guest: chronological trusted capture completes and shows the map's entries. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void s1EntrySetLoadingAClassCompletesOnADedicatedGuest(TraceFormat format) {
        TraceOutcome outcome = trace(S1, format, InspectionPolicy.TRUSTED);
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("2" + System.lineSeparator());
        assertBoxIsAMap(traceJson(outcome), format, format.toString());
    }

    /**
     * Chronological capture places breakpoints on every line, including {@code entrySet}'s. With Cell prepared by
     * main first, those breakpoints are the only suspending events that the inspection call raises; they produce no
     * snapshots, and the steps match a FIELDS trace, which never calls entrySet.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void breakpointsHitInsideAnInspectionCallDoNotStallOrAddSteps(TraceFormat format) {
        String source = S1.replace("/*PREPARE*/", "Cell.class.getDeclaredMethods();");
        TraceOutcome trusted = trace(source, format, InspectionPolicy.TRUSTED);
        assertThat(trusted.complete()).as(trusted.json()).isTrue();
        TraceOutcome fields = trace(source, format, InspectionPolicy.FIELDS);
        assertThat(fields.complete()).as(fields.json()).isTrue();
        assertThat(lines(traceJson(trusted), format)).isEqualTo(lines(traceJson(fields), format));
        assertBoxIsAMap(traceJson(trusted), format, format.toString());
    }

    /**
     * S2: main later runs Cell's code. Its snapshots are the ones main takes when it loads Cell itself: a FIELDS trace
     * of the same program never calls entrySet, so main prepares Cell there, and both traces stop at the same lines,
     * including Cell's constructor and getValue. No snapshot comes from Cell code that runs inside inspection calls.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void s2CellCodeRunByMainIsSteppedAsIfMainHadLoadedIt(TraceFormat format) {
        TraceOutcome trusted = trace(S2, format, InspectionPolicy.TRUSTED);
        assertThat(trusted.complete()).as(trusted.json()).isTrue();
        assertThat(trusted.stdout()).isEqualTo("11" + System.lineSeparator());
        TraceOutcome fields = trace(S2, format, InspectionPolicy.FIELDS);
        assertThat(fields.complete()).as(fields.json()).isTrue();
        List<Integer> expected = lines(traceJson(fields), format);
        assertThat(expected).contains(lineOf("// CELL"), lineOf("this.key = key;"));
        assertThat(lines(traceJson(trusted), format)).isEqualTo(expected);
        assertBoxIsAMap(traceJson(trusted), format, format.toString());
    }

    /** S3: a selected breakpoint in Cell fires once, for main's call, after inspection has loaded Cell. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void s3SelectedBreakpointInAClassLoadedByInspectionFires(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(S2).format(format).accumulate(true)
                .breakpoints(List.of(String.valueOf(lineOf("// A")), String.valueOf(lineOf("// CELL"))))
                .inspection(InspectionPolicy.TRUSTED).limits(DEADLINE).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("11" + System.lineSeparator());
        assertThat(lines(traceJson(outcome), format)).isEqualTo(List.of(lineOf("// A"), lineOf("// CELL")));
    }

    /** Labels Cell.F in each step that lists it, using the static lambda test's labelling. */
    private static List<String> cellF(JsonObject trace, TraceFormat format) {
        List<String> labels = new ArrayList<>();
        for (JsonElement step : StaticScopeIntegrationTest.steps(trace, format)) {
            for (String record : StaticScopeIntegrationTest.records(step, format)) {
                if (record.startsWith("Cell.F=")) {
                    labels.add(record.substring("Cell.F=".length()));
                } // if
            } // for
        } // for
        return labels;
    }

    private static final String PLUS_ONE = "λint applyAsInt(int x) {\n    return x + 1;\n}";

    /**
     * Asserts that Cell.F shows its initializer's text only on the initializer's object: never before a hidden-class
     * label that follows main's reassignment, and only as the exact initializer text.
     */
    private static void assertInitializerTextOnlyOnItsObject(List<String> labels, String context) {
        assertThat(labels).as(context).isNotEmpty();
        int reassigned = labels.size();
        for (int i = 0; i < labels.size(); i++) {
            if (!labels.get(i).equals("null") && !labels.get(i).startsWith("λ")) {
                reassigned = i;
                break;
            } // if
        } // for
        assertThat(labels.subList(0, reassigned)).as(context).allMatch(l -> l.equals("null") || l.equals(PLUS_ONE));
        assertThat(labels.subList(reassigned, labels.size())).as(context).noneMatch(l -> l.startsWith("λ"));
    }

    /**
     * S4: Cell's static initializer runs inside the inspection call. The trace completes, and F's text appears only
     * while F holds the initializer's object; with the event loop handling the watchpoint during the call, it does.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void s4StaticLambdaInitializedInsideInspectionIsShownOnlyOnItsObject(TraceFormat format) {
        TraceOutcome outcome = trace(S4, format, InspectionPolicy.TRUSTED);
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("3" + System.lineSeparator());
        List<String> labels = cellF(traceJson(outcome), format);
        assertInitializerTextOnlyOnItsObject(labels, format + ": " + labels);
        assertThat(labels).as(format + ": " + labels).contains(PLUS_ONE);
    }

    /**
     * More than 10,000 watchpoint events raised inside one inspection call. Selected breakpoints keep Cell's static
     * block free of breakpoint stops, so only the watchpoint events can hold the call.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void moreWatchpointEventsThanJdiQueuesDuringOneCallDoNotStall(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(OVERLOAD).format(format).accumulate(true)
                .breakpoints(List.of(String.valueOf(lineOf("// A")), String.valueOf(lineOf("/*USE*/"))))
                .inspection(InspectionPolicy.TRUSTED).limits(DEADLINE).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("3" + System.lineSeparator());
        List<String> labels = cellF(traceJson(outcome), format);
        assertInitializerTextOnlyOnItsObject(labels, format + ": " + labels);
    }

    /**
     * Control for the over-threshold edge: the same prepared Cell with a short static block. A stall in the
     * over-threshold case but not here is caused by the number of watchpoint events, not by class preparation.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aFewWatchpointEventsDuringOneCallOnAPreparedClassDoNotStall(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(OVERLOAD.replace("20_000", "20")).format(format)
                .accumulate(true)
                .breakpoints(List.of(String.valueOf(lineOf("// A")), String.valueOf(lineOf("/*USE*/"))))
                .inspection(InspectionPolicy.TRUSTED).limits(DEADLINE).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("3" + System.lineSeparator());
    }

    /**
     * S5: multithread capture, which supports only the modern format, inspects fields only, so entrySet is never
     * called and main loads Cell; the trace completes even when trusted inspection is requested.
     */
    @Test
    void s5MultithreadCaptureCompletes() {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(S2).format(TraceFormat.MODERN).chronological(true)
                .multithread(true).inspection(InspectionPolicy.TRUSTED).limits(DEADLINE).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("11" + System.lineSeparator());
        assertThat(lines(traceJson(outcome), TraceFormat.MODERN)).contains(lineOf("// CELL"));
    }

    private static JsonObject job(String id, String source, String format) {
        JsonObject job = StaticScopeIntegrationTest.job(id, source, format);
        job.addProperty("inspection", "TRUSTED");
        JsonObject limits = new JsonObject();
        limits.addProperty("timeoutMillis", DEADLINE.timeoutMillis());
        job.add("limits", limits);
        return job;
    }

    /**
     * S1 and S6 on one reused batch guest: S1 in both formats, an unrelated job, then S2 and S4. Every job completes
     * on the same guest, and S2's steps match the dedicated FIELDS trace in which main loads Cell itself.
     */
    @Test
    @Timeout(400)
    void s6ConsecutiveJobsOnAReusedGuest() throws Exception {
        List<JsonObject> jobs = List.of(job("s1-modern", S1, "modern"), job("s1-pytutor", S1, "pytutor"),
                job("unrelated", UNRELATED, "modern"), job("s2", S2, "modern"), job("s4", S4, "pytutor"),
                job("s1-again", S1, "modern"));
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
        TraceFormat[] formats = { TraceFormat.MODERN, TraceFormat.PYTUTOR, TraceFormat.MODERN, TraceFormat.MODERN,
            TraceFormat.PYTUTOR, TraceFormat.MODERN };
        List<String> stdout = new ArrayList<>();
        for (int i = 0; i < traces.size(); i++) {
            JsonArray steps = StaticScopeIntegrationTest.steps(traces.get(i), formats[i]);
            stdout.add(steps.get(steps.size() - 1).getAsJsonObject().get("stdout").getAsString().strip());
        } // for
        assertThat(stdout).containsExactly("2", "2", "3", "11", "3", "2");

        assertBoxIsAMap(traces.get(0), TraceFormat.MODERN, "s1-modern");
        assertBoxIsAMap(traces.get(1), TraceFormat.PYTUTOR, "s1-pytutor");
        assertThat(lines(traces.get(0), TraceFormat.MODERN)).as("s1 again")
                .isEqualTo(lines(traces.get(5), TraceFormat.MODERN));
        assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(2), TraceFormat.MODERN))
                .as("the unrelated job lists only its own statics").containsExactly("Main.total=3");

        TraceOutcome fields = trace(S2, TraceFormat.MODERN, InspectionPolicy.FIELDS);
        assertThat(fields.complete()).as(fields.json()).isTrue();
        List<Integer> expected = lines(traceJson(fields), TraceFormat.MODERN);
        assertThat(expected).contains(lineOf("// CELL"));
        assertThat(lines(traces.get(3), TraceFormat.MODERN)).as("s2 on the reused guest").isEqualTo(expected);

        List<String> labels = cellF(traces.get(4), TraceFormat.PYTUTOR);
        assertInitializerTextOnlyOnItsObject(labels, "s4 batch: " + labels);
        assertThat(labels).as("s4 batch: " + labels).contains(PLUS_ONE);
    }
}
