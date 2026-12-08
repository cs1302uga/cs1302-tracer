package cs1302.tracer.internal.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.TraceClassPath;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Batch dependency syntax retains intent, order, omission, and validation ownership. */
class BatchClassPathEntryTest {

    private final Gson gson = new Gson();

    @Test
    void stringsAreLiteralAndObjectsSelectPatternsWithoutNativeListSplitting() {
        BatchJobRequest request = this.gson.fromJson("""
                {"classPath":["literal*:name.jar", {"root":"libraries", "glob":"**/*.jar"},
                              {"path":"classes", "root":null, "glob":null}],
                 "copyClassPath":true, "followClassPathLinks":true}
                """, BatchJobRequest.class);
        TraceClassPath resolved = request.resolveClassPath();
        assertThat(resolved.entries()).containsExactly(
                new TraceClassPath.PathEntry(Path.of("literal*:name.jar")),
                new TraceClassPath.GlobEntry(Path.of("libraries"), "**/*.jar"),
                new TraceClassPath.PathEntry(Path.of("classes")));
        assertThat(resolved.copy()).isTrue();
        assertThat(resolved.followLinks()).isTrue();
        assertThat(this.gson.fromJson(this.gson.toJson(request), BatchJobRequest.class)).isEqualTo(request);
    }

    @Test
    void omittedAndExplicitFalseRemainDistinctWhileResolvingToDefaults() {
        BatchJobRequest omitted = BatchJobRequest.builder().build();
        BatchJobRequest explicit = omitted.toBuilder().classPath(List.of()).copyClassPath(false)
                .followClassPathLinks(false).build();
        assertThat(omitted.resolveClassPath().entries()).isEmpty();
        assertThat(omitted.resolveClassPath().copy()).isFalse();
        assertThat(omitted.resolveClassPath().followLinks()).isFalse();
        assertThat(this.gson.toJson(omitted)).isEqualTo("{}");
        assertThat(this.gson.toJson(explicit)).contains("\"classPath\":[]", "\"copyClassPath\":false",
                "\"followClassPathLinks\":false");
        assertThat(this.gson.fromJson(this.gson.toJson(explicit), BatchJobRequest.class)).isEqualTo(explicit);
        assertThat(explicit.toBuilder().build()).isEqualTo(explicit);
    }

