package cs1302.tracer.internal;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static net.javacrumbs.jsonunit.core.Option.IGNORING_EXTRA_FIELDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.github.javaparser.ast.CompilationUnit;
import com.google.gson.JsonParser;
import cs1302.tracer.internal.App.CommandBase;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

/** Tests for cs1302-tracer. */
@DisplayName("App CLI")
public class AppTest {

    /**
     * Execute a tracer command with a program input and command-line arguments, and get the command's standard output.
     *
     * @param commandSupplier A supplier for the command you want to run.
     * @param testProgram A string containing the Java input you want to give to the command.
     * @param options The command-line arguments you want to pass to the command. Do not include -i/--input.
     * @param <T> The type of the command that you want to run.
     * @return The standard output of the command, or empty if command execution failed.
     */
    static <T extends CommandBase> Optional<String> executeCommand(Supplier<T> commandSupplier, String testProgram,
            String... options) {
        File tempFile = null;
        try {
            tempFile = File.createTempFile("cs1302-tracer", ".java");
            tempFile.deleteOnExit();
            Files.writeString(tempFile.toPath(), testProgram);

            T app = commandSupplier.get();
            app.exitHandler = code -> {};
            CommandLine cmd = new CommandLine(app);

            ArrayList<String> args = new ArrayList<>();
            args.add("--input=" + tempFile.getCanonicalPath());
            args.addAll(Arrays.asList(options));

            PrintStream originalOut = System.out;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            boolean ranSuccessfully = false;
            try {
                System.setOut(new PrintStream(baos));
                ranSuccessfully = cmd.execute(args.toArray(String[]::new)) == 0;
            } finally {
                System.setOut(originalOut);
            }

            if (ranSuccessfully) {
                return Optional.of(baos.toString());
            } else {
                return Optional.empty();
            }
        } catch (IOException e) {
            return Optional.empty();
        } finally {
            if (tempFile != null) {
                try {
                    tempFile.delete();
                } catch (SecurityException e) {
                    // do nothing, at least we tried
                }
            }
        }
    }

