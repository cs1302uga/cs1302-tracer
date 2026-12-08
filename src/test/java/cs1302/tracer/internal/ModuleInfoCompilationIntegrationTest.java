package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.BreakpointDiscovery;
import cs1302.tracer.api.SourceBundle;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.api.TraceOutcome;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * Regression tests for skipping {@code module-info.java} during class-path compilation and recording a diagnostic note
 * (issue #103).
 */
class ModuleInfoCompilationIntegrationTest {

    private static final String NL = System.lineSeparator();

    private static Path buildModularJar(Path workDir) throws IOException {
        Path usrc = workDir.resolve("usrc");
        Path ubin = workDir.resolve("ubin");
        Path lib = workDir.resolve("lib");
        Files.createDirectories(usrc.resolve("com/example/util"));
        Files.createDirectories(ubin);
        Files.createDirectories(lib);

        Path modInfo = usrc.resolve("module-info.java");
        Files.writeString(modInfo, """
                module com.example.util {
                    exports com.example.util;
                }
                """);
        Path twice = usrc.resolve("com/example/util/Twice.java");
        Files.writeString(twice, """
                package com.example.util;

                public class Twice {
                    public static int of(int x) {
                        return 2 * x;
                    }
                }
                """);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null)) {
            boolean ok = compiler.getTask(null, fm, null, List.of("-d", ubin.toString()), null,
                    fm.getJavaFileObjects(modInfo, twice)).call();
            assertThat(ok).as("modular dependency jar compiles").isTrue();
        } // try

        Path jarPath = lib.resolve("util.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (String rel : List.of("module-info.class", "com/example/util/Twice.class")) {
                jos.putNextEntry(new JarEntry(rel));
                jos.write(Files.readAllBytes(ubin.resolve(rel)));
                jos.closeEntry();
            } // for
        } // try
        return jarPath;
    } // buildModularJar

    private static Path writeModularApp(Path root, String moduleInfo, String mainSource) throws IOException {
        Path src = root.resolve("src");
        Files.createDirectories(src.resolve("app"));
        Files.writeString(src.resolve("module-info.java"), moduleInfo);
        Path mainFile = src.resolve("app/Main.java");
        Files.writeString(mainFile, mainSource);
        return mainFile;
    } // writeModularApp

    private record CliRun(int exitCode, String stdout, String stderr) {} // CliRun

    private static CliRun runCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int[] code = { 0 };
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            App.Trace trace = new App.Trace();
            trace.exitHandler = c -> code[0] = c;
            App.ListBreakpoints list = new App.ListBreakpoints();
            list.exitHandler = c -> code[0] = c;
            CommandLine cmd = new CommandLine(new App());
            cmd.addSubcommand("trace", trace);
            cmd.addSubcommand("list-breakpoints", list);
            int parsed = cmd.execute(args);
            if (code[0] == 0 && parsed != 0) {
                code[0] = parsed;
            } // if
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        } // try
        return new CliRun(code[0], out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    } // runCli

    @Test
    @DisplayName("CLI traces and lists breakpoints when source-root module-info.java requires a JAR module (#103)")
    void cliSkipsSourceRootModuleInfoRequiringJarModule(@TempDir Path tempDir) throws IOException {
        Path utilJar = buildModularJar(tempDir);
        Path mainFile = writeModularApp(tempDir, """
                module app {
                    requires com.example.util;
                }
                """, """
                package app;

                import com.example.util.Twice;

                public class Main {
                    public static void main(String[] args) {
                        int n = Twice.of(21);
                        System.out.println(n);
                    }
                }
                """);

        // Envelope CLI: completes and records skipped module-info.java in diagnostics.
        CliRun envelope = runCli("trace", "-f", "modern", "-a", "--result-envelope", "--timeout-ms=10000",
                "-i", mainFile.toString(), "--class-path", utilJar.toString());
        assertThat(envelope.exitCode()).as("stderr=%s stdout=%s", envelope.stderr(), envelope.stdout()).isZero();
        JsonObject root = JsonParser.parseString(envelope.stdout()).getAsJsonObject();
        assertThat(root.get("status").getAsString()).isEqualTo("completed");
        assertThat(root.get("stopReason").isJsonNull()).isTrue();
        assertThat(root.get("stdout").getAsString()).isEqualTo("42" + NL);
        JsonArray diags = root.getAsJsonArray("diagnostics");
        assertThat(diags.asList()).anySatisfy(item -> assertThat(item.getAsString())
                .contains("Skipped")
                .contains("module-info.java")
                .contains("class path"));

        // Ordinary CLI: compiles and emits trace JSON without failing.
        CliRun ordinary = runCli("trace", "-f", "pytutor", "--timeout-ms=10000",
                "-i", mainFile.toString(), "--class-path", utilJar.toString());
        assertThat(ordinary.exitCode()).as("stderr=%s", ordinary.stderr()).isZero();
        JsonObject ordinaryRoot = JsonParser.parseString(ordinary.stdout()).getAsJsonObject();
        assertThat(ordinaryRoot.getAsJsonArray("trace").get(0).getAsJsonObject().get("stdout").getAsString())
                .isEqualTo("42" + NL);

        // list-breakpoints: compiles and lists lines in Main.java.
        CliRun bps = runCli("list-breakpoints", "-i", mainFile.toString(), "--class-path", utilJar.toString());
        assertThat(bps.exitCode()).as("stderr=%s", bps.stderr()).isZero();
        assertThat(bps.stdout()).contains("Twice.of(21)");
    } // cliSkipsSourceRootModuleInfoRequiringJarModule

    @Test
    @DisplayName("CLI still traces when source-root module-info.java requires only JDK modules (#103)")
    void cliSkipsSourceRootModuleInfoRequiringJdkModuleOnly(@TempDir Path tempDir) throws IOException {
        Path mainFile = writeModularApp(tempDir, """
                module app {
                    requires java.sql;
                }
                """, """
                package app;

                public class Main {
                    public static void main(String[] args) {
                        int n = 42;
                        System.out.println(n);
                    }
                }
                """);

        CliRun envelope = runCli("trace", "-f", "modern", "-a", "--result-envelope", "--timeout-ms=10000",
                "-i", mainFile.toString());
        assertThat(envelope.exitCode()).as("stderr=%s stdout=%s", envelope.stderr(), envelope.stdout()).isZero();
        JsonObject root = JsonParser.parseString(envelope.stdout()).getAsJsonObject();
        assertThat(root.get("status").getAsString()).isEqualTo("completed");
        assertThat(root.get("stopReason").isJsonNull()).isTrue();
        assertThat(root.get("stdout").getAsString()).isEqualTo("42" + NL);
        assertThat(root.getAsJsonArray("diagnostics").asList())
                .anySatisfy(item -> assertThat(item.getAsString()).contains("Skipped").contains("module-info.java"));
    } // cliSkipsSourceRootModuleInfoRequiringJdkModuleOnly

    @Test
    @DisplayName("Submitted module-info.java in a bundle works in Java API, multithread, discovery, and batch (#103)")
    void submittedBundleModuleInfoWorksAcrossApiDiscoveryAndBatch(@TempDir Path tempDir) throws Exception {
        Path utilJar = buildModularJar(tempDir);
        String bundle = SourceBundle.builder()
                .addSource("module-info.java", """
                        module app {
                            requires com.example.util;
                        }
                        """)
                .addSource("app/Main.java", """
                        package app;

                        import com.example.util.Twice;

                        public class Main {
                            public static void main(String[] args) {
                                int n = Twice.of(21);
                                System.out.println(n);
                            }
                        }
                        """)
                .build()
                .source();
        TraceClassPath cp = TraceClassPath.builder().addPath(utilJar).build();
        TraceLimits limits = TraceLimits.instructorDefaults().toBuilder().timeoutMillis(15_000).build();

        // Java API: modern, pytutor, and multithread.
        for (TraceFormat format : List.of(TraceFormat.MODERN, TraceFormat.PYTUTOR)) {
            TraceOutcome out = Tracer.trace(TraceRequest.builder(bundle).format(format).limits(limits).build(), cp);
            assertThat(out.status()).as("format=%s diags=%s", format, out.diagnostics()).isEqualTo("completed");
            assertThat(out.stdout()).isEqualTo("42" + NL);
            assertThat(out.diagnostics()).anySatisfy(d -> assertThat(d).contains("Skipped module-info.java"));
        } // for
        TraceOutcome mt = Tracer.trace(TraceRequest.builder(bundle).format(TraceFormat.MODERN)
                .chronological(true).multithread(true).limits(limits).build(), cp);
        assertThat(mt.status()).as("multithread diags=%s", mt.diagnostics()).isEqualTo("completed");
        assertThat(mt.stdout()).isEqualTo("42" + NL);
        assertThat(mt.diagnostics()).anySatisfy(d -> assertThat(d).contains("Skipped module-info.java"));

        // Breakpoint discovery: succeeds and reports skipped module-info.java in diagnostics.
        BreakpointDiscovery discovery = Tracer.discoverBreakpoints(bundle, cp);
        assertThat(discovery.breakpoints()).isNotEmpty();
        assertThat(discovery.diagnostics()).anySatisfy(d -> assertThat(d).contains("Skipped module-info.java"));

        // Batch reusable guest: job 1 with module-info.java records note; job 2 without it has no note.
        JsonObject job1 = new JsonObject();
        job1.addProperty("id", "modular");
        job1.addProperty("source", bundle);
        job1.addProperty("format", "modern");
        JsonArray cpArr = new JsonArray();
        JsonObject cpEntry = new JsonObject();
        cpEntry.addProperty("path", utilJar.toString());
        cpArr.add(cpEntry);
        job1.add("classPath", cpArr);

        JsonObject job2 = new JsonObject();
        job2.addProperty("id", "plain");
        job2.addProperty("source", "public class Plain { public static void main(String[] a) { System.out.println(7); } }");
        job2.addProperty("format", "modern");

        String ndjson = job1 + "\n" + job2 + "\n";
        StringWriter writer = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 10, 2, false)) {
            batch.processStream(new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)), writer);
        } // try
        String[] lines = writer.toString().strip().split("\\R");
        assertThat(lines).hasSize(2);
        JsonObject r1 = JsonParser.parseString(lines[0]).getAsJsonObject().getAsJsonObject("result");
        JsonObject r2 = JsonParser.parseString(lines[1]).getAsJsonObject().getAsJsonObject("result");
        assertThat(r1.get("status").getAsString()).isEqualTo("completed");
        assertThat(r1.get("stdout").getAsString()).isEqualTo("42" + NL);
        assertThat(r1.getAsJsonArray("diagnostics").asList())
                .anySatisfy(d -> assertThat(d.getAsString()).contains("Skipped module-info.java"));
        assertThat(r2.get("status").getAsString()).isEqualTo("completed");
        assertThat(r2.get("stdout").getAsString()).isEqualTo("7" + NL);
        assertThat(r2.getAsJsonArray("diagnostics")).isEmpty();
    } // submittedBundleModuleInfoWorksAcrossApiDiscoveryAndBatch

    @Test
    @DisplayName("A bundle containing only module-info.java still fails with missing main method")
    void bundleWithOnlyModuleInfoFailsWithMissingMain() {
        String onlyModuleInfo = """
                // --- module-info.java ---
                module app {
                }
                """;
        assertThatThrownBy(() -> CompilationHelper.compile(onlyModuleInfo))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must have exactly one main method");
    } // bundleWithOnlyModuleInfoFailsWithMissingMain

    @Test
    @DisplayName("classPathFileManager skips only module-info on SOURCE_PATH and delegates all other lookups")
    void classPathFileManagerFiltersOnlySourcePathModuleInfo(@TempDir Path tempDir) throws IOException {
        Path src = tempDir.resolve("src");
        Files.createDirectories(src.resolve("app"));
        Files.writeString(src.resolve("app/Helper.java"), "package app; public class Helper {}\n");

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Set<String> classes = new LinkedHashSet<>();
        Set<String> skipped = new LinkedHashSet<>();
        Set<Path> compiledSources = new LinkedHashSet<>();
        Path out = Files.createDirectories(tempDir.resolve("out"));
        try (StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null)) {
            std.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(out));
            std.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of(src));
            std.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of(src));
            JavaFileManager fm = CompilationHelper.classPathFileManager(std, out, classes, skipped, compiledSources);

            // Output with null sibling records the class name without adding a compiled source path.
            fm.getJavaFileForOutput(StandardLocation.CLASS_OUTPUT, "app.Synthetic",
                    JavaFileObject.Kind.CLASS, null);
            assertThat(classes).containsExactly("app.Synthetic");
            assertThat(compiledSources).isEmpty();

            // Non-SOURCE_PATH lookup delegates normally.
            assertThat(fm.getJavaFileForInput(StandardLocation.CLASS_PATH, "module-info",
                    JavaFileObject.Kind.SOURCE)).isNull();
            // Non-module-info lookup on SOURCE_PATH delegates normally and finds Helper.java.
            assertThat(fm.getJavaFileForInput(StandardLocation.SOURCE_PATH, "app.Helper",
                    JavaFileObject.Kind.SOURCE)).isNotNull();
            // SOURCE_PATH module-info when absent records nothing and returns null.
            assertThat(fm.getJavaFileForInput(StandardLocation.SOURCE_PATH, "module-info",
                    JavaFileObject.Kind.SOURCE)).isNull();
            assertThat(skipped).isEmpty();

            // SOURCE_PATH module-info when present records its path and returns null.
            Files.writeString(src.resolve("module-info.java"), "module app {}\n");
            assertThat(fm.getJavaFileForInput(StandardLocation.SOURCE_PATH, "module-info",
                    JavaFileObject.Kind.SOURCE)).isNull();
            assertThat(skipped).singleElement().asString().endsWith("module-info.java");
        } // try
    } // classPathFileManagerFiltersOnlySourcePathModuleInfo

} // ModuleInfoCompilationIntegrationTest
