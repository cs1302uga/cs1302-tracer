package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An unreadable {@code --stdin-file} must fail like a missing {@code --input} file: a failed envelope with
 * {@code --result-envelope}, otherwise one stderr line, and exit status 1 either way.
 */
class StdinFileTest {

    private static final String ECHO = """
            import java.util.Scanner;

            public class Echo {
                public static void main(String[] args) {
                    Scanner in = new Scanner(System.in);
                    String line = in.nextLine();
                    System.out.println(line.length() + " chars, first U+" + Integer.toHexString(line.charAt(0)));
                }
            }
            """;

    /** Exit status, stdout, and stderr of one in-process {@code trace} run. */
    private record Run(int status, String stdout, String stderr) {

        JsonObject json() {
            return JsonParser.parseString(stdout).getAsJsonObject();
        }

    }

    private static Run trace(String... options) {
        var app = new App.Trace();
        var status = new AtomicInteger();
        app.exitHandler = status::set;
        new picocli.CommandLine(app).parseArgs(options);
        InputStream oldInput = System.in;
        PrintStream oldOutput = System.out;
        PrintStream oldError = System.err;
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(ECHO.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            app.run();
        } finally {
            System.setIn(oldInput);
            System.setOut(oldOutput);
            System.setErr(oldError);
        }
        return new Run(status.get(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static Run envelope(String... options) {
        var arguments = new ArrayList<>(List.of("--result-envelope", "-f", "modern", "-a"));
        arguments.addAll(List.of(options));
        return trace(arguments.toArray(String[]::new));
    }

    /**
     * Asserts the failed envelope that a missing {@code --input} file produces, with the given diagnostic.
     *
     * @param run Envelope run.
     * @param missingInput Envelope from a missing {@code --input}, for the field set.
     * @param diagnostic Expected diagnostic line.
     */
    private static void assertSourceFailure(Run run, JsonObject missingInput, String diagnostic) {
        assertThat(run.status()).isEqualTo(1);
        assertThat(run.stderr()).isEmpty();
        JsonObject result = run.json();
        assertThat(result.keySet()).isEqualTo(missingInput.keySet());
        assertThat(result.get("status").getAsString()).isEqualTo("failed");
        assertThat(result.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("source");
        assertThat(result.get("complete").getAsBoolean()).isFalse();
        assertThat(result.get("trace")).satisfiesAnyOf(
                trace -> assertThat(trace).isNull(), trace -> assertThat(trace.isJsonNull()).isTrue());
        assertThat(result.getAsJsonArray("diagnostics").asList()).map(JsonElement::getAsString)
                .containsExactly(diagnostic);
    }

    private static JsonObject missingInput(Path directory) {
        Run run = envelope("-i", directory.resolve("Missing.java").toString());
        assertThat(run.status()).isEqualTo(1);
        JsonObject result = run.json();
        assertThat(result.get("stopReason").getAsString()).isEqualTo("compile_error");
        assertThat(result.get("phase").getAsString()).isEqualTo("source");
        return result;
    }

    private static String reason(Path file, String reason) {
        return "cannot read --stdin-file " + file + ": " + reason;
    }

    @Test
    void missingFileProducesFailedSourceEnvelope(@TempDir Path directory) {
        Path file = directory.resolve("missing.txt");
        assertSourceFailure(envelope("--stdin-file", file.toString()), missingInput(directory),
                reason(file, "no such file"));
    }

    @Test
    void directoryProducesFailedSourceEnvelope(@TempDir Path directory) throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        assertSourceFailure(envelope("--stdin-file", folder.toString()), missingInput(directory),
                reason(folder, "not a regular file"));
    }

    @Test
    void unreadableFileProducesFailedSourceEnvelope(@TempDir Path directory) throws IOException {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permissions are required");
        Path file = Files.writeString(directory.resolve("noread.txt"), "6\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(file), "the current user can read a file without permission (root)");
            assertSourceFailure(envelope("--stdin-file", file.toString()), missingInput(directory),
                    reason(file, "access denied"));
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void utf16WithByteOrderMarkProducesFailedSourceEnvelope(@TempDir Path directory) throws IOException {
        // What Windows PowerShell 5.1's > operator writes.
        Path file = Files.write(directory.resolve("utf16.txt"), new byte[] { (byte) 0xff, (byte) 0xfe, '6', 0, '\n', 0 });
        assertSourceFailure(envelope("--stdin-file", file.toString()), missingInput(directory),
                reason(file, "not valid UTF-8 at byte offset 0"));
    }

    @Test
    void latin1ProducesFailedSourceEnvelope(@TempDir Path directory) throws IOException {
        Path file = Files.write(directory.resolve("latin1.txt"), "café\n".getBytes(StandardCharsets.ISO_8859_1));
        assertSourceFailure(envelope("--stdin-file", file.toString()), missingInput(directory),
                reason(file, "not valid UTF-8 at byte offset 3"));
    }

    @Test
    void utf8ByteOrderMarkReachesTheProgramUnchanged(@TempDir Path directory) throws IOException {
        Path file = Files.write(directory.resolve("bom8.txt"), new byte[] { (byte) 0xef, (byte) 0xbb, (byte) 0xbf, '6', '\n' });
        Run run = envelope("--stdin-file", file.toString());
        assertThat(run.status()).isZero();
        JsonObject result = run.json();
        assertThat(result.get("status").getAsString()).isEqualTo("completed");
        assertThat(result.get("stdout").getAsString()).isEqualTo("2 chars, first U+feff\n");
    }

    @Test
    void ordinaryTracePrintsOneLineWithoutStackTrace(@TempDir Path directory) {
        Path file = directory.resolve("missing.txt");
        Run run = trace("-f", "modern", "--stdin-file", file.toString());
        assertThat(run.status()).isEqualTo(1);
        assertThat(run.stdout()).isEmpty();
        assertThat(run.stderr()).isEqualTo("code-tracer: " + reason(file, "no such file") + System.lineSeparator());
    }

    @Test
    void ordinaryTraceRejectsInvalidUtf8WithOneLine(@TempDir Path directory) throws IOException {
        Path file = Files.write(directory.resolve("latin1.txt"), "café\n".getBytes(StandardCharsets.ISO_8859_1));
        Run run = trace("--stdin-file", file.toString());
        assertThat(run.status()).isEqualTo(1);
        assertThat(run.stdout()).isEmpty();
        assertThat(run.stderr()).isEqualTo("code-tracer: " + reason(file, "not valid UTF-8 at byte offset 3")
                + System.lineSeparator());
    }

    @Test
    void conflictingInputOptionsStillExitTwoBeforeAnyRead(@TempDir Path directory) {
        String missing = directory.resolve("missing.txt").toString();
        for (Run run : List.of(trace("--stdin", "x", "--stdin-file", missing),
                envelope("--stdin", "x", "--stdin-file", missing))) {
            assertThat(run.status()).isEqualTo(2);
            assertThat(run.stdout()).isEmpty();
            assertThat(run.stderr()).isEqualTo("Cannot specify both --stdin and --stdin-file" + System.lineSeparator());
        }
    }

    @Test
    void inlineStdinIsUnchanged() {
        Run run = envelope("--stdin", "﻿ab\n");
        assertThat(run.status()).isZero();
        assertThat(run.json().get("stdout").getAsString()).isEqualTo("3 chars, first U+feff\n");
    }

    @Test
    void readerDecodesStrictUtf8AndNamesEachReason(@TempDir Path directory) throws IOException {
        Path empty = Files.write(directory.resolve("empty.txt"), new byte[0]);
        assertThat(GuestInputFile.read(empty)).isEmpty();
        Path text = Files.writeString(directory.resolve("text.txt"), "café 😀\n");
        assertThat(GuestInputFile.read(text)).isEqualTo("café 😀\n");
        Path truncated = Files.write(directory.resolve("truncated.txt"), new byte[] { 'a', 'b', (byte) 0xe2, (byte) 0x82 });
        assertThatThrownBy(() -> GuestInputFile.read(truncated)).isInstanceOf(GuestInputFile.Unreadable.class)
                .hasMessage(reason(truncated, "not valid UTF-8 at byte offset 2"))
                .hasToString(reason(truncated, "not valid UTF-8 at byte offset 2"));
        Path other = directory.resolve("other.txt");
        assertThatThrownBy(() -> GuestInputFile.read(other, path -> {
            throw new IOException("Input/output error");
        })).isInstanceOf(GuestInputFile.Unreadable.class).hasMessage(reason(other, "Input/output error"));
        assertThatThrownBy(() -> GuestInputFile.read(other, path -> {
            throw new IOException();
        })).isInstanceOf(GuestInputFile.Unreadable.class).hasMessage(reason(other, "IOException"));
    }

}
