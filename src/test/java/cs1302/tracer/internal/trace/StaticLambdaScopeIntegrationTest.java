package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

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
 * Real-guest tests for static lambda reconstruction: a static field that holds a lambda shows the lambda's source
 * body when it is declared in a top-level or member type of any kind, and a top-level class never borrows the body
 * of a same-named nested class. The persistent guest, reused batch guest, and multithread capture are covered here;
 * the committed {@code static_lambda_scope_*} fixtures cover the CLI.
 */
@Timeout(180)
class StaticLambdaScopeIntegrationTest {

    /** Shared with the committed {@code static_lambda_scope_*} fixtures. */
    private static final String SOURCE = readSource();

    private static String readSource() {
        try {
            return Files.readString(Path.of("examples/regression/sources/StaticLambdaScope.java"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } // try
    }

    private static String lambda(String body) {
        return "λint applyAsInt(int x) {\n    return " + body + ";\n}";
    }

    /** Final statics; only the object and array tags differ between formats. */
    private static List<String> expected(TraceFormat format) {
        String object = format == TraceFormat.MODERN ? "object" : "INSTANCE";
        String array = format == TraceFormat.MODERN ? "array" : "LIST";
        return List.of("StaticLambdaScope$Inner.F=" + lambda("x + 1"), "StaticLambdaScope$Mode.ON=" + object,
                "StaticLambdaScope$Mode.M=" + lambda("x + 4"), "StaticLambdaScope$Mode.$VALUES=" + array,
                "StaticLambdaScope$Ops.G=" + lambda("x + 2"), "StaticLambdaScope$Ops$InOps.H=" + lambda("x + 3"),
                "StaticLambdaScope$Pair.R=" + lambda("x + 5"), "StaticLambdaScope$Tag.A=" + lambda("x + 6"),
                "StaticLambdaScope$Util.F=" + lambda("x - 1"), "TopMode.OFF=" + object,
                "TopMode.N=" + lambda("x + 8"), "TopMode.$VALUES=" + array, "TopOps.T=" + lambda("x + 7"),
                "TopPair.Q=" + lambda("x + 9"), "Util.F=" + object);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void memberTypeStaticLambdasShowTheirSourceBody(TraceFormat format) {
        TraceOutcome outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.json()).isTrue();
        assertThat(outcome.stdout()).isEqualTo("21 24 1" + System.lineSeparator());
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        assertThat(StaticScopeIntegrationTest.lastRecords(trace, format)).containsExactlyElementsOf(expected(format));
    }

    @Test
    void reusedBatchGuestAndMultithreadCaptureReconstructTheSameLambdas() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        jobs.add(StaticScopeIntegrationTest.job("lambdas-modern", SOURCE, "modern"));
        jobs.add(StaticScopeIntegrationTest.job("lambdas-pytutor", SOURCE, "pytutor"));
        jobs.add(StaticScopeIntegrationTest.job("other",
                Files.readString(Path.of("examples/regression/sources/StaticScope.java")), "modern"));
        jobs.add(StaticScopeIntegrationTest.job("lambdas-modern-again", SOURCE, "modern"));
        jobs.add(StaticScopeIntegrationTest.job("lambdas-pytutor-again", SOURCE, "pytutor"));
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
            assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(i), formats[i]))
                    .containsExactlyElementsOf(expected(formats[i]));
            assertThat(StaticScopeIntegrationTest.allRecords(traces.get(i + 3), formats[i]))
                    .as("later job on the reused guest")
                    .isEqualTo(StaticScopeIntegrationTest.allRecords(traces.get(i), formats[i]));
        } // for
        assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(2), TraceFormat.MODERN))
                .as("an unrelated job between them keeps its own scope")
                .noneMatch(record -> record.startsWith("StaticLambdaScope") || record.startsWith("TopOps"));
        assertThat(StaticScopeIntegrationTest.lastRecords(traces.get(5), TraceFormat.MODERN)).as("multithread capture")
                .containsExactlyElementsOf(expected(TraceFormat.MODERN));
    }
}
