package cs1302.tracer.internal.execution;

import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import static org.assertj.core.api.Assertions.*;
import com.google.gson.*;
import cs1302.tracer.internal.CompilationHelper;
import cs1302.tracer.internal.SourcePreparation;
import cs1302.tracer.internal.trace.DebugTraceHelper;
import cs1302.tracer.internal.trace.PersistentGuestSession;
import cs1302.tracer.internal.trace.SourceAnalysis;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BoundedExecutionTest {
    @TempDir
    Path directory;

    JsonObject trace(String body, String... options) throws Exception {
        Path source = directory.resolve("Main.java");
        Files.writeString(source,
                "public class Main {\n public static void main(String[] args) {\n" + body + "\n }\n}\n");
        List<String> command = new ArrayList<>(List.of("cs1302.tracer.internal.App", "trace", "--result-envelope",
                "--timeout-ms", "5000", "--inspection", "FIELDS", "-i", source.toString()));
        if (List.of(options).contains("--inspection")) {
            int index = command.indexOf("--inspection");
            command.remove(index);
            command.remove(index);
        }
        if (List.of(options).contains("--timeout-ms")) {
            int index = command.indexOf("--timeout-ms");
            command.remove(index);
            command.remove(index);
        }
        command.addAll(List.of(options));
        return run(command);
    }

    private static List<String> tracerCommand() {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        // Instrument the child tracer just like the test JVM, without instrumenting
        // guest programs. JaCoCo appends each child's data to the same execution file.
        java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(argument -> argument.startsWith("-javaagent:") && argument.contains("jacoco"))
                .forEach(command::add);
        command.addAll(List.of("-Xmx128m", "-cp", System.getProperty("java.class.path")));
        return command;
    }

    JsonObject run(List<String> arguments) throws Exception {
        return run(arguments, null);
    }

    JsonObject run(List<String> arguments, Path workingDirectory) throws Exception {
        List<String> command = tracerCommand();
        command.addAll(arguments);
        Path output = directory.resolve("out.json");
        Path errors = directory.resolve("err.txt");
        Process process = new ProcessBuilder(command).directory(workingDirectory == null ? null
                : workingDirectory.toFile()).redirectOutput(output.toFile()).redirectError(errors.toFile()).start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS))
                    .as("subprocess deadline; stderr=%s", Files.readString(errors)).isTrue();
            String json = Files.readString(output);
            assertThat(json).as("stderr=%s", Files.readString(errors)).isNotBlank();
            JsonObject result = JsonParser.parseString(json).getAsJsonObject();
            assertThat(process.exitValue()).isEqualTo(result.get("complete").getAsBoolean() ? 0
                    : result.get("status").getAsString().equals("stopped") ? 3 : 1);
            return result;
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void legacyChronologicalEnvelopeStillRecordsUncaughtExceptions() throws Exception {
        var result = trace("throw new IllegalStateException(\"failure\");", "-a", "-f", "modern");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("guest_exception");
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("steps")).isNotEmpty();
    }

    @Test
    void modernEnvelopeHonorsExplicitChronologicalBreakpoints() throws Exception {
        var result = trace("int value = 1;\nSystem.out.println(value);", "-a", "-b", "3", "-f", "modern");
        assertThat(result.get("complete").getAsBoolean()).isTrue();
        assertThat(result.get("format").getAsString()).isEqualTo("modern");
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("steps")).isNotEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "timeout,--timeout-ms,250", "output,--max-output-bytes,64", "snapshot,--max-snapshots,2" })
    void ordinaryStopsNeverPublishPartialJson(String reason, String option, String value) throws Exception {
        Path source = directory.resolve("Ordinary.java");
        Files.writeString(source, "public class Ordinary {\n" + "public static void main(String[] args) {\n"
                + "while (true) {\nSystem.out.println(1);\n}\n}\n}\n");
        Path output = directory.resolve("ordinary-out.txt");
        Path errors = directory.resolve("ordinary-err.txt");
        List<String> command = tracerCommand();
        command.addAll(List.of("cs1302.tracer.internal.App", "trace", "-i", source.toString(), "-a", option, value));
        Process process = new ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(errors.toFile())
                .start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(3);
            assertThat(Files.readString(output)).isEmpty();
            assertThat(Files.readString(errors)).contains("Trace stopped: " + reason);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void terminatesLoopWithoutBreakpointHits() throws Exception {
        Path pidFile = directory.resolve("guest.pid");
        String pidPath = pidFile.toString().replace("\\", "\\\\");
        var result = trace("try { java.nio.file.Files.writeString(java.nio.file.Path.of(\"" + pidPath
                + "\"), Long.toString(ProcessHandle.current().pid())); }"
                + " catch (Exception e) { throw new RuntimeException(e); } while (true) {}", "-b", "999");
        long pid = Long.parseLong(Files.readString(pidFile));
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                .as("guest must terminate before the CLI finishes").isFalse();
        assertThat(result.get("stopReason").getAsString()).isEqualTo("timeout");
        assertThat(result.get("complete").getAsBoolean()).isFalse();
    }

    @Test
    void capsOutputBeforeRetainingIt() throws Exception {
        var result = trace("while (true) { System.out.print(\"abcdef\"); }", "--max-output-bytes", "64");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("output_limit");
        assertThat(result.getAsJsonObject("counters").get("stdoutBytes").getAsLong()).isEqualTo(64);
        assertThat(result.get("stdout").getAsString()).hasSize(64);
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("trace")).isEmpty();
    }

    @Test
    void returnsCompleteSnapshotsAtSnapshotLimit() throws Exception {
        var result = trace("int x = 0;\nwhile (true) {\n x++;\n}", "-a", "--max-snapshots", "3");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("snapshot_limit");
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("trace")).hasSize(3);
        assertThat(result.getAsJsonObject("counters").get("snapshotsCaptured").getAsInt()).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({ "--max-elements,10,element_limit", "--max-heap-objects,1,heap_limit",
        "--max-trace-bytes,100,trace_limit" })
    void boundsSnapshotExtraction(String option, String value, String reason) throws Exception {
        var result = trace("int[] data = new int[100];\nSystem.out.println(data.length);", option, value);
        assertThat(result.get("stopReason").getAsString()).isEqualTo(reason);
        assertThat(result.getAsJsonObject("counters").get("droppedSnapshots").getAsInt()).isEqualTo(1);
    }

    @Test
    void boundsTotalRetainedTraceAcrossManySmallSnapshots() throws Exception {
        var result = trace("int x = 0;\nwhile (true) {\nx++;\n}", "-a", "--max-trace-bytes", "12000");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("trace_limit");
        assertThat(result.getAsJsonObject("counters").get("snapshotsCaptured").getAsInt()).isGreaterThan(1);
        assertThat(result.getAsJsonObject("counters").get("retainedBytes").getAsLong()).isLessThanOrEqualTo(12000);
    }

    @Test
    void latestBreakpointModeDoesNotRetainAllHits() throws Exception {
        var result = trace("int x = 0;\nfor (int i=0; i<15; i++) {\nx++;\n}", "-b", "5", "--max-trace-bytes", "12000");
        assertThat(result.get("complete").getAsBoolean()).isTrue();
        assertThat(result.getAsJsonObject("counters").get("snapshotsCaptured").getAsInt()).isEqualTo(15);
        assertThat(result.getAsJsonObject("counters").get("snapshotsRetained").getAsInt()).isEqualTo(1);
    }

    @Test
    void returnsCompileDiagnosticsAndUnavailableTrace() throws Exception {
        var result = trace("int x = false;");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(result.get("trace").isJsonNull()).isTrue();
        assertThat(result.get("classPathError").isJsonNull()).isTrue();
        assertThat(result.getAsJsonArray("diagnostics").toString()).contains("Compilation");
    }

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void classPathFailuresReportStructuredClassPathErrorDistinctFromCompileError(String format) throws Exception {
        Path main = directory.resolve("src/cs1302/app/Main.java");
        Path broken = directory.resolve("src/cs1302/app/Broken.java");
        Files.createDirectories(main.getParent());
        Files.createDirectories(directory.resolve("lib"));
        Files.createDirectories(directory.resolve("bin"));
        Files.createDirectories(directory.resolve("empty"));
        Files.writeString(main, """
                package cs1302.app;
                public class Main {
                    public static void main(String[] args) { System.out.println("hello"); }
                }
                """);
        Files.writeString(broken, """
                package cs1302.app;
                public class Broken {
                    public static void main(String[] args) { int x = "not an int"; }
                }
                """);
        Path readme = Files.writeString(directory.resolve("README.md"), "# notes\n");
        String sep = java.io.File.pathSeparator;
        Path dirReal = directory.toRealPath();
        Path readmeReal = dirReal.resolve("README.md");

        JsonObject ok = run(List.of("cs1302.tracer.internal.App", "trace", "-f", format, "-a", "--result-envelope",
                "--timeout-ms", "10000", "-i", "src/cs1302/app/Main.java", "--class-path", "lib" + sep + "bin"),
                directory);
        assertThat(ok.get("status").getAsString()).isEqualTo("completed");
        assertThat(ok.get("stopReason").isJsonNull()).isTrue();
        assertThat(ok.get("classPathError").isJsonNull()).isTrue();

        JsonObject compileFail = run(List.of("cs1302.tracer.internal.App", "trace", "-f", format, "-a",
                "--result-envelope", "--timeout-ms", "10000", "-i", "src/cs1302/app/Broken.java"), directory);
        assertThat(compileFail.get("status").getAsString()).isEqualTo("failed");
        assertThat(compileFail.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(compileFail.get("phase").getAsString()).isEqualTo("compile");
        assertThat(compileFail.get("classPathError").isJsonNull()).isTrue();

        assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "missing.jar",
                "missing.jar", dirReal.resolve("missing.jar").toString(), "not_found");
        assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "missing/*",
                "missing/*", dirReal.resolve("missing").toString(), "not_found");
        JsonObject emptyGlob = assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "empty/*",
                "empty/*", dirReal.resolve("empty").toString(), "no_matches");
        assertThat(emptyGlob.getAsJsonArray("diagnostics").get(0).getAsString())
                .contains("empty/*").doesNotContain("*.{jar,JAR}");
        assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "README.md",
                "README.md", readmeReal.toString(), "invalid_archive");
        assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "README.md/*",
                "README.md/*", readmeReal.toString(), "not_a_directory");
        if (!";".equals(sep)) {
            assertClassPathEnvelopeFailure(format, "src/cs1302/app/Main.java", "lib;bin",
                    "lib;bin", dirReal.resolve("lib;bin").toString(), "not_found");
        }
        assertClassPathEnvelopeFailure(format, "src/cs1302/app/Broken.java", "missing.jar",
                "missing.jar", dirReal.resolve("missing.jar").toString(), "not_found");
    }

    private JsonObject assertClassPathEnvelopeFailure(String format, String sourceRel, String classPathArg,
            String expectedEntry, String expectedPath, String expectedReason) throws Exception {
        JsonObject result = run(List.of("cs1302.tracer.internal.App", "trace", "-f", format, "-a",
                "--result-envelope", "--timeout-ms", "10000", "-i", sourceRel, "--class-path", classPathArg),
                directory);
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("class_path_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("compile");
        assertThat(result.get("complete").getAsBoolean()).isFalse();
        assertThat(result.get("trace").isJsonNull()).isTrue();
        JsonObject cpError = result.getAsJsonObject("classPathError");
        assertThat(cpError).isNotNull();
        assertThat(cpError.get("entry").getAsString()).isEqualTo(expectedEntry);
        assertThat(cpError.get("path").getAsString()).isEqualTo(expectedPath);
        assertThat(cpError.get("reason").getAsString()).isEqualTo(expectedReason);
        return result;
    }

    /** Two syntax errors, on lines 5 and 6, from the reproduction in issue #101. */
    private static final String TWO_SYNTAX_ERRORS = """
            package app;

            public class Two {
                public static void main(String[] args) {
                    int x = 1
                    String s = "a" + ;
                    System.out.println(x + s);
                }
            }
            """;

    private static final String COMPILATION_FAILED = "java.lang.IllegalArgumentException: Compilation of provided"
            + " Java source code failed with the following messages:\n";

    private static String preparationFailure(JsonObject result) {
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("compile");
        assertThat(result.get("trace").isJsonNull()).isTrue();
        return result.getAsJsonArray("diagnostics").asList().stream().map(JsonElement::getAsString)
                .filter(diagnostic -> diagnostic.startsWith("java.lang.IllegalArgumentException: ")).findFirst()
                .orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void entryFileSyntaxErrorsAreReportedByJavacUnderTheGivenInputPath(String format) throws Exception {
        // Regression for #101: JavaParser's first problem and stack trace replaced javac's diagnostics.
        Path source = directory.resolve("src/app/Two.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, TWO_SYNTAX_ERRORS);
        String given = Path.of("src", "app", "Two.java").toString();
        String diagnostic = preparationFailure(run(List.of("cs1302.tracer.internal.App", "trace",
                "--result-envelope", "-a", "-f", format, "--timeout-ms", "10000", "-i", given), directory));
        assertThat(diagnostic).startsWith(COMPILATION_FAILED + given + ":5: error: ")
                .contains(given + ":6: error: ", "int x = 1", "String s = \"a\" + ;", "^")
                .doesNotContain("Problem stacktrace", "expected one of", "GeneratedJavaParser", "line 5,col");
    }

    @Test
    void oneFileBundleSyntaxErrorsAreReportedByJavacUnderTheDelimiterPath() throws Exception {
        Path source = directory.resolve("Bundle.java");
        Files.writeString(source, "// --- app/Two.java ---\n" + TWO_SYNTAX_ERRORS);
        String diagnostic = preparationFailure(run(List.of("cs1302.tracer.internal.App", "trace",
                "--result-envelope", "-a", "-f", "modern", "-i", source.toString())));
        assertThat(diagnostic).startsWith(COMPILATION_FAILED + "app/Two.java:5: error: ")
                .contains("app/Two.java:6: error: ").doesNotContain("Problem stacktrace", "expected one of");
    }

    @ParameterizedTest
    @ValueSource(strings = { "modern", "pytutor" })
    void sourceThatOnlyJavacAcceptsFailsWithLocatedAnalysisProblems(String format) throws Exception {
        // JavaParser 3.28.2 rejects local enums (Java 16); javac accepts them.
        Path source = directory.resolve("Local.java");
        Files.writeString(source, """
                public class Local {
                    public static void main(String[] args) {
                        enum Color { RED, GREEN }
                        System.out.println(Color.GREEN);
                    }
                }
                """);
        String diagnostic = preparationFailure(run(List.of("cs1302.tracer.internal.App", "trace",
                "--result-envelope", "-a", "-f", format, "-i", source.toString())));
        assertThat(diagnostic).isEqualTo("java.lang.IllegalArgumentException: Source analysis rejects Java"
                + " source that javac's parser accepts:\n" + source + ":3:14: error: Parse error. Found \"{\"");
    }

    @Test
    void reportsGuestException() throws Exception {
        var result = trace("throw new IllegalArgumentException(\"guest failure\");");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("guest_exception");
    }

    @Test
    void reportsNonzeroGuestExitWithoutClaimingSuccessfulCompletion() throws Exception {
        var result = trace("System.exit(7);");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("guest_exit");
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.getAsJsonObject("counters").get("guestExitCode").getAsInt()).isEqualTo(7);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "7|modern|", "0|pytutor|--unlimited", "7|pytutor|--timeout-ms 0",
        "0|modern|--timeout-ms 0", "7|modern|--unlimited --multithread" })
    void slowGuestExitWithoutADeadlineReportsTheGuestsOwnStatus(int code, String format, String options)
            throws Exception {
        // Regression for #73: envelope limits that are omitted, --unlimited, or zero set no deadline.
        Path source = directory.resolve("Main.java");
        Files.writeString(source, SlowGuestExit.program(code));
        List<String> command = new ArrayList<>(List.of("cs1302.tracer.internal.App", "trace", "--result-envelope",
                "--inspection", "FIELDS", "-f", format, "-i", source.toString()));
        if (options != null) {
            command.addAll(List.of(options.split(" ")));
        }
        var result = run(command);
        assertThat(result.getAsJsonObject("counters").get("guestExitCode").getAsInt()).as("result=%s", result)
                .isEqualTo(code);
        if (code == 0) {
            assertThat(result.get("status").getAsString()).isEqualTo("completed");
            assertThat(result.get("complete").getAsBoolean()).isTrue();
        } else {
            assertThat(result.get("status").getAsString()).isEqualTo("failed");
            assertThat(result.get("stopReason").getAsString()).isEqualTo("guest_exit");
        }
    }

    @Test
    void permitsNormalCompletionInBothFormats() throws Exception {
        for (String format : List.of("modern", "pytutor")) {
            var result = trace("int x = 42;\nSystem.out.println(x);", "-f", format);
            assertThat(result.get("complete").getAsBoolean()).isTrue();
            assertThat(result.getAsJsonObject("trace")).isNotNull();
            assertThat(result.get("stdout").getAsString()).isEqualTo("42\n");
        }
    }

    @Test
    void rejectsOversizedSourceBeforeCompilation() throws Exception {
        var result = trace("int x = 1;", "--max-source-bytes", "8");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("source_limit");
        assertThat(result.get("phase").getAsString()).isEqualTo("source");
    }

    @Test
    void capsSourceFileCountBeforeParsing() throws Exception {
        Path source = directory.resolve("stream.java");
        Files.writeString(source, "// --- A.java ---\ninvalid syntax\n" + "// --- B.java ---\ninvalid syntax\n");
        var result = run(List.of("cs1302.tracer.internal.App", "trace", "--result-envelope", "--max-source-files", "1", "-i",
                source.toString()));
        assertThat(result.get("stopReason").getAsString()).isEqualTo("source_file_limit");
    }

    @Test
    void restrictiveInspectionDoesNotInvokeCollectionOverrides() throws Exception {
        var result = trace("""
                java.util.ArrayList<String> values = new java.util.ArrayList<>() {
                    public Object[] toArray() { while (true) {} }
                };
                values.add("hello");
                """);
        assertThat(result.get("complete").getAsBoolean()).isTrue();
        assertThat(result.getAsJsonArray("diagnostics").toString()).contains("raw fields");
    }

    @Test
    void snapshotFailurePreservesEarlierCompleteStates() throws Exception {
        var result = trace("int x = 1;\nint[] values = new int[100];\nx++;", "-a", "--max-elements", "20",
                "--timeout-ms", "10000");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("element_limit");
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("trace")).isNotEmpty();
        assertThat(result.getAsJsonObject("counters").get("droppedSnapshots").getAsInt()).isEqualTo(1);
    }

    @Test
    void restrictiveInspectionDoesNotInvokeCustomFlush() throws Exception {
        var result = trace("""
                System.setOut(new java.io.PrintStream(System.out) {
                    public void flush() { while (true) {} }
                });
                int answer = 42;
                """);
        assertThat(result.get("complete").getAsBoolean()).isTrue();
    }

    @Test
    void watchdogInterruptsBlockedGuestInspection() throws Exception {
        var result = trace("""
                System.setOut(new java.io.PrintStream(System.out) {
                    public void flush() { while (true) {} }
                });
                int answer = 42;
                """, "--inspection", "TRUSTED");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("timeout");
    }

    @Test
    void cancellationStopsGuestAndReleasesSession() throws Exception {
        run(List.of(CancelProbe.class.getName()));
    }

    public static class CancelProbe {
        public static void main(String[] args) throws Exception {
            String source = "public class Main { public static void main(String[] a) { while(true) {} } }";
            try (var compiled = CompilationHelper.compile(source);
                    var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.FIELDS, true)) {
                session.phase("trace");
                Thread canceller = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ignored) {
                    }
                    session.cancel();
                });
                Throwable failure = null;
                try {
                    DebugTraceHelper.trace(compiled, List.of(999),
                            List.of(com.github.javaparser.StaticJavaParser.parse(source)));
                } catch (Exception caught) {
                    failure = caught;
                }
                var result = session.result("pytutor", Map.of("trace", List.of()), failure);
                if (!"cancelled".equals(result.stopReason())) {
                    throw new AssertionError(result);
                }
                System.out.println(new GsonBuilder().serializeNulls().create().toJson(result));
                canceller.join(2000);
            }
            if (TraceSession.current() != null) {
                throw new AssertionError("Session leaked");
            }
            System.exit(3);
        }
    }

    @Test
    void crowdedPackageWithUnusedSourcesCompletesWithinShortDeadline() throws Exception {
        Path src = Files.createDirectories(directory.resolve("src"));
        Path appDir = Files.createDirectories(src.resolve("cs1302/app"));
        Path labDir = Files.createDirectories(src.resolve("cs1302/lab0"));
        Path driver = Files.writeString(appDir.resolve("Driver.java"), """
                package cs1302.app;
                public class Driver {
                    public static void main(String[] args) {
                        int x = 1 + 2;
                        System.out.println(x);
                    }
                }
                """);
        for (int i = 0; i < 300; i++) {
            Path pkgDir = i < 200 ? labDir : appDir;
            String pkgName = i < 200 ? "cs1302.lab0" : "cs1302.app";
            Files.writeString(pkgDir.resolve("Unused" + i + ".java"), """
                    package %s;
                    import java.util.*;
                    import java.util.function.Function;
                    public class Unused%d<T extends Comparable<T>> {
                        private static final Function<String, Integer> LEN = s -> s.length();
                        public List<T> filter(List<T> items) {
                            return items;
                        }
                    }
                    """.formatted(pkgName, i));
        }
        var result = run(List.of("cs1302.tracer.internal.App", "trace", "-f", "modern", "-a",
                "--result-envelope", "--timeout-ms", "5000", "-i", driver.toString()));
        assertThat(result.get("status").getAsString()).isEqualTo("completed");
        assertThat(result.get("complete").getAsBoolean()).isTrue();
        assertThat(result.get("stdout").getAsString()).isEqualTo("3" + System.lineSeparator());
        assertThat(result.getAsJsonObject("counters").get("elapsedMillis").getAsLong()).isLessThan(5000L);
        assertThat(result.getAsJsonObject("trace").getAsJsonArray("steps")).isNotEmpty();
    }

    private static List<com.github.javaparser.ast.CompilationUnit> writeAndDiscoverDistinctUnits(Path src, Path pkg,
            int startIndex, int count) throws Exception {
        for (int i = startIndex; i < startIndex + count; i++) {
            StringBuilder methods = new StringBuilder();
            for (int m = 0; m < 8; m++) {
                methods.append("""
                            public List<T> id%d(List<T> values) {
                                Function<T, String> fmt = v -> String.valueOf(v);
                                return values;
                            }
                        """.formatted(m));
            }
            Files.writeString(pkg.resolve("Unit" + i + ".java"), """
                    package demo;
                    import java.util.List;
                    import java.util.function.Function;
                    public class Unit%d<T extends Comparable<T>> {
                        private static final Function<String, Integer> LEN = s -> s.length();
                    %s}
                    """.formatted(i, methods));
        }
        return SourcePreparation.discoverAllCompilationUnits(List.of(), List.of(src), List.of(src));
    }

    private record CalibratedUnits(List<com.github.javaparser.ast.CompilationUnit> units, long timeoutMillis) {}

    private static CalibratedUnits calibrateSlowSourceAnalysisUnits(Path src, Path pkg) throws Exception {
        List<com.github.javaparser.ast.CompilationUnit> current = writeAndDiscoverDistinctUnits(src, pkg, 0, 150);
        // Warm HotSpot JIT and JavaParserTypeSolver caches before measuring warm analysis time.
        SourceAnalysis.from(current);
        int maxUnits = 1200;
        long warmMs = 0;
        while (true) {
            long start = System.nanoTime();
            SourceAnalysis.from(current);
            warmMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (warmMs >= 400L || current.size() >= maxUnits) {
                break;
            }
            int nextBatch = Math.min(current.size(), maxUnits - current.size());
            current = writeAndDiscoverDistinctUnits(src, pkg, current.size(), nextBatch);
            SourceAnalysis.from(current);
        }
        long timeoutMs = Math.max(25L, Math.min(100L, warmMs / 4L));
        return new CalibratedUnits(current, timeoutMs);
    }

    @Test
    void deadlineExpiryDuringSourceAnalysisReportsSourceAnalysisTimeout() throws Exception {
        Path src = Files.createDirectories(directory.resolve("many"));
        Path pkg = Files.createDirectories(src.resolve("demo"));
        CalibratedUnits calibrated = calibrateSlowSourceAnalysisUnits(src, pkg);
        List<com.github.javaparser.ast.CompilationUnit> units = calibrated.units();
        String expectedCount = units.size() + " compilation unit(s)";
        TraceLimits calibratedTimeout = TraceLimits.unlimited().toBuilder()
                .timeoutMillis(calibrated.timeoutMillis()).build();

        // Calibrated deadline expires during source analysis and reports source_analysis_timeout with a diagnostic.
        try (var session = new TraceSession(calibratedTimeout, InspectionPolicy.TRUSTED, true)) {
            session.phase("trace");
            long startNanos = System.nanoTime();
            TraceSession.Stopped caught = catchThrowableOfType(TraceSession.Stopped.class,
                    () -> SourceAnalysis.from(units));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(caught).isNotNull();
            assertThat(caught.getMessage()).isEqualTo("source_analysis_timeout");
            assertThat(elapsedMs).isLessThan(2000L);
            for (String format : List.of("modern", "pytutor")) {
                TraceResult result = session.result(format, null, caught);
                assertThat(result.status()).isEqualTo("stopped");
                assertThat(result.stopReason()).isEqualTo("source_analysis_timeout");
                assertThat(result.phase()).isEqualTo("trace");
                assertThat(result.diagnostics()).anySatisfy(note -> assertThat(note)
                        .contains("source analysis").contains(expectedCount));
            }
        }

        // Pre-cancelled session stops with cancelled rather than source_analysis_timeout.
        try (var session = new TraceSession(TraceLimits.unlimited(), InspectionPolicy.TRUSTED, true)) {
            session.phase("trace");
            session.cancel();
            TraceSession.Stopped caught = catchThrowableOfType(TraceSession.Stopped.class,
                    () -> SourceAnalysis.from(units));
            assertThat(caught).isNotNull();
            assertThat(caught.getMessage()).isEqualTo("cancelled");
            TraceResult result = session.result("modern", null, caught);
            assertThat(result.stopReason()).isEqualTo("cancelled");
            assertThat(result.diagnostics()).noneMatch(note -> note.contains("source analysis"));
        }

        // Dedicated and persistent (chronological and selected-breakpoint) paths all propagate
        // source_analysis_timeout cleanly without leaking VMDisconnectedException.
        String trivial = "public class Main { public static void main(String[] args) { int n = 1; } }";
        try (var compiled = CompilationHelper.compile(trivial)) {
            try (var session = new TraceSession(calibratedTimeout, InspectionPolicy.TRUSTED, true)) {
                session.phase("trace");
                TraceSession.Stopped caught = catchThrowableOfType(TraceSession.Stopped.class,
                        () -> DebugTraceHelper.traceChronologicalWithSpecs(compiled, List.of(), units, true, ""));
                assertThat(caught).isNotNull();
                assertThat(caught.getMessage()).isEqualTo("source_analysis_timeout");
            }
            try (var persistent = PersistentGuestSession.create();
                    var session = new TraceSession(calibratedTimeout, InspectionPolicy.TRUSTED, true)) {
                session.phase("trace");
                session.attach(persistent.process(), false);
                TraceSession.Stopped caught = catchThrowableOfType(TraceSession.Stopped.class,
                        () -> persistent.traceChronologicalWithSpecs(compiled, List.of(), units, true, ""));
                assertThat(caught).isNotNull();
                assertThat(caught.getMessage()).isEqualTo("source_analysis_timeout");
                assertThat(persistent.isAlive()).isFalse();
                TraceResult result = session.result("modern", null, caught);
                assertThat(result.stopReason()).isEqualTo("source_analysis_timeout");
                assertThat(result.counters()).containsEntry("stdoutBytes", 0L).containsEntry("stderrBytes", 0L);
                assertThat(result.diagnostics()).anySatisfy(note -> assertThat(note)
                        .contains("source analysis").contains(expectedCount));
            }
            try (var persistent = PersistentGuestSession.create();
                    var session = new TraceSession(calibratedTimeout, InspectionPolicy.TRUSTED, false)) {
                session.phase("trace");
                session.attach(persistent.process(), false);
                TraceSession.Stopped caught = catchThrowableOfType(TraceSession.Stopped.class,
                        () -> persistent.traceWithSpecs(compiled, List.of(), units, "", false));
                assertThat(caught).isNotNull();
                assertThat(caught.getMessage()).isEqualTo("source_analysis_timeout");
                assertThat(persistent.isAlive()).isFalse();
                TraceResult result = session.result("pytutor", null, caught);
                assertThat(result.stopReason()).isEqualTo("source_analysis_timeout");
                assertThat(result.counters()).containsEntry("stdoutBytes", 0L).containsEntry("stderrBytes", 0L);
                assertThat(result.diagnostics()).anySatisfy(note -> assertThat(note)
                        .contains("source analysis").contains(expectedCount));
            }
        }
    }

}
