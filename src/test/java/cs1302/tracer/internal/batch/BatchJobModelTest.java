package cs1302.tracer.internal.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceResult;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TypeStyle;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for batch job models and envelopes.
 */
class BatchJobModelTest {

    @Test
    @DisplayName("BatchJobRequest defaults format and limits when null")
    void testRequestDefaults() {
        BatchJobRequest req = new BatchJobRequest("id-1", "class A {}", null, null, null, null, null, null, null, null,
                null, null, null);
        assertThat(req.id()).isEqualTo("id-1");
        assertThat(req.source()).isEqualTo("class A {}");
        assertThat(req.resolveFormat()).isEqualTo(TraceFormat.PYTUTOR);
        assertThat(req.resolveTypeStyle()).isEqualTo(TypeStyle.FQN);
        assertThat(req.resolveLimits()).isEqualTo(TraceLimits.unlimited());

        BatchJobRequest instrReq = new BatchJobRequest("id-instr", "class A {}", null, null, null, null, null, null,
                null, null, null, TraceLimits.instructorDefaults(), null);
        assertThat(instrReq.resolveLimits()).isEqualTo(TraceLimits.instructorDefaults());
    } // testRequestDefaults

    @Test
    @DisplayName("BatchJobRequest resolves explicit modern format and simple style")
    void testRequestExplicitValues() {
        TraceLimits limits = TraceLimits.instructorDefaults();
        BatchJobRequest req = new BatchJobRequest("id-2", "class B {}", "modern", "input", List.of("5"), true, true,
                true, true, true, "simple", limits, InspectionPolicy.FIELDS);
        assertThat(req.resolveFormat()).isEqualTo(TraceFormat.MODERN);
        assertThat(req.resolveTypeStyle()).isEqualTo(TypeStyle.SIMPLE);

        BatchJobRequest blankReq = new BatchJobRequest("id-blank", "class C {}", "   ", null, null, null, null, null,
                null, null, "   ", null, null);
        assertThat(blankReq.resolveFormat()).isEqualTo(TraceFormat.PYTUTOR);
        assertThat(blankReq.resolveTypeStyle()).isEqualTo(TypeStyle.FQN);

        BatchJobRequest pytutorFqnReq = new BatchJobRequest("id-pytutor", "class D {}", "pytutor", null, null, null,
                null, null, null, null, "fqn", null, null);
        assertThat(pytutorFqnReq.resolveFormat()).isEqualTo(TraceFormat.PYTUTOR);
        assertThat(pytutorFqnReq.resolveTypeStyle()).isEqualTo(TypeStyle.FQN);

        BatchJobRequest invalidFmtReq = new BatchJobRequest("id-inv-fmt", "class E {}", "invalid-format", null, null,
                null, null, null, null, null, null, null, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(invalidFmtReq::resolveFormat)
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported trace format");

        BatchJobRequest invalidTsReq = new BatchJobRequest("id-inv-ts", "class F {}", null, null, null, null, null,
                null, null, null, "invalid-style", null, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(invalidTsReq::resolveTypeStyle)
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported type style");
        assertThat(req.resolveLimits()).isEqualTo(limits);
        assertThat(req.stdin()).isEqualTo("input");
        assertThat(req.breakpoints()).containsExactly("5");
        assertThat(req.allBreakpoints()).isTrue();
        assertThat(req.accumulateBreakpoints()).isTrue();
        assertThat(req.removeMainArgs()).isTrue();
        assertThat(req.inlineStrings()).isTrue();
        assertThat(req.removeMethodThis()).isTrue();
        assertThat(req.inspection()).isEqualTo(InspectionPolicy.FIELDS);
    } // testRequestExplicitValues

    @Test
    @DisplayName("BatchJobResponse and TraceResult factories")
    void testResponseAndTraceResultFactories() {
        TraceResult failed = TraceResult.failed("pytutor", "compile", "Syntax error");
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.stopReason()).isEqualTo("compile_error");
        assertThat(failed.phase()).isEqualTo("compile");
        assertThat(failed.complete()).isFalse();
        assertThat(failed.diagnostics()).contains("Syntax error");
        assertThat(failed.limits()).isEqualTo(TraceLimits.unlimited());

        TraceLimits customLimits = TraceLimits.instructorDefaults();
        TraceResult failedWithLimits = TraceResult.failed("modern", "validation", "Invalid config", customLimits);
        assertThat(failedWithLimits.limits()).isEqualTo(customLimits);

        TraceResult failedWithNullLimits = TraceResult.failed("modern", "validation", "Invalid config", null);
        assertThat(failedWithNullLimits.limits()).isEqualTo(TraceLimits.unlimited());

        TraceResult stopped = TraceResult.stopped("modern", "step_limit", "Too many steps");
        assertThat(stopped.status()).isEqualTo("stopped");
        assertThat(stopped.stopReason()).isEqualTo("step_limit");
        assertThat(stopped.complete()).isFalse();
        assertThat(stopped.limits()).isEqualTo(TraceLimits.unlimited());

        TraceResult stoppedWithLimits = TraceResult.stopped("pytutor", "interrupted", "Worker interrupted",
                customLimits);
        assertThat(stoppedWithLimits.limits()).isEqualTo(customLimits);

        TraceResult stoppedWithNullLimits = TraceResult.stopped("pytutor", "interrupted", "Worker interrupted", null);
        assertThat(stoppedWithNullLimits.limits()).isEqualTo(TraceLimits.unlimited());

        BatchJobResponse resp = new BatchJobResponse("req-99", failed);
        assertThat(resp.id()).isEqualTo("req-99");
        assertThat(resp.result()).isSameAs(failed);

        TraceResult nullArgs = new TraceResult(1, "modern", "completed", null, "serialize", true, null,
                TraceLimits.unlimited(), null, Map.of(), List.of(), "", "");
        assertThat(nullArgs.args()).isEmpty();
        TraceResult withArgs = TraceResult.failed("modern", "validation", "bad", customLimits, List.of("Ada"));
        assertThat(withArgs.args()).containsExactly("Ada");
    } // testResponseAndTraceResultFactories

    @Test
    @DisplayName("BatchJobRequest parses args strictly and rejects null or non-string entries")
    void testBatchRequestArgsParsingAndValidation() {
        Gson gson = new Gson();
        BatchJobRequest omitted = gson.fromJson("{\"id\":\"a\",\"source\":\"class A {}\"}", BatchJobRequest.class);
        assertThat(omitted.args()).isNull();
        assertThat(omitted.resolveArgs()).isEmpty();

        BatchJobRequest nullArgs = gson.fromJson("{\"id\":\"b\",\"source\":\"class A {}\",\"args\":null}",
                BatchJobRequest.class);
        assertThat(nullArgs.args()).isNull();
        assertThat(nullArgs.resolveArgs()).isEmpty();

        BatchJobRequest emptyArgs = gson.fromJson("{\"id\":\"c\",\"source\":\"class A {}\",\"args\":[]}",
                BatchJobRequest.class);
        assertThat(emptyArgs.resolveArgs()).isEmpty();

        BatchJobRequest valid = gson.fromJson(
                "{\"id\":\"d\",\"source\":\"class A {}\",\"args\":[\"Ada\",\"two words\",\"\"]}",
                BatchJobRequest.class);
        assertThat(valid.resolveArgs()).containsExactly("Ada", "two words", "");
        assertThat(valid.toBuilder().build().resolveArgs()).containsExactly("Ada", "two words", "");
        assertThat(BatchJobRequest.builder().args(null).build().args()).isNull();
        assertThat(BatchJobRequest.builder().args(Arrays.asList("a", null)).build().args())
                .containsExactly("a", null);

        BatchJobRequest withNullEntry = gson.fromJson(
                "{\"id\":\"e\",\"source\":\"class A {}\",\"args\":[\"Ada\",null]}", BatchJobRequest.class);
        assertThatThrownBy(withNullEntry::resolveArgs)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("args entries cannot be null");

        for (String bad : List.of(
                "{\"id\":\"f\",\"source\":\"class A {}\",\"args\":[123]}",
                "{\"id\":\"g\",\"source\":\"class A {}\",\"args\":[true]}",
                "{\"id\":\"h\",\"source\":\"class A {}\",\"args\":[{}]}",
                "{\"id\":\"i\",\"source\":\"class A {}\",\"args\":\"not-an-array\"}")) {
            assertThatThrownBy(() -> gson.fromJson(bad, BatchJobRequest.class))
                    .isInstanceOf(JsonParseException.class);
        }
    } // testBatchRequestArgsParsingAndValidation

    @Test
    @DisplayName("Batch service forwards args on reusable and dedicated guests, isolates consecutive jobs, and rejects bad args")
    void testBatchServiceArgsEndToEnd() throws Exception {
        String echo = """
                public class Echo {
                    public static void main(String[] args) {
                        StringBuilder sb = new StringBuilder();
                        for (String a : args) {
                            sb.append(a.length()).append(':').append(a);
                        }
                        System.out.print(sb.toString());
                    }
                }
                """;
        List<String> tricky = List.of("two words", "", "plain", "tab\there", "say \"hi\"", "-v", "back\\slash");
        Gson gson = new Gson();
        String ndjson = String.join("\n",
                gson.toJson(Map.of("id", "job1", "source", echo, "format", "modern", "args", tricky)),
                gson.toJson(Map.of("id", "job2", "source", echo, "format", "modern")),
                gson.toJson(Map.of("id", "job3", "source", echo, "format", "pytutor", "args", List.of("Ada"))),
                gson.toJson(Map.of("id", "job4", "source", echo, "format", "modern", "multithread", true,
                        "args", List.of("mt-arg"))),
                gson.toJson(Map.of("id", "job5", "source", "public class Broken { !!! }", "format", "modern",
                        "args", List.of("kept-on-compile-error"))),
                "{\"id\":\"job6\",\"source\":\"class A {}\",\"args\":[\"Ada\",null]}",
                "{\"id\":\"job7\",\"source\":\"class A {}\",\"args\":[123]}") + "\n";

        StringWriter writer = new StringWriter();
        try (BatchTraceService service = new BatchTraceService(1, 100, 8, false)) {
            service.processStream(new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)), writer);
        }
        String[] lines = writer.toString().strip().split("\n");
        assertThat(lines).hasSize(7);

