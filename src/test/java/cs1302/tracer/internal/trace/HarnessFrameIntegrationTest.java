package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Checks reusable-guest call stacks around the harness's main-class initialization. */
class HarnessFrameIntegrationTest {
    private static final String SOURCE = """
            public class Main {
                static int[] seeds = build();
                static int[] build() {
                    int[] values = {1, 2};
                    return values;
                }
                public static void main(String[] args) throws Exception {
                    Class.forName("Lazy");
                    System.out.println(seeds.length + Lazy.value);
                }
            }
            class Lazy {
                static int value = compute();
                static int compute() {
                    return 3;
                }
            }
            """;

    private static List<String> methods(JsonObject step) {
        return step.getAsJsonArray("callStack").asList().stream()
                .map(frame -> frame.getAsJsonObject().get("methodName").getAsString()).toList();
    }

    private static List<String> files(JsonObject step) {
        return step.getAsJsonArray("callStack").asList().stream().map(JsonElement::getAsJsonObject)
                .map(frame -> frame.has("file") && !frame.get("file").isJsonNull() ? frame.get("file").getAsString()
                        : "")
                .toList();
    }

    private static List<JsonObject> steps(String source, InspectionPolicy inspection) {
        var outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).chronological(true)
                .inspection(inspection).build());
        assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
        return JsonParser.parseString(outcome.traceJson()).getAsJsonObject().getAsJsonArray("steps").asList()
                .stream().map(JsonElement::getAsJsonObject).toList();
    }

    /**
     * Main's static initializer runs inside the harness's {@code Class.forName}. Before those JDK frames were hidden,
     * field-only inspection walked the job class loader they expose and stopped at the element limit.
     */
    @ParameterizedTest
    @EnumSource(InspectionPolicy.class)
    void harnessInitializationFramesAreHidden(InspectionPolicy inspection) {
        String source = """
                public class Main {
                    static int[] seeds = build();
                    static int[] build() {
                        int[] values = {1, 2};
                        return values;
                    }
                    public static void main(String[] args) {
                        System.out.println(seeds.length);
                    }
                }
                """;
        var initialization = steps(source, inspection).stream().filter(step -> step.get("line").getAsInt() <= 5)
                .toList();
        assertThat(initialization).isNotEmpty().allSatisfy(step -> {
            assertThat(methods(step)).first().isEqualTo("<clinit>");
            assertThat(files(step)).containsOnly("Main.java");
        });
        assertThat(initialization).anySatisfy(step -> assertThat(methods(step)).containsExactly("<clinit>", "build"));
    }

    /**
     * The harness prints an uncaught exception with {@code printStackTrace}, which can run submitted overrides such as
     * {@code getMessage}. Those JDK callers are not part of loading or starting the job, so they stay visible.
     */
    @Test
    void uncaughtExceptionReportingKeepsJdkCallersOfSubmittedOverrides() {
        String source = """
                public class Main {
                    public static void main(String[] args) {
                        throw new Boom();
                    }
                }
                class Boom extends RuntimeException {
                    @Override
                    public String getMessage() {
                        String message = "boom";
                        return message;
                    }
                }
                """;
        var outcome = Tracer.trace(TraceRequest.builder(source).format(TraceFormat.MODERN).chronological(true)
                .build());
        var override = JsonParser.parseString(outcome.traceJson()).getAsJsonObject().getAsJsonArray("steps").asList()
                .stream().map(JsonElement::getAsJsonObject).filter(step -> step.get("line").getAsInt() >= 9).toList();
        assertThat(override).as(outcome.diagnostics().toString()).isNotEmpty().allSatisfy(step -> {
            assertThat(methods(step)).last().isEqualTo("getMessage");
            assertThat(methods(step)).contains("printStackTrace");
        });
    }

    /** A {@code Class.forName} that submitted code calls keeps its JDK frames between the caller and the initializer. */
    @Test
    void submittedForNameFramesRemainVisible() {
        var lazy = steps(SOURCE, InspectionPolicy.TRUSTED).stream().filter(step -> step.get("line").getAsInt() >= 13)
                .toList();
        assertThat(lazy).isNotEmpty().allSatisfy(step -> {
            assertThat(methods(step)).first().isEqualTo("main");
            assertThat(methods(step)).contains("forName", "<clinit>");
            assertThat(files(step)).contains("java/lang/Class.java");
            assertThat(methods(step).indexOf("forName")).isLessThan(methods(step).indexOf("<clinit>"));
        });
    }
}
