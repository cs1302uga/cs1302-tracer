package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class SourcePathCliIntegrationTest {

    private record CliOutcome(int exitCode, String stdout, String stderr) {}

    private static CliOutcome runCommand(App.CommandBase command, String... args) {
        AtomicInteger exitCode = new AtomicInteger(0);
        command.exitHandler = exitCode::set;
        new CommandLine(command).parseArgs(args);
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(outBytes, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBytes, true, StandardCharsets.UTF_8));
            command.run();
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        return new CliOutcome(exitCode.get(), outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static Set<String> modernFrameFiles(JsonObject traceObject) {
        Set<String> files = new HashSet<>();
        for (JsonElement stepElem : traceObject.getAsJsonArray("steps")) {
            for (JsonElement frameElem : stepElem.getAsJsonObject().getAsJsonArray("callStack")) {
                files.add(frameElem.getAsJsonObject().get("file").getAsString());
            }
        }
        return files;
    }

    @Test
    void defaultPackageFolderCompilesAndOverridesInPlaceClassFiles(@TempDir Path directory) throws Exception {
        Path flat = Files.createDirectories(directory.resolve("flat"));
        Path driver = Files.writeString(flat.resolve("Driver.java"), """
                public class Driver {
                    public static void main(String[] args) {
                        System.out.println(Helper.msg());
                    }
                }
                """);
        Path helper = Files.writeString(flat.resolve("Helper.java"), """
                public class Helper {
                    public static String msg() {
                        return "v1";
                    }
                }
                """);

        // (a1) Default-package single-file input discovers Helper.java beside Driver.java.
        CliOutcome a1 = runCommand(new App.Trace(), "-f", "modern", "-a", "--result-envelope",
                "-i", driver.toString());
        assertThat(a1.exitCode()).isZero();
        JsonObject env1 = JsonParser.parseString(a1.stdout()).getAsJsonObject();
        assertThat(env1.get("status").getAsString()).isEqualTo("completed");
        assertThat(env1.get("stdout").getAsString()).isEqualTo("v1" + System.lineSeparator());
        assertThat(modernFrameFiles(env1.getAsJsonObject("trace"))).contains("Driver.java", "Helper.java");

        // (a2/a3) Compile in place, make Helper.class newer than edited Helper.java, and pass --class-path flat.
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "21", "-d", flat.toString(), driver.toString(), helper.toString())).isZero();
        Files.writeString(helper, """
                public class Helper {
                    public static String msg() {
                        return "v2";
                    }
                }
                """);
        Files.setLastModifiedTime(helper, FileTime.from(Instant.now().minusSeconds(60)));
        Files.setLastModifiedTime(flat.resolve("Helper.class"), FileTime.from(Instant.now().plusSeconds(60)));

        CliOutcome a3 = runCommand(new App.Trace(), "-f", "modern", "-a", "--result-envelope",
                "-i", driver.toString(), "--class-path", flat.toString());
        assertThat(a3.exitCode()).isZero();
        JsonObject env3 = JsonParser.parseString(a3.stdout()).getAsJsonObject();
        assertThat(env3.get("status").getAsString()).isEqualTo("completed");
        assertThat(env3.get("stdout").getAsString()).isEqualTo("v2" + System.lineSeparator());
        assertThat(modernFrameFiles(env3.getAsJsonObject("trace"))).contains("Driver.java", "Helper.java");
    }

    @Test
    void explicitSourcePathSupportsMismatchedPackagesMultipleRootsAndListBreakpoints(@TempDir Path directory)
            throws Exception {
        // (b) Package line does not match folder hierarchy.
        Path src = Files.createDirectories(directory.resolve("src"));
        Path appDir = Files.createDirectories(src.resolve("cs1302/app"));
        Path utilDir = Files.createDirectories(src.resolve("cs1302/util"));
        Path mismatchedDriver = Files.writeString(appDir.resolve("Driver.java"), """
                package app;

                import cs1302.util.Helper;

                public class Driver {
                    public static void main(String[] args) {
                        System.out.println(Helper.msg());
                    }
                }
                """);
        Files.writeString(utilDir.resolve("Helper.java"), """
                package cs1302.util;

                public class Helper {
                    public static String msg() {
                        return "util";
                    }
                }
                """);

        CliOutcome b = runCommand(new App.Trace(), "-f", "modern", "-a", "--result-envelope",
                "--source-path", src.toString(), "-i", mismatchedDriver.toString());
        assertThat(b.exitCode()).isZero();
        JsonObject envB = JsonParser.parseString(b.stdout()).getAsJsonObject();
        assertThat(envB.get("status").getAsString()).isEqualTo("completed");
        assertThat(envB.get("stdout").getAsString()).isEqualTo("util" + System.lineSeparator());
        assertThat(modernFrameFiles(envB.getAsJsonObject("trace")))
                .contains("app/Driver.java", "cs1302/util/Helper.java");

        // (c) Two source roots: src/test/java calls src/main/java, tested with list separator and repeated flags.
        Path mainRoot = Files.createDirectories(directory.resolve("mvn/src/main/java"));
        Path testRoot = Files.createDirectories(directory.resolve("mvn/src/test/java"));
        Files.createDirectories(mainRoot.resolve("cs1302/util"));
        Files.createDirectories(testRoot.resolve("cs1302/app"));
        Files.writeString(mainRoot.resolve("cs1302/util/Helper.java"), """
                package cs1302.util;

                public class Helper {
                    public static String msg() {
                        return "mvn-util";
                    }
                }
                """);
        Path testDriver = Files.writeString(testRoot.resolve("cs1302/app/Driver.java"), """
                package cs1302.app;

                import cs1302.util.Helper;

                public class Driver {
                    public static void main(String[] args) {
                        System.out.println(Helper.msg());
                    }
                }
                """);

        CliOutcome cJoined = runCommand(new App.Trace(), "-f", "modern", "-a",
                "--source-path", mainRoot + File.pathSeparator + testRoot, "-i", testDriver.toString());
        assertThat(cJoined.exitCode()).isZero();
        JsonObject traceC = JsonParser.parseString(cJoined.stdout()).getAsJsonObject();
        assertThat(modernFrameFiles(traceC)).contains("cs1302/app/Driver.java", "cs1302/util/Helper.java");

        CliOutcome cRepeated = runCommand(new App.Trace(), "-f", "modern", "-a", "--result-envelope",
                "--source-path", mainRoot.toString(), "--source-path", testRoot.toString(),
                "-i", testDriver.toString());
        assertThat(cRepeated.exitCode()).isZero();
        JsonObject envC = JsonParser.parseString(cRepeated.stdout()).getAsJsonObject();
        assertThat(envC.get("status").getAsString()).isEqualTo("completed");
        assertThat(envC.get("stdout").getAsString()).isEqualTo("mvn-util" + System.lineSeparator());

        // list-breakpoints inherits --source-path from CommandBase.
        CliOutcome listOk = runCommand(new App.ListBreakpoints(), "--json",
                "--source-path", mainRoot + File.pathSeparator + testRoot, "-i", testDriver.toString());
        assertThat(listOk.exitCode()).isZero();
        assertThat(JsonParser.parseString(listOk.stdout()).getAsJsonArray()).isNotEmpty();
    }

    @Test
    void missingSourcePathAndDisallowedModesFailCleanly(@TempDir Path directory) throws Exception {
        Path driver = Files.writeString(directory.resolve("Driver.java"), """
                public class Driver {
                    public static void main(String[] args) {
                        int ok = 1;
                    }
                }
                """);
        Path missing = directory.resolve("no-such-dir");

        // Missing --source-path directory fails preparation in ordinary trace (exit 1).
        CliOutcome ordinaryMissing = runCommand(new App.Trace(), "--source-path", missing.toString(),
                "-i", driver.toString());
        assertThat(ordinaryMissing.exitCode()).isEqualTo(1);
        assertThat(ordinaryMissing.stderr()).contains("no-such-dir");

        // Missing --source-path directory fails preparation in envelope trace (exit 1, compile_error).
        CliOutcome envelopeMissing = runCommand(new App.Trace(), "--result-envelope",
                "--source-path", missing.toString(), "-i", driver.toString());
        assertThat(envelopeMissing.exitCode()).isEqualTo(1);
        JsonObject envMissing = JsonParser.parseString(envelopeMissing.stdout()).getAsJsonObject();
        assertThat(envMissing.get("status").getAsString()).isEqualTo("failed");
        assertThat(envMissing.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(envMissing.get("phase").getAsString()).isEqualTo("compile");

        // Non-directory --source-path entry fails preparation in list-breakpoints (exit 1).
        CliOutcome listNonDir = runCommand(new App.ListBreakpoints(), "--source-path", driver.toString(),
                "-i", driver.toString());
        assertThat(listNonDir.exitCode()).isEqualTo(1);
        assertThat(listNonDir.stderr()).contains("not a directory");

        // --source-path with --result-envelope --inspection FIELDS is rejected as a usage error (exit 2).
        CliOutcome fieldsRejected = runCommand(new App.Trace(), "--result-envelope", "--inspection", "FIELDS",
                "--source-path", directory.toString(), "-i", driver.toString());
        assertThat(fieldsRejected.exitCode()).isEqualTo(2);
        assertThat(fieldsRejected.stderr()).contains("--source-path");

        // --source-path with --multithread --format modern is rejected as a usage error (exit 2).
        CliOutcome multithreadRejected = runCommand(new App.Trace(), "--multithread", "--format", "modern",
                "--source-path", directory.toString(), "-i", driver.toString());
        assertThat(multithreadRejected.exitCode()).isEqualTo(2);
        assertThat(multithreadRejected.stderr()).contains("--source-path");

        // Empty --source-path component resolves to working directory without failing.
        CliOutcome emptyComponent = runCommand(new App.Trace(), "--source-path", "", "-i", driver.toString());
        assertThat(emptyComponent.exitCode()).isZero();
    }
}