        // Job 1: tricky args on reusable guest
        JsonObject r1 = JsonParser.parseString(lines[0]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r1.get("status").getAsString()).isEqualTo("completed");
        assertThat(r1.get("stdout").getAsString())
                .isEqualTo(cs1302.tracer.internal.guest.GuestHarness.encodeArgs(tricky));
        assertThat(r1.getAsJsonArray("args")).hasSize(tricky.size());
        assertThat(r1.getAsJsonObject("trace").getAsJsonArray("args")).isEqualTo(r1.getAsJsonArray("args"));

        // Job 2: consecutive job with omitted args on same reusable guest sees args.length == 0
        JsonObject r2 = JsonParser.parseString(lines[1]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r2.get("status").getAsString()).isEqualTo("completed");
        assertThat(r2.get("stdout").getAsString()).isEmpty();
        assertThat(r2.getAsJsonArray("args")).isEmpty();
        assertThat(r2.getAsJsonObject("trace").getAsJsonArray("args")).isEmpty();

        // Job 3: pytutor format echoes args
        JsonObject r3 = JsonParser.parseString(lines[2]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r3.get("status").getAsString()).isEqualTo("completed");
        assertThat(r3.get("stdout").getAsString()).isEqualTo("3:Ada");
        assertThat(r3.getAsJsonArray("args").get(0).getAsString()).isEqualTo("Ada");
        assertThat(r3.getAsJsonObject("trace").getAsJsonArray("args").get(0).getAsString()).isEqualTo("Ada");

