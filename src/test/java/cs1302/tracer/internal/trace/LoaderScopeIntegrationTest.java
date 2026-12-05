package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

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
 * Real-guest tests for job class-loader scope: when guest code defines a submitted class again in its own class
 * loader, only the job's own definitions are captured, stopped at, and recognized as the {@code main} exit. The
 * single-stack Java API runs on the persistent guest, which already scoped capture this way; multithread jobs run on
 * a dedicated guest. The committed {@code loader_scope_*} fixtures cover the CLI, which always uses a dedicated guest.
 */
@Timeout(180)
class LoaderScopeIntegrationTest {

    /** Shared with the committed {@code loader_scope_*} fixtures. */
    private static final String SOURCE = readSource();

    /** Line of {@code Counter}'s static initializer output statement. */
    private static final int COUNTER_INIT_LINE = 25;

    private static final List<String> EXPECTED = List.of("Counter.value=7");

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/LoaderScope.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    }

    /** Counts steps with the given event, at the given line unless it is negative. */
    private static long count(JsonObject trace, TraceFormat format, String event, int line) {
        List<JsonElement> steps = new ArrayList<>();
        StaticScopeIntegrationTest.steps(trace, format).forEach(steps::add);
        return steps.stream().map(JsonElement::getAsJsonObject)
                .filter(step -> step.get("event").getAsString().equals(event))
                .filter(step -> line < 0 || step.get("line").getAsInt() == line).count();
    }

    /** Checks one chronological trace of the shared source; {@code allRecords} rejects duplicate names in any step. */
    private static void assertJobScope(JsonObject trace, TraceFormat format) {
        StaticScopeIntegrationTest.allRecords(trace, format);
        assertThat(StaticScopeIntegrationTest.lastRecords(trace, format)).containsExactlyElementsOf(EXPECTED);
        assertThat(count(trace, format, "step_line", COUNTER_INIT_LINE)).as("the foreign copy gets no breakpoints")
                .isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void persistentGuestCapturesOnlyTheJobLoader(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo(String.join(System.lineSeparator(), "init 1", "init 1", "7", ""));
        assertJobScope(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(), format);
    }

    @Test
    void dedicatedMultithreadGuestCapturesOnlyTheJobLoader() {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(TraceFormat.MODERN)
                .multithread(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        assertJobScope(trace, TraceFormat.MODERN);
        assertThat(count(trace, TraceFormat.MODERN, "main_exit", -1)).as("only the job's main exit counts")
                .isEqualTo(1);
    }

    @Test
    void reusedBatchGuestAndMultithreadJobCaptureOnlyTheJobLoader() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        jobs.add(StaticScopeIntegrationTest.job("loader-modern", SOURCE, "modern"));
        jobs.add(StaticScopeIntegrationTest.job("loader-pytutor", SOURCE, "pytutor"));
        jobs.add(StaticScopeIntegrationTest.job("other",
                Files.readString(Path.of("examples/regression/sources/StaticScope.java")), "modern"));
        jobs.add(StaticScopeIntegrationTest.job("loader-modern-again", SOURCE, "modern"));
        jobs.add(StaticScopeIntegrationTest.job("loader-pytutor-again", SOURCE, "pytutor"));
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
            assertJobScope(traces.get(i), formats[i]);
            assertThat(StaticScopeIntegrationTest.allRecords(traces.get(i + 3), formats[i]))
                    .as("later job on the reused guest")
                    .isEqualTo(StaticScopeIntegrationTest.allRecords(traces.get(i), formats[i]));
        } // for
        assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(2), TraceFormat.MODERN))
                .as("an unrelated job between them keeps its own scope").noneMatch(record -> record.startsWith("Counter"));
        assertJobScope(traces.get(5), TraceFormat.MODERN);
        assertThat(count(traces.get(5), TraceFormat.MODERN, "main_exit", -1)).as("multithread main exit")
                .isEqualTo(1);
    }
}