    @Test
    @DisplayName("should instantiate App constructor and run main")
    void testAppConstructorAndMain() throws Exception {
        App app = new App();
        assertThat(app).isNotNull();

        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));
            AtomicInteger capturedExit = new AtomicInteger(-1);
            App.systemExitHandler = capturedExit::set;
            cs1302.tracer.App.main(new String[] { "show-licenses" });
            assertThat(capturedExit.get()).isEqualTo(0);
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should execute App.execute with arguments")
    void testAppExecute() {
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));
            int exitCode = cs1302.tracer.App.execute(new String[] { "show-licenses" });
            assertThat(exitCode).isEqualTo(0);
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should display usage for top-level command")
    void shouldDisplayHelpForTopLevelCommand() {
        CommandLine cmd = new CommandLine(new App()).addSubcommand(new App.Trace())
                .addSubcommand(new App.ListBreakpoints()).addSubcommand(new App.ShowLicenses());

        StringWriter sw = new StringWriter();
        cmd.setOut(new PrintWriter(sw));

        int exitCode = cmd.execute("--help");
        assertThat(exitCode).isEqualTo(0);
        String output = sw.toString();
        assertThat(output).contains("Usage: code-tracer");
        assertThat(output).contains("Trace Java program execution");
        assertThat(output).contains("trace");
        assertThat(output).contains("list-breakpoints");
        assertThat(output).contains("show-licenses");

        // Short option -h
        StringWriter swShort = new StringWriter();
        cmd.setOut(new PrintWriter(swShort));
        int exitCodeShort = cmd.execute("-h");
        assertThat(exitCodeShort).isEqualTo(0);
        assertThat(swShort.toString()).contains("Usage: code-tracer");

        StringWriter swVersion = new StringWriter();
        cmd.setOut(new PrintWriter(swVersion));
        int exitCodeVersion = cmd.execute("--version");
        assertThat(exitCodeVersion).isEqualTo(0);
        assertThat(swVersion.toString()).contains(cmd.getColorScheme().ansi().string(new App.PropertiesVersionProvider().getVersion()[0]));
    }

    @Test
    @DisplayName("should display usage for trace subcommand")
    void shouldDisplayHelpForSubcommand() {
        CommandLine cmd = new CommandLine(new App()).addSubcommand(new App.Trace())
                .addSubcommand(new App.ListBreakpoints()).addSubcommand(new App.ShowLicenses());

        StringWriter sw = new StringWriter();
        cmd.setOut(new PrintWriter(sw));

        int exitCode = cmd.execute("trace", "--help");

        assertThat(exitCode).isEqualTo(0);
        String output = sw.toString();
        assertThat(output).contains("Usage: code-tracer trace");
        assertThat(output).contains("--breakpoints");
        assertThat(output).contains("--inline-strings");
    }

    @Test
    @DisplayName("should register expected subcommands")
    void shouldRegisterSubcommands() {
        CommandLine cmd = new CommandLine(new App()).addSubcommand(new App.Trace())
                .addSubcommand(new App.ListBreakpoints()).addSubcommand(new App.ShowLicenses());

        assertThat(cmd.getSubcommands()).containsKeys("trace", "list-breakpoints", "show-licenses");
    }

    @Test
    @DisplayName("show-licenses subcommand should execute cleanly")
    void shouldExecuteShowLicenses() {
        PrintStream originalOut = System.out;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            System.setOut(new PrintStream(baos));
            App.ShowLicenses showLicenses = new App.ShowLicenses();
            CommandLine cmd = new CommandLine(showLicenses);

            StringWriter sw = new StringWriter();
            cmd.setOut(new PrintWriter(sw));

            int exitCode = cmd.execute();
            assertThat(exitCode).isEqualTo(0);
            assertThat(LicenseHelper.APACHE_2_0).isNotEmpty();
            assertThat(LicenseHelper.getThirdPartyNotices()).isNotEmpty();
            assertThat(LicenseHelper.getLicenseText()).contains(LicenseHelper.APACHE_2_0);
            assertThat(baos.toString()).contains("Apache License");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should read source from stdin when no input file is supplied")
    void shouldReadFromStdin() {
        String testProgram = "public class Main { public static void main(String[] args) {} }\n";
        InputStream originalIn = System.in;
        try {
            System.setIn(new ByteArrayInputStream(testProgram.getBytes()));
            App.Trace trace = new App.Trace();
            String readSource = trace.readInputFile();
            assertThat(readSource).isEqualTo(testProgram);
        } finally {
            System.setIn(originalIn);
        }
    }

    @Test
    @DisplayName("should throw RuntimeException if input file cannot be read")
    void shouldThrowWhenInputFileInvalid() {
        App.Trace trace = new App.Trace();
        trace.input = new File("/non/existent/path/for/sure.java");
        assertThatThrownBy(trace::readInputFile).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("should handle error in Trace.run with verbose=true and verbose=false")
    void shouldHandleTraceErrors() throws IOException {
        File badFile = File.createTempFile("bad", ".java");
        badFile.deleteOnExit();
        Files.writeString(badFile.toPath(), "class BadNoMain {}");

        AtomicInteger exitCode = new AtomicInteger(-1);
        PrintStream originalErr = System.err;

        try {
            System.setErr(new PrintStream(new ByteArrayOutputStream()));

            // Non-verbose
            App.Trace traceNonVerbose = new App.Trace();
            traceNonVerbose.input = badFile;
            traceNonVerbose.exitHandler = exitCode::set;
            traceNonVerbose.verbose = false;
            traceNonVerbose.run();
            assertThat(exitCode.get()).isEqualTo(1);

            // Verbose
            App.Trace traceVerbose = new App.Trace();
            traceVerbose.input = badFile;
            traceVerbose.exitHandler = exitCode::set;
            traceVerbose.verbose = true;
            traceVerbose.run();
            assertThat(exitCode.get()).isEqualTo(1);
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("should handle error in ListBreakpoints.run with verbose=true and verbose=false")
    void shouldHandleListBreakpointsErrors() throws IOException {
        File badFile = File.createTempFile("bad", ".java");
        badFile.deleteOnExit();
        Files.writeString(badFile.toPath(), "class BadNoMain {}");

        AtomicInteger exitCode = new AtomicInteger(-1);
        PrintStream originalErr = System.err;

        try {
            System.setErr(new PrintStream(new ByteArrayOutputStream()));

            // Non-verbose
            App.ListBreakpoints lbNonVerbose = new App.ListBreakpoints();
            lbNonVerbose.input = badFile;
            lbNonVerbose.exitHandler = exitCode::set;
            lbNonVerbose.verbose = false;
            lbNonVerbose.run();
            assertThat(exitCode.get()).isEqualTo(1);

            // Verbose
            App.ListBreakpoints lbVerbose = new App.ListBreakpoints();
            lbVerbose.input = badFile;
            lbVerbose.exitHandler = exitCode::set;
            lbVerbose.verbose = true;
            lbVerbose.run();
            assertThat(exitCode.get()).isEqualTo(1);
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("should parse source with and without source root")
    void shouldParseSourceCorrectly() {
        App.Trace trace = new App.Trace();
        String source = "public class Main { public static void main(String[] args) {} }";

        CompilationUnit cuWithoutRoot = trace.parseSource(source, List.of());
        assertThat(cuWithoutRoot).isNotNull();

        CompilationUnit cuWithRoot = trace.parseSource(source, List.of(Path.of(".")));
        assertThat(cuWithRoot).isNotNull();
    }

    @Test
    @DisplayName("should format breakpoints in ANSI text mode")
    void shouldListBreakpointsInAnsiMode() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    System.out.println("Hello");
                  }
                }
                """;

        String output = executeCommand(App.ListBreakpoints::new, testProgram).get();
        assertThat(output).contains("b");
        assertThat(output).contains("System.out.println(\"Hello\");");
    }

    /** Ensure that JSON breakpoints are output correctly. */
    @Test
    public void testJsonBreakpointsCorrect() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    System.out.println("Hello world!");
                  }
                }
                """;

        String output = executeCommand(App.ListBreakpoints::new, testProgram, "--json").get();

        String expectedOutput = """
                [
                  {
                    "validBreakpoint": true,
                    "lineNumber": 1,
                    "lineContent": "public class Main {"
                  },
                  {
                    "validBreakpoint": false,
                    "lineNumber": 2,
                    "lineContent": "  public static void main(String[] args) {"
                  },
                  {
                    "validBreakpoint": true,
                    "lineNumber": 3,
                    "lineContent": "    System.out.println(\\"Hello world!\\");"
                  },
                  {
                    "validBreakpoint": true,
                    "lineNumber": 4,
                    "lineContent": "  }"
                  },
                  {
                    "validBreakpoint": false,
                    "lineNumber": 5,
                    "lineContent": "}"
                  }
                ]
                """;

        assertThatJson(output).when(IGNORING_EXTRA_FIELDS).withTolerance(0).isEqualTo(expectedOutput);
    }

    /** Ensure that the traced program's standard output is captured. */
    @Test
    public void testProgramStdoutCaptured() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    System.out.println("Hello world!");
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram).get();

        assertThatJson(output).when(IGNORING_EXTRA_FIELDS).withTolerance(0)
            .isEqualTo("{\"trace\":[{\"stdout\":\"Hello world!\\n\"}]}");
    }

    /** Ensure that method variables are detected during tracing and included in the serialization. */
    @Test
    public void testMethodVariablesDetected() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int a = 0;
                    byte b = 0;
                    short c = 0;
                    long d = 0;
                    float e = 0;
                    double f = 0;
                    boolean g = false;
                    char h = '\\0';
                    String i = "";
                    Object j = new Object();

                    // use variables so they aren't optimized out
                    System.out.printf("%s%s%s%s%s%s%s%s%s%s", a, b, c, d, e, f, g, h, i, j);
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "-v").get();

        String expectedOutput = """
                {
                  "trace": [
                    {
                      "stack_to_render": [
                        {
                          "ordered_varnames": [
                            "args",
                            "a",
                            "b",
                            "c",
                            "d",
                            "e",
                            "f",
                            "g",
                            "h",
                            "i",
                            "j"
                          ]
                        }
                      ]
                    }
                  ]
                }
                """;

        assertThatJson(output).when(IGNORING_EXTRA_FIELDS).withTolerance(0).isEqualTo(expectedOutput);
    }

    @Test
    @DisplayName("should trace with explicit breakpoints and accumulate options")
    void shouldTraceWithBreakpointsAndAccumulate() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 10;
                    x = 20;
                  }
                }
                """;

        // Trace single snapshot at breakpoint 4
        String outputSingle = executeCommand(App.Trace::new, testProgram, "-b=4", "--remove-main-args",
                "--inline-strings", "--remove-method-this").get();
        assertThat(outputSingle).contains("\"4\"");

        // Trace accumulated snapshots at breakpoint 4
        String outputAccumulated = executeCommand(App.Trace::new, testProgram, "-b=4", "--accumulate-breakpoints")
                .get();
        assertThat(outputAccumulated).contains("\"4\"");
    }

    @Test
    @DisplayName("should retain source metadata in every PythonTutor breakpoint trace")
    void shouldRetainBreakpointSourceMetadata() {
        String helper = "package demo;\nclass Unused {}\n";
        String main = """
                package demo;
                public class Main {
                  public static void main(String[] args) {
                    for (int i = 0; i < 3; i++) {
                      System.out.println(i);
                    }
                  }
                }
                """;
        String code = "// --- Unused.java ---\n" + helper + "// --- Main.java ---\n" + main;
        for (boolean accumulate : new boolean[] { false, true }) {
            String output = executeCommand(App.Trace::new, code, "-f=pytutor", "-b=5,7",
                    "--accumulate-breakpoints=" + accumulate).orElseThrow();
            var breakpoints = JsonParser.parseString(output).getAsJsonObject();
            for (String line : new String[] { "5", "7" }) {
                var value = breakpoints.get(line);
                var traces = new com.google.gson.JsonArray();
                if (accumulate) {
                    traces = value.getAsJsonArray();
                    assertThat(traces.size()).isEqualTo(line.equals("5") ? 3 : 1);
                } else {
                    traces.add(value);
                }
                for (var element : traces) {
                    var trace = element.getAsJsonObject();
                    assertThat(trace.get("code").getAsString()).isEqualTo(code);
                    assertThat(trace.get("entryFile").getAsString()).isEqualTo("demo/Main.java");
                    var sources = trace.getAsJsonObject("sources");
                    assertThat(sources.size()).isEqualTo(2);
                    assertThat(sources.get("demo/Main.java").getAsString()).isEqualTo(main);
                    assertThat(sources.get("demo/Unused.java").getAsString()).isEqualTo(helper);
                }
            }
        }
    }

    @Test
    @DisplayName("should trace with qualified breakpoints and comma-separated flags")
    void shouldTraceWithQualifiedBreakpoints() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 10;
                    x = 20;
                  }
                }
                """;
        String output = executeCommand(App.Trace::new, testProgram, "-b=Main.java:4", "--remove-main-args",
                "--inline-strings", "--remove-method-this").get();
        assertThat(output).contains("\"4\"");

        String outputSplit = executeCommand(App.Trace::new, testProgram, "-b=4,5", "--remove-main-args",
                "--inline-strings", "--remove-method-this").get();
        assertThat(outputSplit).contains("\"4\"");

        String boundedEnvelope = executeCommand(App.Trace::new, testProgram, "-b=4", "-a", "--result-envelope",
                "--remove-main-args", "--inline-strings", "--remove-method-this").get();
        assertThat(boundedEnvelope).contains("\"trace\":[");

        String boundedAllEnvelope = executeCommand(App.Trace::new, testProgram, "-a", "--result-envelope",
                "--remove-main-args", "--inline-strings", "--remove-method-this").get();
        assertThat(boundedAllEnvelope).contains("\"trace\":[");
    }

    @Test
    @DisplayName("should trace multi-file package code via input file")
    void shouldTraceMultiFilePackageCode(@org.junit.jupiter.api.io.TempDir Path tempDir) throws IOException {
        Path pkgDir = Files.createDirectories(tempDir.resolve("my/app"));
        Path helperPath = pkgDir.resolve("Helper.java");
        Path driverPath = pkgDir.resolve("Driver.java");

        Files.writeString(helperPath,
                "package my.app; public class Helper { public static int compute() { return 99; } }");

        String driverCode = """
                package my.app;
                public class Driver {
                    public static void main(String[] args) {
                        int res = Helper.compute();
                        System.out.println(res);
                    }
                }
                """;
        Files.writeString(driverPath, driverCode);

        App.Trace traceApp = new App.Trace();
        AtomicInteger exitCodeTrace = new AtomicInteger(-1);
        traceApp.exitHandler = exitCodeTrace::set;
        traceApp.verbose = true;

        CommandLine cmdTrace = new CommandLine(traceApp);
        PrintStream originalOut = System.out;
        ByteArrayOutputStream baosTrace = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baosTrace));
            int exitCode = cmdTrace.execute("-i", driverPath.toString());
            assertThat(exitCodeTrace.get()).isEqualTo(-1);
            assertThat(exitCode).isEqualTo(0);
            assertThat(baosTrace.toString()).contains("\"res\":99");
        } finally {
            System.setOut(originalOut);
        }

        // Also test list-breakpoints on multi-file package
        App.ListBreakpoints bpsApp = new App.ListBreakpoints();
        AtomicInteger exitCodeBps = new AtomicInteger(-1);
        bpsApp.exitHandler = exitCodeBps::set;
        bpsApp.verbose = true;

        CommandLine cmdBps = new CommandLine(bpsApp);
        ByteArrayOutputStream baosBps = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baosBps));
            int bpsExitCode = cmdBps.execute("-i", driverPath.toString(), "-j");
            assertThat(exitCodeBps.get()).isEqualTo(-1);
            assertThat(bpsExitCode).isEqualTo(0);
            assertThat(baosBps.toString()).contains("\"lineNumber\":4");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should trace multi-file project with qualified breakpoint selecting only matching file")
    void shouldTraceMultiFileQualifiedBreakpoint(@org.junit.jupiter.api.io.TempDir Path tempDir) throws IOException {
        Path pkgDir = Files.createDirectories(tempDir.resolve("my/app"));
        Path helperPath = pkgDir.resolve("Helper.java");
        Path driverPath = pkgDir.resolve("Driver.java");

        Files.writeString(helperPath, """
                package my.app;
                public class Helper {
                    public static int compute() {
                        int helperVal = 99;
                        return helperVal;
                    }
                }
                """);

        String driverCode = """
                package my.app;
                public class Driver {
                    public static void main(String[] args) {
                        int driverBefore = 10;
                        int res = Helper.compute();
                        int driverAfter = 20;
                        System.out.println(res);
                    }
                }
                """;
        Files.writeString(driverPath, driverCode);

        App.Trace traceApp = new App.Trace();
        AtomicInteger exitCodeTrace = new AtomicInteger(-1);
        traceApp.exitHandler = exitCodeTrace::set;
        traceApp.verbose = true;

        CommandLine cmdTrace = new CommandLine(traceApp);
        PrintStream originalOut = System.out;
        ByteArrayOutputStream baosTrace = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baosTrace));
            int exitCode = cmdTrace.execute("-i", driverPath.toString(), "-b=Helper.java:5");
            assertThat(exitCodeTrace.get()).isEqualTo(-1);
            assertThat(exitCode).isEqualTo(0);
            String output = baosTrace.toString();
            assertThat(output).contains("\"helperVal\":99");
            assertThat(output).doesNotContain("\"driverAfter\":20");
            assertThat(output).contains("\"file\":\"my/app/Helper.java\"");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should retain all multi-file same-line breakpoint snapshots in CLI output")
    void shouldRetainMultiFileSameLineBreakpointsInCli(@org.junit.jupiter.api.io.TempDir Path tempDir)
            throws IOException {
        Path pkgDir = Files.createDirectories(tempDir.resolve("my/app"));
        Path helperPath = pkgDir.resolve("Helper.java");
        Path driverPath = pkgDir.resolve("Driver.java");

        Files.writeString(helperPath, """
                package my.app;
                public class Helper {
                    public static int compute() {
                        int helperVal = 99;
                        return helperVal;
                    }
                }
                """);

        String driverCode = """
                package my.app;
                public class Driver {
                    public static void main(String[] args) {
                        int driverVal = 10;
                        int res = Helper.compute();
                        System.out.println(res);
                    }
                }
                """;
        Files.writeString(driverPath, driverCode);

        App.Trace modernApp = new App.Trace();
        CommandLine cmdModern = new CommandLine(modernApp);
        ByteArrayOutputStream baosModern = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(baosModern));
            int exitCode = cmdModern.execute("-i", driverPath.toString(), "-f=modern",
                    "-b=Helper.java:4,Driver.java:4");
            assertThat(exitCode).isEqualTo(0);
            String modernOutput = baosModern.toString();
            assertThat(modernOutput).contains("\"file\": \"my/app/Helper.java\"");
            assertThat(modernOutput).contains("\"file\": \"my/app/Driver.java\"");
        } finally {
            System.setOut(originalOut);
        }

        App.Trace pyTutorApp = new App.Trace();
        CommandLine cmdPyTutor = new CommandLine(pyTutorApp);
        ByteArrayOutputStream baosPyTutor = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baosPyTutor));
            int exitCode = cmdPyTutor.execute("-i", driverPath.toString(), "-b=Helper.java:4,Driver.java:4");
            assertThat(exitCode).isEqualTo(0);
            String pyTutorOutput = baosPyTutor.toString();
            assertThat(pyTutorOutput).contains("\"func_name\":\"compute\"");
            assertThat(pyTutorOutput).contains("\"func_name\":\"main\"");
            assertThat(pyTutorOutput).contains("\"driverVal\":10");
            assertThat(pyTutorOutput).contains("\"file\":\"my/app/Helper.java\"");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("should trace all breakpoints chronologically without explicit -b flags")
    void shouldTraceAllBreakpointsWithoutBFlags() {
        String testProgram = """
                public class LoopMain {
                  public static void main(String[] args) {
                    int count = 0;
                    for (int i = 0; i < 2; i++) {
                      count += 1;
                    }
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "-a").get();
        assertThat(output).contains("\"trace\":[");
        // Verify that multiple chronological steps exist in the trace array
        assertThat(output).contains("\"count\":0");
        assertThat(output).contains("\"count\":1");
        assertThat(output).contains("\"count\":2");
    }

    @Test
    @DisplayName("should trace all specified breakpoints chronologically with -b flags")
    void shouldTraceAllBreakpointsWithBFlags() {
        String testProgram = """
                public class MultiBpMain {
                  public static void main(String[] args) {
                    int a = 10;
                    int b = 20;
                    int c = a + b;
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "-b=3", "-b=4", "--all-breakpoints").get();
        assertThat(output).contains("\"trace\":[");
        assertThat(output).contains("\"a\":10");
    }

    @Test
    @DisplayName("should trace multi-file stream provided via stdin chronologically")
    void shouldTraceMultiFileStdinStream() {
        String multiFileStream = """
                // --- cs1302/calc/MathOps.java ---
                package cs1302.calc;
                public class MathOps {
                    public static int add(int a, int b) {
                        return a + b;
                    }
                }
                // --- cs1302/calc/Driver.java ---
                package cs1302.calc;
                public class Driver {
                    public static void main(String[] args) {
                        int res = MathOps.add(3, 4);
                        System.out.println(res);
                    }
                }
                """;

        String output = executeCommand(App.Trace::new, multiFileStream, "-a").get();
        assertThat(output).contains("\"trace\":[");
        assertThat(output).contains("\"res\":7");
        assertThat(output).contains("// --- cs1302/calc/MathOps.java ---");
        assertThat(output).contains("\"file\":\"cs1302/calc/MathOps.java\"");
        assertThat(output).contains("\"file\":\"cs1302/calc/Driver.java\"");
    }

    @Test
    @DisplayName("should list breakpoints for multi-file stream provided via stdin in json format")
    void shouldListBreakpointsMultiFileStdinStream() {
        String multiFileStream = """
                // --- cs1302/calc/MathOps.java ---
                package cs1302.calc;
                public class MathOps {
                    public static int add(int a, int b) {
                        return a + b;
                    }
                }
                // --- cs1302/calc/Driver.java ---
                package cs1302.calc;
                public class Driver {
                    public static void main(String[] args) {
                        int res = MathOps.add(3, 4);
                    }
                }
                """;

        String output = executeCommand(App.ListBreakpoints::new, multiFileStream, "-j").get();
        assertThat(output).contains("\"lineNumber\":");
        assertThat(output).contains("\"validBreakpoint\":");
        assertThat(output).contains("\"file\":\"cs1302/calc/MathOps.java\"");
        assertThat(output).contains("\"file\":\"cs1302/calc/Driver.java\"");
    }

    @Test
    @DisplayName("should list breakpoints for multi-file stream provided via stdin in text format")
    void shouldListBreakpointsMultiFileStdinStreamText() {
        String multiFileStream = """
                // --- cs1302/calc/MathOps.java ---
                package cs1302.calc;
                public class MathOps {
                    public static int add(int a, int b) {
                        return a + b;
                    }
                }
                // --- cs1302/calc/Driver.java ---
                package cs1302.calc;
                public class Driver {
                    public static void main(String[] args) {
                        int res = MathOps.add(3, 4);
                    }
                }
                """;

        String output = executeCommand(App.ListBreakpoints::new, multiFileStream).get();
        assertThat(output).contains("// --- cs1302/calc/MathOps.java ---");
        assertThat(output).contains("// --- cs1302/calc/Driver.java ---");
        assertThat(output).contains("b");
    }

    @Test
    @DisplayName("should trace with --format=modern for single snapshot")
    void shouldTraceModernSingleSnapshot() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 42;
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "-f=modern").get();
        assertThat(output).contains("\"format\": \"modern\"");
        assertThat(output).contains("\"steps\":");
        assertThat(output).contains("\"name\": \"x\"");
        assertThat(output).contains("\"value\": 42");
    }

    @Test
    @DisplayName("should trace with --format=modern and -a for chronological execution")
    void shouldTraceModernChronological() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 10;
                    int y = 20;
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--format=modern", "-a").get();
        assertThat(output).contains("\"format\": \"modern\"");
        assertThat(output).contains("\"steps\":");
        assertThat(output).contains("\"step\": 1");
    }

    @Test
    @DisplayName("should trace with --format=modern and explicit breakpoints")
    void shouldTraceModernBreakpoints() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 10;
                    x = 20;
                  }
                }
                """;

        String outputSingle = executeCommand(App.Trace::new, testProgram, "-f", "modern", "-b=4").get();
        assertThat(outputSingle).contains("\"format\": \"modern\"");
        assertThat(outputSingle).contains("\"breakpoints\":");
        assertThat(outputSingle).contains("\"4\":");

        String outputAccum = executeCommand(App.Trace::new, testProgram, "-f=modern", "-b=4",
                "--accumulate-breakpoints").get();
        assertThat(outputAccum).contains("\"format\": \"modern\"");
        assertThat(outputAccum).contains("\"breakpoints\":");
    }

    @Test
    @DisplayName("should trace with --type-style=simple")
    void shouldTraceWithTypeStyleSimple() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    String msg = "hello";
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--type-style=simple").get();
        assertThat(output).contains("\"type\":\"String\"");
        assertThat(output).doesNotContain("\"type\":\"java.lang.String\"");
    }

    @Test
    @DisplayName("should trace with --type-style=fqn")
    void shouldTraceWithTypeStyleFqn() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    String msg = "hello";
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--type-style=fqn").get();
        assertThat(output).contains("\"type\":\"java.lang.String\"");
    }

    @Test
    @DisplayName("should trace modern format with --type-style=simple")
    void shouldTraceModernWithTypeStyleSimple() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    String msg = "hello";
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "-f=modern", "--type-style=simple").get();
        assertThat(output).contains("\"type\": \"String\"");
        assertThat(output).doesNotContain("\"type\": \"java.lang.String\"");
    }

    @Test
    @DisplayName("should format trace output as pretty JSON when --pretty or -p is specified")
    void shouldTraceWithPrettyPrinting() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 42;
                  }
                }
                """;

        String defaultOutput = executeCommand(App.Trace::new, testProgram).get();
        assertThat(defaultOutput.trim().lines().count()).isEqualTo(1);

        String prettyOutput = executeCommand(App.Trace::new, testProgram, "--pretty").get();
        assertThat(prettyOutput.trim().lines().count()).isGreaterThan(1);
        assertThat(prettyOutput).contains("\n  ");

        String shortFlagOutput = executeCommand(App.Trace::new, testProgram, "-p").get();
        assertThat(shortFlagOutput.trim().lines().count()).isGreaterThan(1);
    }

    @Test
    @DisplayName("should format modern trace output as pretty JSON when --pretty is specified")
    void shouldTraceModernWithPrettyPrinting() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 42;
                  }
                }
                """;

        String prettyOutput = executeCommand(App.Trace::new, testProgram, "-f=modern", "--pretty").get();
        assertThat(prettyOutput.trim().lines().count()).isGreaterThan(1);
        assertThat(prettyOutput).contains("\n  ");
        assertThat(prettyOutput).contains("\"format\": \"modern\"");
    }

    @Test
    @DisplayName("should format list-breakpoints JSON output as pretty JSON when --pretty is specified")
    void shouldListBreakpointsWithPrettyPrinting() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {
                    int x = 42;
                  }
                }
                """;

        String compactOutput = executeCommand(App.ListBreakpoints::new, testProgram, "--json").get();
        assertThat(compactOutput.trim().lines().count()).isEqualTo(1);

        String prettyOutput = executeCommand(App.ListBreakpoints::new, testProgram, "-j", "-p").get();
        assertThat(prettyOutput.trim().lines().count()).isGreaterThan(1);
        assertThat(prettyOutput).contains("\n  ");
    }

    @Test
    @DisplayName("should trace program with inline standard input")
    void shouldTraceWithInlineStdin() {
        String testProgram = """
                import java.util.Scanner;
                public class Main {
                  public static void main(String[] args) {
                    Scanner s = new Scanner(System.in);
                    String token = s.next();
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--stdin=hello", "-f=pytutor").get();
        assertThat(output).contains("\"stdin\":\"hello\"");
        assertThat(output).contains("\"token\"");
        assertThat(output).contains("\"hello\"");
    }

    @Test
    @DisplayName("should trace program with stdin file input")
    void shouldTraceWithStdinFile() throws IOException {
        String testProgram = """
                import java.util.Scanner;
                public class Main {
                  public static void main(String[] args) {
                    Scanner s = new Scanner(System.in);
                    int number = s.nextInt();
                  }
                }
                """;

        File tempStdin = File.createTempFile("tracer-stdin", ".txt");
        tempStdin.deleteOnExit();
        Files.writeString(tempStdin.toPath(), "1302");

        String output = executeCommand(App.Trace::new, testProgram, "--stdin-file=" + tempStdin.getAbsolutePath(),
                "-f=modern").get();
        assertThat(output).contains("\"stdin\": \"1302\"");
        assertThat(output).contains("\"number\"");
        assertThat(output).contains("1302");
    }

    @Test
    @DisplayName("should reject both --stdin and --stdin-file")
    void shouldRejectBothStdinAndStdinFile() throws IOException {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) {}
                }
                """;

        File tempStdin = File.createTempFile("tracer-stdin", ".txt");
        tempStdin.deleteOnExit();
        Files.writeString(tempStdin.toPath(), "test");

        AtomicInteger exitCode = new AtomicInteger(0);
        App.Trace app = new App.Trace();
        app.exitHandler = exitCode::set;
        CommandLine cmd = new CommandLine(app);

        File tempFile = File.createTempFile("cs1302-tracer", ".java");
        tempFile.deleteOnExit();
        Files.writeString(tempFile.toPath(), testProgram);

        cmd.execute("--input=" + tempFile.getCanonicalPath(), "--stdin=inline",
                "--stdin-file=" + tempStdin.getAbsolutePath());

        assertThat(exitCode.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("should trace program with preview features and instance main")
    void shouldTracePreviewFeatureWithIO() {
        String testProgram;
        if (Runtime.version().feature() >= 23) {
            testProgram = """
                    public class Main {
                      void main() {
                        String name = IO.readln("Enter name: ");
                        IO.println("Hello " + name);
                      }
                    }
                    """;
        } else {
            testProgram = """
                    public class Main {
                      void main() {
                        int x = 42;
                      }
                    }
                    """;
        }

        String output = executeCommand(App.Trace::new, testProgram, "--stdin=Java", "-f=pytutor", "-v").get();
        assertThat(output).contains("\"stdin\":\"Java\"");
        if (Runtime.version().feature() >= 23) {
            assertThat(output).contains("\"name\"");
            assertThat(output).contains("\"Java\"");
        } else {
            assertThat(output).contains("\"x\"");
            assertThat(output).contains("42");
        }
    }

    @Test
    @DisplayName("should trace stdin consumption across multiple scanner reads in modern format")
    void shouldTraceStdinConsumptionAcrossScannerReads() {
        String testProgram = """
                import java.util.Scanner;
                public class Main {
                  public static void main(String[] args) {
                    Scanner s = new Scanner(System.in);
                    int a = s.nextInt();
                    String b = s.next();
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--stdin=10  hello", "-b=5", "-b=6", "-b=7",
                "--accumulate-breakpoints", "-f=modern").get();
        assertThat(output).contains("\"stdinConsumed\": \"10\"");
        assertThat(output).contains("\"stdinOffset\": 2");
        assertThat(output).contains("\"stdinConsumed\": \"10  hello\"");
        assertThat(output).contains("\"stdinOffset\": 9");
    }

    @Test
    @DisplayName("should trace stdin consumption with BufferedReader in pytutor format")
    void shouldTraceStdinConsumptionWithBufferedReader() {
        String testProgram = """
                import java.io.BufferedReader;
                import java.io.InputStreamReader;
                public class Main {
                  public static void main(String[] args) throws Exception {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                    String line = reader.readLine();
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--stdin=first line\nsecond line", "-f=pytutor")
                .get();
        assertThat(output).contains("\"stdinConsumed\":\"first line\\n\"");
        assertThat(output).contains("\"stdinOffset\":11");
    }

    @Test
    @DisplayName("should trace stdin consumption with raw System.in.read")
    void shouldTraceStdinConsumptionWithRawInputStream() {
        String testProgram = """
                public class Main {
                  public static void main(String[] args) throws Exception {
                    int b1 = System.in.read();
                    int b2 = System.in.read();
                  }
                }
                """;

        String output = executeCommand(App.Trace::new, testProgram, "--stdin=hi", "-b=3", "-b=4", "-b=5",
                "--accumulate-breakpoints", "-f=modern").get();
        assertThat(output).contains("\"stdinConsumed\": \"h\"");
        assertThat(output).contains("\"stdinOffset\": 1");
        assertThat(output).contains("\"stdinConsumed\": \"hi\"");
        assertThat(output).contains("\"stdinOffset\": 2");
    }

    @Test
    void ignoresReadersUnrelatedToStdin() {
        String program = """
                public class Main {
                  public static void main(String[] args) throws Exception {
                    String a = new java.util.Scanner("hello").next();
                    String b = new java.io.BufferedReader(new java.io.StringReader("hello")).readLine();
                    System.out.println(a + b);
                  }
                }
                """;
        var trace = com.google.gson.JsonParser
                .parseString(
                        executeCommand(App.Trace::new, program, "--stdin=hello hello", "-a", "-f=modern").orElseThrow())
                .getAsJsonObject();
        for (var step : trace.getAsJsonArray("steps")) {
            assertThat(step.getAsJsonObject().get("stdinOffset").getAsInt()).isZero();
        }
    }

    @Test
    void tracksCachedNumericTokenWithoutCountingLookahead() {
        String program = """
                public class Main {
                  public static void main(String[] args) {
                    java.util.Scanner s = new java.util.Scanner(System.in);
                    boolean ready = s.hasNextInt();
                    int value = s.nextInt();
                    System.out.println(value);
                  }
                }
                """;
        var trace = com.google.gson.JsonParser
                .parseString(
                        executeCommand(App.Trace::new, program, "--stdin=+0010 20", "-a", "-f=modern").orElseThrow())
                .getAsJsonObject();
        for (var element : trace.getAsJsonArray("steps")) {
            var step = element.getAsJsonObject();
            int line = step.get("line").getAsInt();
            assertThat(step.get("stdinOffset").getAsInt()).isEqualTo(line <= 5 ? 0 : 5);
        }
    }

    @Test
    void countsRepeatedIoLinesOncePerPublicRead() {
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() >= 25);
        String program = """
                public class Main {
                  public static void main(String[] args) {
                    String a = java.lang.IO.readln("prompt: ");
                    String b = java.lang.IO.readln();
                    String c = java.lang.IO.readln();
                    String d = java.lang.IO.readln();
                    System.out.println(a + b + c + d);
                  }
                }
                """;
        var trace = com.google.gson.JsonParser.parseString(
                executeCommand(App.Trace::new, program, "--stdin=é\r\né\r\n\n", "-a", "-f=modern").orElseThrow())
                .getAsJsonObject();
        for (var element : trace.getAsJsonArray("steps")) {
            var step = element.getAsJsonObject();
            int line = step.get("line").getAsInt();
            int expected = line <= 3 ? 0 : line == 4 ? 3 : line == 5 ? 6 : 7;
            assertThat(step.get("stdinOffset").getAsInt()).as("line %s", line).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("should trace enum with and without eval-enum-hash option")
    void shouldTraceEnumWithAndWithoutEvalEnumHash() {
        String testProgram = """
                public class Main {
                  enum Fruit { APPLE, BANANA }
                  public static void main(String[] args) {
                    Fruit f = Fruit.APPLE;
                    System.out.println(f);
                  }
                }
                """;

        String outputDefault = executeCommand(App.Trace::new, testProgram, "-b=5", "-f=pytutor").get();
        assertThat(outputDefault).contains("\"Main$Fruit.APPLE\"");
        // Default evaluates non-zero hash
        assertThat(outputDefault).doesNotContain("[\"hash\",0]");

        String outputNoEval = executeCommand(App.Trace::new, testProgram, "-b=5", "-f=pytutor", "--no-eval-enum-hash")
                .get();
        // Disabled keeps hash as 0
        assertThat(outputNoEval).contains("\"Main$Fruit.APPLE\"");
        assertThat(outputNoEval).contains("[\"hash\",0]");
    }

    @Test
    @DisplayName("should forward program arguments after -- and echo them in ordinary and envelope output")
    void shouldForwardProgramArgumentsAfterDashDash() {
        String greet = """
                public class Greet {
                    public static void main(String[] args) {
                        if (args.length != 1) {
                            throw new IllegalArgumentException("expected 1 argument, got " + args.length);
                        }
                        String name = args[0];
                        System.out.println("Hello, " + name);
                    }
                }
                """;
        String modernOut = executeCommand(App.Trace::new, greet, "-f=modern", "--", "Ada").orElseThrow();
        var modernJson = com.google.gson.JsonParser.parseString(modernOut).getAsJsonObject();
        assertThat(modernJson.getAsJsonArray("args")).hasSize(1);
        assertThat(modernJson.getAsJsonArray("args").get(0).getAsString()).isEqualTo("Ada");
        assertThat(modernJson.getAsJsonArray("steps").get(0).getAsJsonObject().get("stdout").getAsString())
                .isEqualTo("Hello, Ada" + System.lineSeparator());

        String pytutorOut = executeCommand(App.Trace::new, greet, "-f=pytutor", "--remove-main-args", "--", "Ada")
                .orElseThrow();
        var pytutorJson = com.google.gson.JsonParser.parseString(pytutorOut).getAsJsonObject();
        assertThat(pytutorJson.getAsJsonArray("args").get(0).getAsString()).isEqualTo("Ada");
        var mainFrame = pytutorJson.getAsJsonArray("trace").get(0).getAsJsonObject()
                .getAsJsonArray("stack_to_render").get(0).getAsJsonObject();
        assertThat(mainFrame.getAsJsonObject("encoded_locals").has("args")).isFalse();
        assertThat(pytutorJson.getAsJsonArray("trace").get(0).getAsJsonObject().get("stdout").getAsString())
                .isEqualTo("Hello, Ada" + System.lineSeparator());

        String multiArgs = """
                public class Echo {
                    public static void main(String[] args) {
                        System.out.print(String.join("|", args));
                    }
                }
                """;
        String envelopeOut = executeCommand(App.Trace::new, multiArgs, "-f=modern", "--result-envelope",
                "--", "-v", "two words", "").orElseThrow();
        var envelopeJson = com.google.gson.JsonParser.parseString(envelopeOut).getAsJsonObject();
        assertThat(envelopeJson.get("status").getAsString()).isEqualTo("completed");
        assertThat(envelopeJson.get("stdout").getAsString()).isEqualTo("-v|two words|");
        assertThat(envelopeJson.getAsJsonArray("args")).extracting(com.google.gson.JsonElement::getAsString)
                .containsExactly("-v", "two words", "");
        assertThat(envelopeJson.getAsJsonObject("trace").getAsJsonArray("args"))
                .isEqualTo(envelopeJson.getAsJsonArray("args"));

        // Envelope on compile error has trace: null but still echoes args
        String compileErrOut = executeCommand(App.Trace::new, "public class Broken { !!! }", "-f=modern",
                "--result-envelope", "--", "Ada").orElseThrow();
        var compileErrJson = com.google.gson.JsonParser.parseString(compileErrOut).getAsJsonObject();
        assertThat(compileErrJson.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(compileErrJson.get("trace").isJsonNull()).isTrue();
        assertThat(compileErrJson.getAsJsonArray("args")).extracting(com.google.gson.JsonElement::getAsString)
                .containsExactly("Ada");
    }
}
