package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Traces a main declared in a static nested class through the CLI's dedicated guest (issue #87). */
@DisplayName("Nested main through the CLI")
class NestedMainCliTest {

    /**
     * Builds the issue's reproduction with the closing brace of main on line 7 in both variants.
     *
     * @param firstLine The package declaration, or a comment for the default package.
     * @return The program source.
     */
    static String nestedMainSource(String firstLine) {
        return firstLine + """

                public class Outer {
                    static class Inner {
                        public static void main(String[] args) {
                            int x = 5;
                            System.out.println(x);
                        }
                    }
                }
                """;
    } // nestedMainSource

    @ParameterizedTest(name = "{0}, multithread={1}")
    @CsvSource({ "'package cs1302.demo;', false", "'package cs1302.demo;', true", "'// default package', false",
        "'// default package', true" })
    @DisplayName("launches the binary name and captures the main-exit snapshot")
    void tracesNestedMainToMainExit(String firstLine, boolean multithread) {
        List<String> options = new ArrayList<>(List.of("-f=modern", "--result-envelope", "--timeout-ms=30000"));
        if (multithread) {
            options.add("--multithread");
        } // if
        String output = AppTest.executeCommand(App.Trace::new, nestedMainSource(firstLine),
                options.toArray(String[]::new)).orElseThrow();
        JsonObject envelope = JsonParser.parseString(output).getAsJsonObject();
        assertThat(envelope.get("status").getAsString()).as(output).isEqualTo("completed");
        assertThat(envelope.get("complete").getAsBoolean()).isTrue();
        assertThat(envelope.get("stdout").getAsString()).isEqualTo("5" + System.lineSeparator());
        JsonArray steps = envelope.getAsJsonObject("trace").getAsJsonArray("steps");
        JsonObject exit;
        if (multithread) {
            // Chronological multithread capture marks the main-exit snapshot among its thread events.
            List<JsonObject> exits = steps.asList().stream().map(step -> step.getAsJsonObject())
                    .filter(step -> step.get("event").getAsString().equals("main_exit")).toList();
            assertThat(exits).hasSize(1);
            exit = exits.getFirst();
        } else {
            // Default single-thread capture keeps only the main-exit snapshot.
            assertThat(steps).hasSize(1);
            exit = steps.get(0).getAsJsonObject();
        } // if
        assertThat(exit.get("line").getAsInt()).isEqualTo(7);
        assertThat(exit.get("method").getAsString()).isEqualTo("main");
        assertThat(exit.get("stdout").getAsString()).isEqualTo("5" + System.lineSeparator());
    } // tracesNestedMainToMainExit
} // NestedMainCliTest