        // Job 4: multithread (dedicated guest) forwards args
        JsonObject r4 = JsonParser.parseString(lines[3]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r4.get("status").getAsString()).isEqualTo("completed");
        assertThat(r4.get("stdout").getAsString()).isEqualTo("6:mt-arg");
        assertThat(r4.getAsJsonArray("args").get(0).getAsString()).isEqualTo("mt-arg");

        // Job 5: compile_error envelope has trace: null and still echoes args
        JsonObject r5 = JsonParser.parseString(lines[4]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r5.get("status").getAsString()).isEqualTo("failed");
        assertThat(r5.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(r5.get("trace").isJsonNull()).isTrue();
        assertThat(r5.getAsJsonArray("args").get(0).getAsString()).isEqualTo("kept-on-compile-error");

        // Job 6: null element fails validation while preserving correlation id
        JsonObject j6 = JsonParser.parseString(lines[5]).getAsJsonObject();
        assertThat(j6.get("id").getAsString()).isEqualTo("job6");
        assertThat(j6.getAsJsonObject("result").get("status").getAsString()).isEqualTo("failed");
        assertThat(j6.getAsJsonObject("result").get("stopReason").getAsString()).isEqualTo("validation_error");

        // Job 7: non-string element fails parse without coercing number to string
        JsonObject j7 = JsonParser.parseString(lines[6]).getAsJsonObject();
        assertThat(j7.getAsJsonObject("result").get("status").getAsString()).isEqualTo("failed");
        assertThat(j7.getAsJsonObject("result").get("stopReason").getAsString()).isEqualTo("parse_error");
    } // testBatchServiceArgsEndToEnd

    @Test
    @DisplayName("BatchTraceWorker handles null args list directly")
    void testBatchTraceWorkerNullArgsList() {
        try (BatchTraceWorker worker = new BatchTraceWorker(1)) {
            var job = cs1302.tracer.internal.execution.TraceJob.resolve(
                    cs1302.tracer.internal.execution.TraceJob.Profile.NDJSON, TraceFormat.MODERN, TypeStyle.FQN,
                    TraceLimits.unlimited(), InspectionPolicy.FIELDS, List.of(), false, false, false,
                    false, false, false, false);
            TraceResult result = worker.execute(
                    "public class Main { public static void main(String[] args) { System.out.print(args.length); } }",
                    "", null, job);
            assertThat(result.complete()).isTrue();
            assertThat(result.stdout()).isEqualTo("0");
            assertThat(result.args()).isEmpty();
        }
    } // testBatchTraceWorkerNullArgsList
} // BatchJobModelTest
