package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import cs1302.tracer.internal.App;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FrameIdentityContractTest {

    private static final String SOURCE = """
            public class ChangingFrames {
                static int twice(int input) {
                    int value = input;
                    value++;
                    return value;
                }
                public static void main(String[] args) {
                    int first = twice(3);
                    int second = twice(3);
                    System.out.println(first + second);
                }
            }
            """;

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void changingLinesLocalsAndStackSizePreserveInvocationIdentity(TraceFormat format, @TempDir Path dir)
            throws Exception {
        assertChangingFrames(sequence(cli(dir, format, "--all-breakpoints"), format), format);
        var outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).chronological(true).build());
        assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
        assertChangingFrames(sequence(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(), format), format);
    }

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void selectedAndAccumulatedSnapshotsKeepIdsAcrossHiddenReturns(TraceFormat format, @TempDir Path dir)
            throws Exception {
        JsonObject chronological = cli(dir, format, "--all-breakpoints", "--breakpoints", "4,5");
        assertChangingFrames(sequence(chronological, format), format);
        JsonObject accumulated = cli(dir, format, "--breakpoints", "4,5", "--accumulate-breakpoints");
        JsonObject latest = cli(dir, format, "--breakpoints", "4,5");
        for (String line : List.of("4", "5")) {
            JsonObject buckets = format == TraceFormat.MODERN ? accumulated.getAsJsonObject("breakpoints")
                    : accumulated;
            JsonArray hits = buckets.getAsJsonArray(line);
            assertThat(hits).hasSize(2);
            List<Integer> ids = new ArrayList<>();
            for (var hit : hits) {
                JsonObject step = format == TraceFormat.MODERN ? hit.getAsJsonObject()
                        : sequence(hit.getAsJsonObject(), format).get(0).getAsJsonObject();
                var frames = stack(step, format);
                assertThat(id(frames.get(0).getAsJsonObject(), format)).isZero();
                ids.add(id(frames.get(1).getAsJsonObject(), format));
            }
            assertThat(ids).containsExactly(1, 2);
            JsonObject retained = format == TraceFormat.MODERN
                    ? latest.getAsJsonObject("breakpoints").getAsJsonObject(line)
                    : sequence(latest.getAsJsonObject(line), format).get(0).getAsJsonObject();
            assertThat(id(stack(retained, format).get(1).getAsJsonObject(), format)).isEqualTo(2);
        }
        for (boolean chronologicalMode : List.of(false, true)) {
            var outcome = Tracer.trace(TraceRequest.builder(SOURCE).format(format).breakpoints(List.of("4", "5"))
                    .chronological(chronologicalMode).accumulate(true).build());
            assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
            var steps = sequence(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(), format);
            assertChangingFrames(steps, format);
        }
    }

    private static void assertChangingFrames(JsonArray steps, TraceFormat format) {
        Map<Integer, Set<Integer>> lines = new HashMap<>();
        Map<Integer, Set<Integer>> values = new HashMap<>();
        Set<Integer> mainIds = new HashSet<>();
        Set<Integer> stackSizes = new HashSet<>();
        for (var element : steps) {
            JsonArray frames = stack(element.getAsJsonObject(), format);
            stackSizes.add(frames.size());
            mainIds.add(id(frames.get(0).getAsJsonObject(), format));
            if (frames.size() == 2) {
                JsonObject frame = frames.get(1).getAsJsonObject();
                int callId = id(frame, format);
                int line = format == TraceFormat.MODERN ? frame.get("line").getAsInt()
                        : Integer.parseInt(frame.get("func_name").getAsString().split(":")[1]);
                lines.computeIfAbsent(callId, key -> new HashSet<>()).add(line);
                Set<Integer> localValues = values.computeIfAbsent(callId, key -> new HashSet<>());
                if (format == TraceFormat.MODERN) {
                    for (var local : frame.getAsJsonArray("locals")) {
                        JsonObject variable = local.getAsJsonObject();
                        if ("value".equals(variable.get("name").getAsString())) {
                            localValues.add(variable.get("value").getAsInt());
                        }
                    }
                } else if (frame.getAsJsonObject("encoded_locals").has("value")) {
                    localValues.add(frame.getAsJsonObject("encoded_locals").get("value").getAsInt());
                }
            }
        }
        assertThat(mainIds).containsExactly(0);
        assertThat(lines.keySet()).containsExactlyInAnyOrder(1, 2);
        for (int callId : lines.keySet()) {
            assertThat(lines.get(callId)).contains(4, 5);
            assertThat(values.get(callId)).containsExactlyInAnyOrder(3, 4);
        }
        // Selected nonchronological API capture need not include a main-exit snapshot.
        assertThat(stackSizes).contains(2);
        if (steps.size() > 4) {
            assertThat(stackSizes).contains(1);
        }
    }

    private static int id(JsonObject frame, TraceFormat format) {
        int value = frame.get(format == TraceFormat.MODERN ? "callId" : "frame_id").getAsInt();
        if (format == TraceFormat.PYTUTOR) {
            assertThat(frame.get("unique_hash").getAsString()).isEqualTo(String.valueOf(value));
        }
        return value;
    }

    private static JsonArray stack(JsonObject step, TraceFormat format) {
        return step.getAsJsonArray(format == TraceFormat.MODERN ? "callStack" : "stack_to_render");
    }

    private static JsonArray sequence(JsonObject trace, TraceFormat format) {
        return trace.getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace");
    }

    private static JsonObject cli(Path dir, TraceFormat format, String... selection) throws Exception {
        Path source = dir.resolve("ChangingFrames.java");
        Files.writeString(source, SOURCE);
        List<String> args = new ArrayList<>(List.of("trace", "-f", format.toString(), "-i", source.toString()));
        args.addAll(List.of(selection));
        PrintStream original = System.out;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            assertThat(App.execute(args.toArray(String[]::new))).isZero();
        } finally {
            System.setOut(original);
        }
        return JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
    }
}
