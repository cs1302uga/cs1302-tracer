package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.sun.jdi.connect.VMStartException;
import cs1302.tracer.internal.CompilationHelper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuestLaunchPathTest {
    @TempDir
    Path directory;

    @Test
    void utilityConstructorIsPrivate() throws Exception {
        var constructor = GuestLauncher.class.getDeclaredConstructor();
        assertThat(java.lang.reflect.Modifier.isPrivate(constructor.getModifiers())).isTrue();
        constructor.setAccessible(true);
        constructor.newInstance();
    }

    @Test
    void malformedImplementationLocationReportsAnIoFailure() throws Exception {
        java.net.URL location = java.net.URL.of(java.net.URI.create("fixture:/valid"), new java.net.URLStreamHandler() {
            @Override
            protected java.net.URLConnection openConnection(java.net.URL url) {
                throw new AssertionError("A code-source location must not be opened");
            }

            @Override
            protected String toExternalForm(java.net.URL url) {
                return "file:/invalid location";
            }
        });
        assertThatThrownBy(() -> GuestLauncher.loaderLocation(location))
            .isInstanceOf(java.io.IOException.class).hasMessageContaining("Invalid guest loader location")
            .hasCauseInstanceOf(java.net.URISyntaxException.class);
    }

    @Test
    void launchesFromAClasspathContainingSpacesAndQuotes() throws Exception {
        try (var original = CompilationHelper
                .compile("public class Main { public static void main(String[] args) { int value = 1; } }")) {
            Path destination = directory.resolve(" space \" double ' single");
            Files.move(original.classPath(), destination);
            try (var relocated = new CompilationHelper.CompilationResult(destination, original.compiledClassNames(),
                    original.mainClass(), original.sourceRoots(), original.previewEnabled())) {
                assertThat(
                        DebugTraceHelper.traceChronological(relocated, java.util.List.of(), java.util.List.of(), true))
                        .isNotEmpty();
            }
        }
    }

    @Test
    void forwardsProgramArgumentsUnchangedInDedicatedGuest() throws Exception {
        String source = """
                public class Echo {
                    public static void main(String[] args) {
                        StringBuilder out = new StringBuilder();
                        for (String arg : args) {
                            out.append(arg.length()).append(':').append(arg);
                        }
                        System.out.print(out.toString());
                    }
                }
                """;
        List<String> expected = List.of(
                "two words",
                "",
                "plain",
                "tab\there",
                "say \"hi\"",
                "-v",
                "back\\slash",
                "trailing\\",
                "a\\\"b",
                "*",
                "\uE000quoted");
        try (var compiled = CompilationHelper.compile(source)) {
            List<ExecutionSnapshot> snapshots = DebugTraceHelper.traceChronologicalWithSpecs(
                    compiled, List.of(), List.of(), true, "", expected);
            assertThat(snapshots).isNotEmpty();
            String stdout = new String(snapshots.getLast().stdout(), StandardCharsets.UTF_8);
            assertThat(stdout).isEqualTo(cs1302.tracer.internal.guest.GuestHarness.encodeArgs(expected));
        }
    }

    @Test
    void formatsMainArgumentForUnixAndWindowsAndHandlesNullArgs() throws Exception {
        assertThat(GuestLauncher.formatMainArgument("Main", List.of("a b", "", "say \"hi\""), '\uE000', false))
                .isEqualTo("Main \uE000a b\uE000 \uE000\uE000 \uE000say \"hi\"\uE000");
        assertThat(GuestLauncher.formatMainArgument("Main",
                List.of("two words", "", "back\\slash", "trailing\\", "a\\\"b", "say \"hi\""), '\uE000', true))
                .isEqualTo("Main \uE000\"two words\"\uE000 \uE000\"\"\uE000 \uE000\"back\\slash\"\uE000 "
                        + "\uE000\"trailing\\\\\"\uE000 \uE000\"a\\\\\\\"b\"\uE000 \uE000\"say \\\"hi\\\"\"\uE000");
        try (var compiled = CompilationHelper
                .compile("public class Main { public static void main(String[] args) {} }")) {
            var vm = GuestLauncher.launch(compiled.mainClass(), compiled.classPath(), compiled.dependencies(),
                    compiled.previewEnabled(), null);
            try {
                assertThat(vm.process()).isNotNull();
            } finally {
                vm.process().destroyForcibly();
                try {
                    vm.dispose();
                } catch (com.sun.jdi.VMDisconnectedException ignored) {
                    // process already destroyed
                }
            }
        }
    }

    @Test
    void guestThatExitsDuringInitializationReportsItsStatusAndOutput() throws Exception {
        // The guest's system class loader cannot open this archive, so the guest JVM exits during
        // initialization, before the debugger attaches, as a guest that fails to start on Windows does.
        Path archive = directory.resolve("not-an-archive.jar");
        Files.writeString(archive, "not a JAR");
        Path output = Files.createDirectories(directory.resolve("classes"));
        assertThatThrownBy(() -> GuestLauncher.launch("Main", output, List.of(archive), false))
            .isInstanceOf(VMStartException.class)
            .hasMessageContaining("VM initialization failed for: ")
            .hasMessageContaining("Guest exit status: 1" + System.lineSeparator())
            .hasMessageContaining(System.lineSeparator() + "Guest stderr: ")
            .hasMessageContaining(System.lineSeparator() + "Guest stdout: ")
            // HotSpot writes initialization errors to stdout by default.
            .hasMessageContaining("Error occurred during initialization of VM")
            .satisfies(failure -> {
                VMStartException start = (VMStartException) failure;
                assertThat(start.getCause()).isInstanceOf(VMStartException.class);
                assertThat(start.process()).isSameAs(((VMStartException) start.getCause()).process());
            });
    }

    @Test
    void startFailureReportsExitStatusAndBoundedOutput() {
        String longOutput = "e".repeat(GuestLauncher.START_OUTPUT_LIMIT) + "beyond";
        FakeProcess process = new FakeProcess(-1073741502, stream(longOutput), stream("  \n"));
        VMStartException failure = new VMStartException("VM initialization failed for: java Main", process);
        VMStartException detailed = GuestLauncher.startFailure(failure, Duration.ofSeconds(5));
        String line = System.lineSeparator();
        assertThat(detailed.getMessage()).isEqualTo("VM initialization failed for: java Main" + line
            + "Guest exit status: -1073741502 (0xC0000142)" + line
            + "Guest stderr: " + "e".repeat(GuestLauncher.START_OUTPUT_LIMIT) + " [truncated]" + line
            + "Guest stdout: (empty)");
        assertThat(detailed.process()).isSameAs(process);
        assertThat(detailed.getCause()).isSameAs(failure);
        assertThat(process.destroyed).isFalse();
        assertThat(GuestLauncher.exitStatus(0)).isEqualTo("0");
        assertThat(GuestLauncher.exitStatus(255)).isEqualTo("255");
        assertThat(GuestLauncher.exitStatus(256)).isEqualTo("256 (0x00000100)");
    }

    @Test
    void startFailureWithoutAProcessIsUnchanged() {
        VMStartException failure = new VMStartException("VM initialization failed for: java Main", null);
        assertThat(GuestLauncher.startFailure(failure, Duration.ofSeconds(5))).isSameAs(failure);
    }

    @Test
    void startFailureNeverWaitsIndefinitelyForARunningGuestOrAnOpenStream() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        InputStream open = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    throw new IOException(interrupted);
                }
                return -1;
            }
        };
        InputStream unreadable = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("pipe broken");
            }
        };
        FakeProcess running = new FakeProcess(null, unreadable, open);
        try {
            long start = System.nanoTime();
            String message = GuestLauncher.startFailure(new VMStartException("failed", running),
                Duration.ofMillis(200)).getMessage();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThat(message)
                .contains("Guest exit status: unavailable (the guest was still running and was stopped)")
                .contains("Guest stderr: unavailable (java.io.IOException: pipe broken)")
                .contains("Guest stdout: unavailable (the stream was still open)");
            assertThat(running.destroyed).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void interruptedStartFailureKeepsTheInterruptAndReportsWhatIsMissing() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        InputStream open = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    throw new IOException(interrupted);
                }
                return -1;
            }
        };
        FakeProcess interrupted = new FakeProcess(1, stream("ok"), open);
        interrupted.interruptWait = true;
        try {
            String message = GuestLauncher.startFailure(new VMStartException("failed", interrupted),
                Duration.ofSeconds(5)).getMessage();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(message).contains("Guest exit status: unavailable (interrupted)")
                .contains("Guest stdout: unavailable (interrupted)");
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Process whose state and streams are controlled by a test. */
    private static final class FakeProcess extends Process {
        private final Integer status;
        private final InputStream stderr;
        private final InputStream stdout;
        private volatile boolean destroyed;
        private boolean interruptWait;

        FakeProcess(Integer status, InputStream stderr, InputStream stdout) {
            this.status = status;
            this.stderr = stderr;
            this.stdout = stdout;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        @Override
        public int waitFor() {
            throw new AssertionError("An unbounded wait must not be used");
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (interruptWait) {
                throw new InterruptedException();
            }
            return status != null;
        }

        @Override
        public int exitValue() {
            if (status == null) {
                throw new IllegalThreadStateException();
            }
            return status;
        }

        @Override
        public boolean isAlive() {
            return status == null && !destroyed;
        }

        @Override
        public void destroy() {
            destroyed = true;
        }

        @Override
        public Process destroyForcibly() {
            destroyed = true;
            return this;
        }
    }
}
