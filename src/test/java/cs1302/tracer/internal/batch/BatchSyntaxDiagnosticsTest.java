package cs1302.tracer.internal.batch;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Regression coverage for #101: batch jobs report unparseable sources as javac or by location. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BatchSyntaxDiagnosticsTest {

    private static final String TWO = """
            package app;

            public class Two {
                public static void main(String[] args) {
                    int x = 1
                    String s = "a" + ;
                    System.out.println(x + s);
                }
            }
            """;

    private static final String LOCAL_ENUM = """
            public class Local {
                public static void main(String[] args) {
                    enum Color { RED, GREEN }
                    System.out.println(Color.GREEN);
                }
            }
            """;

    private static final String GOOD = """
            public class Good {
                public static void main(String[] args) {
                    System.out.println("after");
                }
            }
            """;

    @Test
    void reusableWorkerReportsEachSourceFailureAndThenTraces() throws Exception {
        String input = String.join("\n", request("single", TWO, "pytutor"),
                request("bundle", "// --- src/app/Two.java ---\n" + TWO, "modern"),
                request("javac-only", LOCAL_ENUM, "modern"), request("good", GOOD, "pytutor")) + "\n";
        StringWriter output = new StringWriter();
        try (BatchTraceService service = new BatchTraceService(1, 10)) {
            service.processStream(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output);
        } // try
        List<JsonObject> results = output.toString().strip().lines()
                .map(line -> JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("result")).toList();
        assertThat(results).hasSize(4);
        String compilationFailed = "java.lang.IllegalArgumentException: Compilation of provided Java source code"
                + " failed with the following messages:\n";
        assertThat(failure(results.get(0))).startsWith(compilationFailed + "app/Two.java:5: error: ")
                .contains("app/Two.java:6: error: ").doesNotContain("Problem stacktrace", "expected one of");
        assertThat(failure(results.get(1))).startsWith(compilationFailed + "src/app/Two.java:5: error: ")
                .contains("src/app/Two.java:6: error: ").doesNotContain("Problem stacktrace", "expected one of");
        assertThat(failure(results.get(2))).isEqualTo("java.lang.IllegalArgumentException: Source analysis rejects"
                + " Java source that javac's parser accepts:\nLocal.java:3:14: error: Parse error. Found \"{\"");
        assertThat(results.get(3).get("status").getAsString()).isEqualTo("completed");
        assertThat(results.get(3).get("stdout").getAsString()).isEqualTo("after\n");
    } // reusableWorkerReportsEachSourceFailureAndThenTraces

    /**
     * Checks a failed preparation and returns its failure diagnostic.
     *
     * @param result Batch result.
     * @return The diagnostic describing the failure.
     */
    private static String failure(JsonObject result) {
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("compile");
        assertThat(result.get("trace").isJsonNull()).isTrue();
        return result.getAsJsonArray("diagnostics").asList().stream().map(JsonElement::getAsString)
                .filter(diagnostic -> diagnostic.startsWith("java.lang.IllegalArgumentException: ")).findFirst()
                .orElseThrow();
    } // failure

    private static String request(String id, String source, String format) {
        JsonObject request = new JsonObject();
        request.addProperty("id", id);
        request.addProperty("source", source);
        request.addProperty("allBreakpoints", true);
        request.addProperty("format", format);
        return request.toString();
    } // request

} // BatchSyntaxDiagnosticsTest
