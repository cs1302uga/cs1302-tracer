package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Exercises batched JDWP field and array reads against a real guest. */
class BatchedReadIntegrationTest {

    /**
     * Field-only inspection reads every field of a live {@code Scanner} and its buffers through real JDI batch reads.
     * Request counts are pinned by {@code HeapInspectionTest}; this test checks batched values of a JDK object graph:
     * a primitive field and two references that must resolve to captured heap objects. Locally on JDK 21, per-element
     * reads made this trace take about 7 s of the 10-second default deadline; batched reads take about 1.5 s,
     * including compilation.
     */
    @Test
    void fieldInspectionCapturesLiveScannerWithinDefaultLimits() {
        String source = """
                import java.util.Scanner;
                public class Main {
                    public static void main(String[] args) {
                        Scanner in = new Scanner(System.in);
                        int total = 0;
                        for (int i = 0; i < 3; i++) {
                            total += i;
                        }
                        System.out.println(total);
                    }
                }
                """;
        var outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).chronological(true)
                .inspection(InspectionPolicy.FIELDS).build());
        assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
        JsonObject heap = JavaTimeIntegrationTest.lastHeap(JsonParser.parseString(outcome.traceJson()).getAsJsonObject(),
                TraceFormat.MODERN);
        assertThat(JavaTimeIntegrationTest.objects(heap, TraceFormat.MODERN, "java.util.Scanner")).singleElement()
                .satisfies(fields -> {
                    // No input is read, so the cursor is still zero and both buffers are live heap objects.
                    assertThat(fields.get("position").getAsInt()).isZero();
                    for (String buffer : new String[] { "buf", "source" }) {
                        assertThat(heap.has(JavaTimeIntegrationTest.ref(fields.get(buffer), TraceFormat.MODERN)))
                                .as(buffer).isTrue();
                    }
                });
    }

    @ParameterizedTest
    @EnumSource(InspectionPolicy.class)
    void arraysSpanningReadChunksKeepEveryElementInOrder(InspectionPolicy inspection) {
        int chunk = HeapInspection.ARRAY_READ_CHUNK;
        String source = """
                public class Main {
                    static int[] numbers;
                    static Object[] marks;
                    public static void main(String[] args) {
                        numbers = new int[%d];
                        for (int i = 0; i < numbers.length; i++) {
                            numbers[i] = i * 3;
                        }
                        marks = new Object[%d];
                        marks[%d] = numbers;
                        marks[%d] = marks;
                        System.out.println(numbers.length + marks.length);
                    }
                }
                """.formatted(2 * chunk + 7, chunk + 1, chunk - 1, chunk);
        var outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).inspection(inspection)
                .build());
        assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
        JsonObject trace = JsonParser.parseString(outcome.traceJson()).getAsJsonObject();
        JsonObject heap = JavaTimeIntegrationTest.lastHeap(trace, TraceFormat.MODERN);
        var statics = trace.getAsJsonArray("steps").asList().getLast().getAsJsonObject().getAsJsonArray("statics")
                .asList().stream().map(value -> value.getAsJsonObject()).toList();
        String numbersId = statics.stream().filter(value -> value.get("name").getAsString().equals("Main.numbers"))
                .findFirst().orElseThrow().getAsJsonObject("value").get("ref").getAsString();
        String marksId = statics.stream().filter(value -> value.get("name").getAsString().equals("Main.marks"))
                .findFirst().orElseThrow().getAsJsonObject("value").get("ref").getAsString();

        var numbers = heap.getAsJsonObject(numbersId).getAsJsonArray("elements");
        assertThat(numbers).hasSize(2 * chunk + 7);
        for (int i = 0; i < numbers.size(); i++) {
            assertThat(numbers.get(i).getAsInt()).as("numbers[%d]", i).isEqualTo(i * 3);
        }
        var marks = heap.getAsJsonObject(marksId).getAsJsonArray("elements");
        assertThat(marks).hasSize(chunk + 1);
        assertThat(marks.get(chunk - 2).isJsonNull()).isTrue();
        assertThat(JavaTimeIntegrationTest.ref(marks.get(chunk - 1), TraceFormat.MODERN)).isEqualTo(numbersId);
        assertThat(JavaTimeIntegrationTest.ref(marks.get(chunk), TraceFormat.MODERN)).isEqualTo(marksId);
    }
}
