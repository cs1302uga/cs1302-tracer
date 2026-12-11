package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FrameIdentityContractTest {

    private static final String VISITS = """
            public class Visits {
                static void visit(int marker) {
                    int value = marker;
                    for (int i = 0; i < 2; i++) {
                        value++;
                    }
                    System.out.println(value);
                }
                public static void main(String[] args) {
                    visit(10);
                    visit(20);
                }
            }
            """;

    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void selectedSnapshotsKeepInvocationIdentityAcrossLinesAndLocalChanges(TraceFormat format) {
        for (String mode : List.of("latest", "accumulated", "chronological")) {
            var outcome = Tracer.trace(TraceRequest.builder(VISITS).format(format)
                    .breakpoints(List.of("5", "7")).accumulate(mode.equals("accumulated"))
                    .chronological(mode.equals("chronological")).build());
            assertThat(outcome.complete()).as("%s %s: %s", format, mode, outcome.diagnostics()).isTrue();
            JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
            JsonArray steps = trace.getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace");
            Map<Integer, Set<Integer>> identities = new HashMap<>();
            Map<Integer, Set<Integer>> lines = new HashMap<>();
            Map<Integer, Set<Integer>> values = new HashMap<>();
            Map<Integer, Integer> counts = new HashMap<>();
            Set<Integer> mainIds = new HashSet<>();
            for (var step : steps) {
                JsonObject snapshot = step.getAsJsonObject();
                JsonArray frames = snapshot.getAsJsonArray(format == TraceFormat.MODERN
                        ? "callStack" : "stack_to_render");
                for (var element : frames) {
                    JsonObject frame = element.getAsJsonObject();
                    int id = frame.get(format == TraceFormat.MODERN ? "callId" : "frame_id").getAsInt();
                    assertThat(id).isNotNegative();
                    if (format == TraceFormat.PYTUTOR) {
                        assertThat(frame.get("unique_hash").getAsString()).isEqualTo(Integer.toString(id));
                    }
                    String method = frame.get(format == TraceFormat.MODERN ? "methodName" : "func_name")
                            .getAsString();
                    if (method.startsWith("main")) {
                        mainIds.add(id);
                    } else if (method.startsWith("visit")) {
                        int marker = local(frame, "marker", format);
                        identities.computeIfAbsent(marker, key -> new HashSet<>()).add(id);
                        lines.computeIfAbsent(marker, key -> new HashSet<>()).add(snapshot.get("line").getAsInt());
                        values.computeIfAbsent(marker, key -> new HashSet<>()).add(local(frame, "value", format));
                        counts.merge(marker, 1, Integer::sum);
                    }
                }
            }
            assertThat(mainIds).containsExactly(0);
            assertThat(identities.keySet()).as(mode).containsExactlyInAnyOrderElementsOf(
                    mode.equals("latest") ? List.of(20) : List.of(10, 20));
            Set<Integer> distinctCalls = new HashSet<>(mainIds);
            identities.forEach((marker, ids) -> {
                assertThat(ids).as("%s %s invocation %s", format, mode, marker).hasSize(1);
                assertThat(distinctCalls.add(ids.iterator().next())).isTrue();
                assertThat(lines.get(marker)).containsExactlyInAnyOrder(5, 7);
                assertThat(values.get(marker)).hasSizeGreaterThanOrEqualTo(2);
                assertThat(counts.get(marker)).isEqualTo(mode.equals("latest") ? 2 : 3);
            });
        }
    }

    private static int local(JsonObject frame, String name, TraceFormat format) {
        if (format == TraceFormat.PYTUTOR) {
            return frame.getAsJsonObject("encoded_locals").get(name).getAsInt();
        }
        return frame.getAsJsonArray("locals").asList().stream().map(element -> element.getAsJsonObject())
                .filter(variable -> variable.get("name").getAsString().equals(name)).findFirst().orElseThrow()
                .get("value").getAsInt();
    }

    @Test
    void exhaustedRangePreservesLiveIdentitiesAndRejectsNewInvocations() {
        FrameCallTracker tracker = new FrameCallTracker(Integer.MAX_VALUE - 1);
        assertThat(tracker.assign(1, 2, List.of(0, 1)))
                .containsExactly(Integer.MAX_VALUE - 1, Integer.MAX_VALUE);
        assertThat(tracker.assign(1, 2, List.of(0, 1)))
                .containsExactly(Integer.MAX_VALUE - 1, Integer.MAX_VALUE);
        // Returning and then calling again at the same depth must not wrap or recycle the old ID.
        assertThat(tracker.assign(1, 1, List.of(0))).containsExactly(Integer.MAX_VALUE - 1);
        assertThatThrownBy(() -> tracker.assign(1, 2, List.of(0, 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("identity range exhausted");
        // Allocation is shared across threads, and a failed attempt must not advance past the guard.
        assertThatThrownBy(() -> tracker.assign(2, 1, List.of(0)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("identity range exhausted");
        assertThat(tracker.assign(1, 1, List.of(0))).containsExactly(Integer.MAX_VALUE - 1);
    }

    @Test
    void zeroIsValidAndNegativeStartingIdentitiesAreRejected() {
        assertThat(new FrameCallTracker().assign(1, 1, List.of(0))).containsExactly(0);
        assertThatThrownBy(() -> new FrameCallTracker(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
