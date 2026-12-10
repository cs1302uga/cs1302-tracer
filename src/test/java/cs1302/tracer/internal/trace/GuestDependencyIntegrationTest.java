package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;
import com.sun.jdi.request.EventRequest;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.internal.CompilationHelper;
import cs1302.tracer.internal.SourcePreparation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuestDependencyIntegrationTest {

    private static final Duration NATIVE_GUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POST_DEATH_EXIT_GRACE = Duration.ofSeconds(10);
    private static final long EVENT_POLL_MILLIS = 250L;
    private static final long NORMAL_EOF_WAIT_MILLIS = 5_000L;
    private static final long TIMEOUT_EOF_WAIT_MILLIS = 500L;
    private static final long CLEANUP_EXIT_WAIT_SECONDS = 5L;
    private static final int CAPTURE_BYTE_LIMIT = 65_536;
    private static final int DIAGNOSTIC_OUTPUT_LIMIT = 8_192;
    private static final int MAX_OBSERVED_EVENTS = 16;

    @TempDir
    Path directory;

    private static final String SOURCE = """
        public class Main {
            public static void main(String[] args) throws Exception {
                int value = library.Value.next();
                System.out.print(value);
                try (var input = Thread.currentThread().getContextClassLoader().getResourceAsStream("version.txt")) {
                    System.out.print(":" + new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        """;

    @Test
    void dedicatedAndPersistentGuestsUseCapturedAbsoluteManifestDependencies() throws Exception {
        Path dependency = library("absolute original : ; \" ' .jar", 7);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, dependency.toUri().toASCIIString());
        Path owner = directory.resolve("owner.jar");
        try (JarOutputStream stream = new JarOutputStream(Files.newOutputStream(owner), manifest)) {
            stream.finish();
        }
        TraceClassPath dependencies = TraceClassPath.builder().addPath(owner).copy(true).build();
        try (SourcePreparation preparation = prepare(SOURCE, dependencies);
                PersistentGuestSession persistent = PersistentGuestSession.create()) {
            Files.delete(owner);
            Files.delete(dependency);
            List<ExecutionSnapshot> dedicated = DebugTraceHelper.traceChronological(preparation.compilation(),
                List.of(), preparation.units(), true);
            assertThat(dedicated.getLast().stdoutSlice().asUtf8String()).isEqualTo("8:7");
            List<ExecutionSnapshot> reusable = persistent.traceChronologicalWithSpecs(preparation.compilation(),
                List.of(), preparation.units(), "");
            assertThat(reusable.getLast().stdoutSlice().asUtf8String()).isEqualTo("8:7");
            assertThat(reusable.getLast().stderrSlice().asUtf8String()).isEmpty();
            assertThat(persistent.isAlive()).isTrue();
        }
    }

    @Test
    void persistentJobsReplaceDependencyClassesResourcesAndStaticStateAfterFailure() throws Exception {
        Path first = library("first.jar", 10);
        Path second = library("second.jar", 20);
        TraceClassPath firstPath = TraceClassPath.builder().addPath(first).build();
        TraceClassPath secondPath = TraceClassPath.builder().addPath(second).build();
        String failure = SOURCE.replace("int value = library.Value.next();",
            "int value = library.Value.next(); if (value > 0) { throw new IllegalStateException(\"between\"); }");
        try (SourcePreparation one = prepare(SOURCE, firstPath);
                SourcePreparation failed = prepare(failure, firstPath);
                SourcePreparation two = prepare(SOURCE, secondPath);
                PersistentGuestSession guest = PersistentGuestSession.create()) {
            List<ExecutionSnapshot> before = guest.traceChronologicalWithSpecs(one.compilation(), List.of(),
                one.units(), "");
            assertThat(before.getLast().stdoutSlice().asUtf8String()).isEqualTo("11:10");
            List<ExecutionSnapshot> between = guest.traceChronologicalWithSpecs(failed.compilation(), List.of(),
                failed.units(), "");
            assertThat(between.getLast().stderrSlice().asUtf8String()).contains("between");
            List<ExecutionSnapshot> after = guest.traceChronologicalWithSpecs(two.compilation(), List.of(),
                two.units(), "");
            assertThat(after.getLast().stdoutSlice().asUtf8String()).isEqualTo("21:20");
            List<ExecutionSnapshot> repeated = guest.traceChronologicalWithSpecs(one.compilation(), List.of(),
                one.units(), "");
            assertThat(repeated.getLast().stdoutSlice().asUtf8String()).isEqualTo("11:10");
            assertThat(before.getLast().stdoutSlice().asUtf8String()).isEqualTo("11:10");
            assertThat(guest.completedJobCount()).isEqualTo(4);
        }
    }

    @Test
    void nativeDedicatedMainKeepsSystemContextLoaderInputAndNonDaemonLifetime() throws Exception {
        String source = """
            public class Main {
                public static void main(String[] args) throws Exception {
                    System.out.println(library.Value.next());
                    System.out.println(Main.class.getClassLoader() == ClassLoader.getSystemClassLoader());
                    System.out.println(Main.class.getClassLoader() == Thread.currentThread().getContextClassLoader());
                    System.out.println(System.in.read());
                    new Thread(() -> {
                        try { Thread.sleep(100); } catch (InterruptedException e) { throw new AssertionError(e); }
                        System.out.println("child-finished");
                    }).start();
                }
            }
            """;
        Path dependency = library("native.jar", 30);
        try (SourcePreparation preparation = prepare(source, TraceClassPath.builder().addPath(dependency).build())) {
            NativeGuestResult result = runNativeGuest(preparation, new byte[] { 'A' });
            assertThat(result.exited()).as(result.diagnostics()).isTrue();
            assertThat(result.stdoutEof()).as(result.diagnostics()).isTrue();
            assertThat(result.stderrEof()).as(result.diagnostics()).isTrue();
            assertThat(result.exitCode()).as(result.diagnostics()).hasValue(0);
            assertThat(result.stdout().lines().toList())
                .containsExactly("31", "true", "true", "65", "child-finished");
            assertThat(result.stderr()).isEmpty();
        }
    }

    @Test
    void nativeInstanceMainAndUncaughtExceptionsKeepJvmBehavior() throws Exception {
        Path dependency = library("instance.jar", 40);
        String source = """
            public class Main {
                void main() {
                    System.out.println(library.Value.next());
                    throw new IllegalStateException("native-failure");
                }
            }
            """;
        try (SourcePreparation preparation = prepare(source, TraceClassPath.builder().addPath(dependency).build())) {
            NativeGuestResult result = runNativeGuest(preparation, new byte[0]);
            assertThat(result.exited()).as(result.diagnostics()).isTrue();
            assertThat(result.stdoutEof()).as(result.diagnostics()).isTrue();
            assertThat(result.stderrEof()).as(result.diagnostics()).isTrue();
            assertThat(result.exitCode().orElse(0)).as(result.diagnostics()).isNotZero();
            assertThat(result.stdout()).contains("41");
            assertThat(result.stderr())
                .contains("Exception in thread \"main\" java.lang.IllegalStateException: native-failure")
                .contains("Main.main(Main.java:4)").doesNotContain("GuestHarness", "GuestSystemClassLoader");
        }
    }

    @Test
    void discoveredSourceWinsOverNewerClassFileOnClassPath() throws Exception {
        Path src = directory.resolve("src");
        Path bin = directory.resolve("bin");
        Path binSrc = directory.resolve("bin-src");
        Files.createDirectories(src.resolve("cs1302/app"));
        Files.createDirectories(src.resolve("cs1302/util"));
        Files.createDirectories(bin);
        Files.createDirectories(binSrc.resolve("cs1302/util"));

        String driverSource = """
            package cs1302.app;

            import cs1302.util.Helper;

            public class Driver {
                public static void main(String[] args) {
                    String m = Helper.msg();
                    System.out.println(m);
                }
            }
            """;
        String helperSource = """
            package cs1302.util;

            public class Helper {
                public static String msg() {
                    return "from-src";
                }
            }
            """;
        String binHelperSource = """
            package cs1302.util;

            public class Helper {
                public static String msg() {
                    return "from-bin";
                }
            }
            """;

        Path driverFile = src.resolve("cs1302/app/Driver.java");
        Path helperFile = src.resolve("cs1302/util/Helper.java");
        Files.writeString(driverFile, driverSource);
        Files.writeString(helperFile, helperSource);

        Path binHelperFile = binSrc.resolve("cs1302/util/Helper.java");
        Files.writeString(binHelperFile, binHelperSource);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "21", "-d", bin.toString(), binHelperFile.toString())).isZero();

        // Make the class file strictly newer than src/cs1302/util/Helper.java so javac's default -Xprefer:newer
        // would pick bin/cs1302/util/Helper.class and skip compiling/tracing Helper.java.
        FileTime older = FileTime.from(Instant.now().minusSeconds(60));
        FileTime newer = FileTime.from(Instant.now().plusSeconds(60));
        Files.setLastModifiedTime(helperFile, older);
        Path helperClass = bin.resolve("cs1302/util/Helper.class");
        Files.setLastModifiedTime(helperClass, newer);

        Path jar = directory.resolve("newer-helper.jar");
        try (JarOutputStream stream = new JarOutputStream(Files.newOutputStream(jar))) {
            JarEntry entry = new JarEntry("cs1302/util/Helper.class");
            entry.setLastModifiedTime(newer);
            stream.putNextEntry(entry);
            Files.copy(helperClass, stream);
            stream.closeEntry();
        }
        Files.setLastModifiedTime(jar, newer);

        TraceDispatch.Selection allBreakpoints = TraceDispatch.Selection.select(true, false, null);
        for (Path dep : List.of(bin, jar)) {
            TraceClassPath classPath = TraceClassPath.builder().addPath(dep).build();
            try (SourcePreparation preparation = SourcePreparation.prepare(driverSource, Optional.of(driverFile),
                    SourcePreparation.Discovery.NEIGHBORS, classPath);
                    PersistentGuestSession persistent = PersistentGuestSession.create()) {
                assertThat(preparation.compilation().compiledClassNames())
                    .as("dependency=%s", dep.getFileName())
                    .contains("cs1302.app.Driver", "cs1302.util.Helper");

                List<ExecutionSnapshot> dedicated = ((TraceDispatch.Chronological) TraceDispatch.dedicated()
                    .capture(preparation, allBreakpoints, "")).snapshots();
                assertThat(dedicated.getLast().stdoutSlice().asUtf8String())
                    .as("dedicated stdout for %s", dep.getFileName())
                    .isEqualTo("from-src" + System.lineSeparator());
                assertThat(frameFiles(dedicated))
                    .as("dedicated frame files for %s", dep.getFileName())
                    .contains("cs1302/app/Driver.java", "cs1302/util/Helper.java");

                List<ExecutionSnapshot> reusable = ((TraceDispatch.Chronological) TraceDispatch.persistent(persistent)
                    .capture(preparation, allBreakpoints, "")).snapshots();
                assertThat(reusable.getLast().stdoutSlice().asUtf8String())
                    .as("persistent stdout for %s", dep.getFileName())
                    .isEqualTo("from-src" + System.lineSeparator());
                assertThat(frameFiles(reusable))
                    .as("persistent frame files for %s", dep.getFileName())
                    .contains("cs1302/app/Driver.java", "cs1302/util/Helper.java");
            }
        }
    }

    private static Set<String> frameFiles(List<ExecutionSnapshot> snapshots) {
        return snapshots.stream()
            .flatMap(snapshot -> snapshot.stack().stream())
            .flatMap(frame -> frame.sourcePath().stream())
            .collect(Collectors.toSet());
    }

    private Path library(String jarName, int initial) throws Exception {
        Path root = Files.createTempDirectory(directory, "library-");
        Path source = root.resolve("Value.java");
        Files.writeString(source, "package library; public class Value { private static int value = " + initial
            + "; public static int next() { return ++value; } }");
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-g", "--release", "21", "-d", root.toString(), source.toString())).isZero();
        Path archive = directory.resolve(jarName);
        try (JarOutputStream stream = new JarOutputStream(Files.newOutputStream(archive))) {
            stream.putNextEntry(new JarEntry("library/Value.class"));
            Files.copy(root.resolve("library/Value.class"), stream);
            stream.closeEntry();
            stream.putNextEntry(new JarEntry("version.txt"));
            stream.write(Integer.toString(initial).getBytes(StandardCharsets.UTF_8));
            stream.closeEntry();
        }
        return archive;
    }

    private static SourcePreparation prepare(String source, TraceClassPath dependencies) throws Exception {
        return SourcePreparation.prepare(source, Optional.empty(), SourcePreparation.Discovery.SUBMITTED_ONLY,
            dependencies);
    }

    private record NativeGuestResult(boolean exited, OptionalInt exitCode, boolean stdoutEof, boolean stderrEof,
            String stdout, String stderr, String diagnostics) {}

    /**
     * Launches a native guest via {@link GuestLauncher}, consumes its JDI {@code EventQueue} so {@code VMStartEvent}
     * is resumed only after {@code VM_INIT}, drains stdout/stderr concurrently, and tears down cleanly.
     *
     * <p>{@code timeout} bounds JDI event execution and normal exit waiting (with a separate post-death grace window
     * once {@code VMDeathEvent}/{@code VMDisconnectEvent} arrives, plus small bounded EOF and teardown caps).
     */
    private static NativeGuestResult runNativeGuest(SourcePreparation preparation, byte[] stdin) throws Exception {
        return runNativeGuest(preparation, stdin, NATIVE_GUEST_TIMEOUT);
    }

    private static NativeGuestResult runNativeGuest(SourcePreparation preparation, byte[] stdin, Duration timeout)
            throws Exception {
        CompilationHelper.CompilationResult compiled = preparation.compilation();
        VirtualMachine vm = GuestLauncher.launch(compiled.mainClass(), compiled.classPath(), compiled.dependencies(),
            compiled.previewEnabled());
        Process process = vm.process();
        long pid = process.pid();
        String commandLine = formatCommandLine(process);
        long startedNanos = System.nanoTime();
        long deadlineNanos = startedNanos + timeout.toNanos();
        PipeCapture stdout = null;
        PipeCapture stderr = null;
        boolean terminationAttempted = false;
        try {
            stdout = new PipeCapture(process.getInputStream());
            stderr = new PipeCapture(process.getErrorStream());
            String stdinError = writeAndCloseStdin(process, stdin);
            boolean vmStartSeen = false;
            long vmStartElapsedMs = -1L;
            String vmEndEvent = "none";
            long vmEndElapsedMs = -1L;
            boolean ended = false;
            List<String> observedEvents = new ArrayList<>();
            while (!ended) {
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMillis <= 0L) {
                    break;
                }
                try {
                    EventSet events = vm.eventQueue().remove(Math.min(EVENT_POLL_MILLIS, remainingMillis));
                    if (events == null) {
                        if (!process.isAlive()) {
                            break;
                        }
                        continue;
                    }
                    long nowElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                    for (Event event : events) {
                        if (observedEvents.size() < MAX_OBSERVED_EVENTS) {
                            observedEvents.add(event.getClass().getSimpleName());
                        }
                        if (event instanceof VMStartEvent) {
                            vmStartSeen = true;
                            vmStartElapsedMs = nowElapsedMs;
                        } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                            vmEndEvent = event.getClass().getSimpleName();
                            vmEndElapsedMs = nowElapsedMs;
                            ended = true;
                        }
                    }
                    if (events.suspendPolicy() != EventRequest.SUSPEND_NONE) {
                        events.resume();
                    }
                } catch (VMDisconnectedException disconnected) {
                    if ("none".equals(vmEndEvent)) {
                        vmEndEvent = "VMDisconnectedException";
                        vmEndElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                    }
                    ended = true;
                }
            }
            long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
            long exitWaitNanos = ended ? Math.max(remainingNanos, POST_DEATH_EXIT_GRACE.toNanos()) : remainingNanos;
            boolean exited = process.waitFor(exitWaitNanos, TimeUnit.NANOSECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            if (exited) {
                long eofDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(NORMAL_EOF_WAIT_MILLIS);
                boolean outEof = stdout.awaitEof(eofDeadline);
                boolean errEof = stderr.awaitEof(eofDeadline);
                int exitCode = process.exitValue();
                String out = stdout.utf8();
                String err = stderr.utf8();
                String diagnostics = formatDiagnostics(timeout, elapsedMillis, pid, false, true,
                    GuestLauncher.exitStatus(exitCode), vmStartSeen, vmStartElapsedMs, vmEndEvent, vmEndElapsedMs,
                    observedEvents, stdinError, commandLine, List.of(), outEof, errEof, stdout, stderr, out, err);
                return new NativeGuestResult(true, OptionalInt.of(exitCode), outEof, errEof, out, err, diagnostics);
            }
            boolean aliveBeforeKill = process.isAlive();
            List<Long> descendantPids = aliveBeforeKill
                ? process.descendants().map(ProcessHandle::pid).toList() : List.of();
            terminationAttempted = true;
            boolean reaped = terminateIfAlive(process);
            if (!process.isAlive()) {
                disposeQuietly(vm);
            }
            long eofDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_EOF_WAIT_MILLIS);
            boolean outEof = stdout.awaitEof(eofDeadline);
            boolean errEof = stderr.awaitEof(eofDeadline);
            String postKillExitStatus = process.isAlive()
                ? "still alive" : GuestLauncher.exitStatus(process.exitValue());
            String out = stdout.utf8();
            String err = stderr.utf8();
            String diagnostics = formatDiagnostics(timeout, elapsedMillis, pid, aliveBeforeKill, reaped,
                postKillExitStatus, vmStartSeen, vmStartElapsedMs, vmEndEvent, vmEndElapsedMs,
                observedEvents, stdinError, commandLine, descendantPids, outEof, errEof, stdout, stderr, out, err);
            return new NativeGuestResult(false, OptionalInt.empty(), outEof, errEof, out, err, diagnostics);
        } finally {
            if (!terminationAttempted) {
                terminateIfAlive(process);
            }
            if (process == null || !process.isAlive()) {
                disposeQuietly(vm);
            }
            closeQuietly(stdout);
            closeQuietly(stderr);
        }
    }

    private static String writeAndCloseStdin(Process process, byte[] stdin) {
        try (OutputStream guestInput = process.getOutputStream()) {
            if (stdin.length > 0) {
                guestInput.write(stdin);
                guestInput.flush();
            }
            return "none";
        } catch (IOException failure) {
            return failure.getClass().getSimpleName() + ": " + failure.getMessage();
        }
    }

    private static boolean terminateIfAlive(Process process) {
        if (process == null || !process.isAlive()) {
            return true;
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            return process.waitFor(CLEANUP_EXIT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return !process.isAlive();
        }
    }

    private static void disposeQuietly(VirtualMachine vm) {
        if (vm == null) {
            return;
        }
        try {
            vm.dispose();
        } catch (RuntimeException ignored) {
            // guest already exited or disconnected
        }
    }

    private static void closeQuietly(PipeCapture capture) {
        if (capture != null) {
            capture.close();
        }
    }

    private static String formatCommandLine(Process process) {
        ProcessHandle.Info info = process.info();
        if (info.commandLine().isPresent()) {
            return info.commandLine().get();
        }
        String command = info.command().orElse("unknown");
        if (info.arguments().isPresent()) {
            return command + " " + String.join(" ", info.arguments().get());
        }
        return command;
    }

    private static String formatDiagnostics(Duration timeout, long elapsedMillis, long pid, boolean aliveBeforeKill,
            boolean reaped, String exitState, boolean vmStartSeen, long vmStartElapsedMs, String vmEndEvent,
            long vmEndElapsedMs, List<String> observedEvents, String stdinError, String commandLine,
            List<Long> descendantPids, boolean stdoutEof, boolean stderrEof, PipeCapture stdout, PipeCapture stderr,
            String out, String err) {
        return "native guest execution details:"
            + " timeoutMs=" + timeout.toMillis()
            + ", elapsedMs=" + elapsedMillis
            + ", pid=" + pid
            + ", aliveBeforeKill=" + aliveBeforeKill
            + ", reaped=" + reaped
            + ", exitState=" + exitState
            + ", vmStartSeen=" + vmStartSeen
            + ", vmStartElapsedMs=" + vmStartElapsedMs
            + ", vmEndEvent=" + vmEndEvent
            + ", vmEndElapsedMs=" + vmEndElapsedMs
            + ", observedEvents=" + observedEvents
            + ", stdinError=" + stdinError
            + ", descendantPids=" + descendantPids
            + ", stdoutEof=" + stdoutEof
            + ", stdoutBytes=" + stdout.totalBytes()
            + ", stdoutTruncated=" + stdout.truncated()
            + ", stderrEof=" + stderrEof
            + ", stderrBytes=" + stderr.totalBytes()
            + ", stderrTruncated=" + stderr.truncated()
            + System.lineSeparator() + "command: " + commandLine
            + System.lineSeparator() + "stdout: " + preview(out)
            + System.lineSeparator() + "stderr: " + preview(err);
    }

    private static String preview(String text) {
        if (text.isEmpty()) {
            return "(empty)";
        }
        if (text.length() <= DIAGNOSTIC_OUTPUT_LIMIT) {
            return text;
        }
        return text.substring(0, DIAGNOSTIC_OUTPUT_LIMIT) + "...(truncated)";
    }

    private static final class PipeCapture {

        private final InputStream source;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final Thread reader;
        private volatile boolean eofReached;
        private long totalBytes;
        private boolean truncated;

        PipeCapture(InputStream source) {
            this.source = source;
            this.reader = Thread.ofVirtual().start(this::drain);
        }

        private void drain() {
            byte[] chunk = new byte[4096];
            try {
                int read;
                while ((read = source.read(chunk)) != -1) {
                    synchronized (buffer) {
                        totalBytes += read;
                        int remaining = CAPTURE_BYTE_LIMIT - buffer.size();
                        if (remaining > 0) {
                            buffer.write(chunk, 0, Math.min(read, remaining));
                        }
                        if (read > Math.max(0, remaining)) {
                            truncated = true;
                        }
                    }
                }
                eofReached = true;
            } catch (IOException ignored) {
                // stream closed during teardown
            }
        }

        boolean awaitEof(long deadlineNanos) {
            if (eofReached) {
                return true;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos > 0L) {
                try {
                    reader.join(Duration.ofNanos(remainingNanos));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return eofReached;
        }

        String utf8() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }

        long totalBytes() {
            synchronized (buffer) {
                return totalBytes;
            }
        }

        boolean truncated() {
            synchronized (buffer) {
                return truncated;
            }
        }

        void close() {
            try {
                source.close();
            } catch (IOException ignored) {
                // ignore stream close failure
            }
            try {
                reader.join(Duration.ofMillis(100));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

}