    @Test
    void builderDetachesSelectionsWhilePreservingNullForDeferredValidation() {
        List<BatchClassPathEntry> selections = new ArrayList<>(Arrays.asList(
                new BatchClassPathEntry("classes", null, null), null));
        BatchJobRequest.Builder builder = BatchJobRequest.builder().classPath(selections);
        selections.clear();
        BatchJobRequest request = builder.build();
        assertThat(request.classPath()).hasSize(2);
        assertThatThrownBy(() -> request.classPath().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(request::resolveClassPath).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be null");
        assertThat(builder.classPath(null).build().classPath()).isNull();
        assertThat(request.toBuilder().classPath(null).copyClassPath(null).followClassPathLinks(null).build())
                .isEqualTo(BatchJobRequest.builder().build());
    }

    @Test
    void invalidSelectionShapesAreJobValidationErrors() {
        for (String json : List.of("{}", "{\"path\":\"a\",\"root\":\"b\"}",
                "{\"path\":\"a\",\"glob\":\"*\"}", "{\"root\":\"b\"}", "{\"glob\":\"*\"}")) {
            BatchClassPathEntry selection = this.gson.fromJson(json, BatchClassPathEntry.class);
            assertThatThrownBy(() -> selection.addTo(TraceClassPath.builder()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("literal path");
        }
    }

    @Test
    void wrongJsonTypesAreParseErrorsInsteadOfCoercedPaths() {
        for (String json : List.of("false", "123", "[]", "{\"path\":12}", "{\"root\":false}",
                "{\"glob\":[]}", "{\"path\":{}}")) {
            assertThatThrownBy(() -> this.gson.fromJson(json, BatchClassPathEntry.class))
                    .isInstanceOf(JsonParseException.class).hasMessageContaining("classPath");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void batchJobsReportStructuredClassPathErrorDistinctFromCompileError(String format, @TempDir Path root)
            throws Exception {
        Path emptyDir = Files.createDirectory(root.resolve("empty"));
        Path readme = Files.writeString(root.resolve("README.md"), "# notes\n");
        Path missingJar = root.resolve("missing.jar");
        Path missingDir = root.resolve("missing");
        String okSource = "public class Main { public static void main(String[] a) { System.out.println(1); } }";
        String badSource = "public class Main { public static void main(String[] a) { int x = \"s\"; } }";

        JsonObject globMissing = new JsonObject();
        globMissing.addProperty("root", missingDir.toString());
        globMissing.addProperty("glob", "*.jar");
        JsonObject globEmpty = new JsonObject();
        globEmpty.addProperty("root", emptyDir.toString());
        globEmpty.addProperty("glob", "*.jar");
        JsonObject globFile = new JsonObject();
        globFile.addProperty("root", readme.toString());
        globFile.addProperty("glob", "*");

        String ndjson = String.join("\n", List.of(
                batchJob("missing-entry", okSource, format, missingJar.toString()),
                batchJob("glob-no-dir", okSource, format, globMissing),
                batchJob("glob-empty-dir", okSource, format, globEmpty),
                batchJob("not-a-jar", okSource, format, readme.toString()),
                batchJob("glob-file-root", okSource, format, globFile),
                batchJob("bad-src", badSource, format, null),
                batchJob("ok-after", okSource, format, null))) + "\n";

        StringWriter output = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 20, 1, false)) {
            batch.processStream(new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)), output);
        }
        List<JsonObject> responses = output.toString().lines()
                .map(line -> JsonParser.parseString(line).getAsJsonObject()).toList();
        assertThat(responses).hasSize(7);

        assertBatchClassPathError(responses.get(0), "missing-entry", missingJar.toString(),
                missingJar.toString(), "not_found");
        assertBatchClassPathError(responses.get(1), "glob-no-dir", missingDir + "/*.jar",
                missingDir.toString(), "not_found");
        assertBatchClassPathError(responses.get(2), "glob-empty-dir", emptyDir + "/*.jar",
                emptyDir.toString(), "no_matches");
        assertBatchClassPathError(responses.get(3), "not-a-jar", readme.toString(),
                readme.toString(), "invalid_archive");
        assertBatchClassPathError(responses.get(4), "glob-file-root", readme + "/*",
                readme.toString(), "not_a_directory");

        JsonObject compileResult = responses.get(5).getAsJsonObject("result");
        assertThat(compileResult.get("status").getAsString()).isEqualTo("failed");
        assertThat(compileResult.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(compileResult.get("phase").getAsString()).isEqualTo("compile");
        assertThat(compileResult.get("classPathError").isJsonNull()).isTrue();

        JsonObject okResult = responses.get(6).getAsJsonObject("result");
        assertThat(okResult.get("complete").getAsBoolean()).isTrue();
        assertThat(okResult.get("classPathError").isJsonNull()).isTrue();
    }

    private String batchJob(String id, String source, String format, Object cpEntry) {
        JsonObject request = new JsonObject();
        request.addProperty("id", id);
        request.addProperty("source", source);
        request.addProperty("format", format);
        if (cpEntry != null) {
            JsonArray cp = new JsonArray();
            if (cpEntry instanceof String literal) {
                cp.add(literal);
            } else {
                cp.add((JsonObject) cpEntry);
            }
            request.add("classPath", cp);
        }
        return this.gson.toJson(request);
    }

    private static void assertBatchClassPathError(JsonObject response, String id, String expectedEntry,
            String expectedPath, String expectedReason) {
        assertThat(response.get("id").getAsString()).isEqualTo(id);
        JsonObject result = response.getAsJsonObject("result");
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("class_path_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("compile");
        assertThat(result.get("complete").getAsBoolean()).isFalse();
        assertThat(result.get("trace").isJsonNull()).isTrue();
        JsonObject error = result.getAsJsonObject("classPathError");
        assertThat(error.get("entry").getAsString()).isEqualTo(expectedEntry);
        assertThat(error.get("path").getAsString()).isEqualTo(expectedPath);
        assertThat(error.get("reason").getAsString()).isEqualTo(expectedReason);
    }

} // BatchClassPathEntryTest
