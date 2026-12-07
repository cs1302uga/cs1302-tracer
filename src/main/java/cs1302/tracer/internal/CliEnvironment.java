package cs1302.tracer.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates the selected CLI tools without changing the running JVM or library callers. */
final class CliEnvironment {

    /**
     * Per-probe limit. A cold JVM start on a heavily loaded CI runner or lab machine can exceed several seconds;
     * a tool that hangs still fails.
     */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(30);
    private static final int OUTPUT_LIMIT = 65536;
    /** Attempts to remove a probe's output file, which another process can briefly hold open on Windows. */
    private static final int CLEANUP_ATTEMPTS = 10;
    private static final Duration CLEANUP_PAUSE = Duration.ofMillis(50);
    private static final String REMEDY = " Set JAVA_HOME to a full stable JDK 21 or later, or unset it and put"
        + " that JDK's bin directory first on PATH.";

    /** Prevents instantiation. */
    private CliEnvironment() {} // CliEnvironment

    /**
     * Checks tool selection, versions, and the identity of the running JDK.
     *
     * @param environment process environment
     * @param runningHome running JVM's Java home
     * @throws IOException if the environment cannot run this CLI
     * @throws InterruptedException if a probe is interrupted
     */
    static void validate(Map<String, String> environment, Path runningHome) throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path java = select(environment, "java", windows);
        Path javac = select(environment, "javac", windows);
        String javaOutput = probe(List.of(java.toString(), "-XshowSettings:properties", "--version"), PROBE_TIMEOUT);
        String javacOutput = probe(List.of(javac.toString(), "--version"), PROBE_TIMEOUT);
        Runtime.Version runtime = version(javaOutput, "(?:openjdk|java)", java);
        Runtime.Version compiler = version(javacOutput, "javac", javac);
        if (!runtime.version().equals(compiler.version())) {
            throw failure("Java/compiler versions differ: " + java + " reports " + runtime + "; "
                + javac + " reports " + compiler + ".");
        } // if
        Matcher home = Pattern.compile("(?m)^\\s*java\\.home = (.+)$").matcher(javaOutput);
        if (!home.find()) {
            throw failure("Cannot determine the selected Java home from " + java + ".");
        } // if
        Path selectedHome = Path.of(home.group(1).strip());
        if (!Files.isSameFile(selectedHome, runningHome)) {
            throw failure("The running JDK " + runningHome + " differs from the selected JDK " + selectedHome
                + ". Launch with " + java + " -jar code-tracer.jar.");
        } // if
    } // validate

    /**
     * Selects a real executable using authoritative JAVA_HOME or executable search on PATH.
     *
     * @param environment process environment
     * @param tool java or javac
     * @param windows whether executable names use the Windows suffix
     * @return selected executable
     * @throws IOException if the selected executable is unavailable
     */
    static Path select(Map<String, String> environment, String tool, boolean windows) throws IOException {
        String name = tool + (windows ? ".exe" : "");
        String home = variable(environment, "JAVA_HOME", windows);
        if (!home.isEmpty()) {
            Path executable = Path.of(home, "bin", name).toAbsolutePath();
            if (Files.isRegularFile(executable) && Files.isExecutable(executable)) {
                return executable;
            } // if
            throw failure("JAVA_HOME does not select an executable " + name + ": " + executable + ".");
        } // if
        String path = variable(environment, "PATH", windows);
        String[] entries = path.isEmpty() ? new String[0] : path.split(Pattern.quote(windows ? ";" : ":"), -1);
        for (String entry : entries) {
            Path executable = Path.of(entry, name).toAbsolutePath();
            if (Files.isRegularFile(executable) && Files.isExecutable(executable)) {
                return executable;
            } // if
        } // for
        throw failure("No executable " + name + " was found on PATH.");
    } // select

    /**
     * Reads environment names with the platform's case sensitivity.
     *
     * @param environment process environment
     * @param name variable name
     * @param windows whether names are case insensitive
     * @return value, or the empty string when absent
     */
    private static String variable(Map<String, String> environment, String name, boolean windows) {
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (windows ? entry.getKey().equalsIgnoreCase(name) : entry.getKey().equals(name)) {
                return entry.getValue();
            } // if
        } // for
        return "";
    } // variable

    /**
     * Parses a tool's release token and enforces the supported stable release minimum.
     *
     * @param output combined version-command output
     * @param tool banner prefix pattern
     * @param executable selected path for diagnostics
     * @return parsed compatible version
     * @throws IOException if output is unreadable or incompatible
     */
    static Runtime.Version version(String output, String tool, Path executable) throws IOException {
        Matcher banner = Pattern.compile("(?m)^" + tool + " (?:version )?\"?([^\\s\"]+)").matcher(output);
        if (!banner.find()) {
            throw failure("Cannot read the version reported by " + executable + ".");
        } // if
        String token = banner.group(1);
        Runtime.Version parsed;
        try {
            parsed = Runtime.Version.parse(token);
        } catch (IllegalArgumentException invalid) {
            throw failure("Unrecognized or unsupported version '" + token + "' from " + executable + ".");
        } // try
        if (parsed.feature() < 21 || parsed.pre().isPresent()) {
            throw failure("Unsupported version '" + token + "' from " + executable
                + "; a stable JDK 21 or later is required.");
        } // if
        return parsed;
    } // version

    /**
     * Runs a bounded probe without forwarding its streams to the user's command output.
     *
     * @param command executable and arguments
     * @param timeout maximum time per probe
     * @return captured output
     * @throws IOException if startup, exit status, output size, or deadline is invalid
     * @throws InterruptedException if the caller is interrupted
     */
    static String probe(List<String> command, Duration timeout) throws IOException, InterruptedException {
        return probe(command, timeout, Files::deleteIfExists);
    } // probe

    /** Removes a probe's temporary output file. */
    @FunctionalInterface
    interface Cleanup {

        /**
         * Deletes one file if it exists.
         *
         * @param file file to delete
         * @throws IOException if the file exists and cannot be deleted
         */
        void delete(Path file) throws IOException;

    } // Cleanup

    /**
     * Runs a bounded probe, removing its output file with the supplied operation.
     *
     * <p>A probe that is still running when it times out, exceeds the output limit, or is interrupted is stopped
     * with its descendants before this method returns or throws; one that has already exited is left alone (see
     * {@link #release(Process)}). The output file is then removed through {@link #discard(Path, Cleanup)}, which
     * never changes the probe's result.</p>
     *
     * @param command executable and arguments
     * @param timeout maximum time per probe
     * @param cleanup deletes the temporary output file
     * @return captured output
     * @throws IOException if startup, exit status, output size, or deadline is invalid
     * @throws InterruptedException if the caller is interrupted
     */
    static String probe(List<String> command, Duration timeout, Cleanup cleanup)
            throws IOException, InterruptedException {
        Path output = Files.createTempFile("code-tracer-jdk-", ".txt");
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            process.getOutputStream().close();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!process.waitFor(20, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) {
                    throw failure("Timed out probing " + command.get(0) + " after " + timeout.toMillis() + " ms.");
                } // if
                if (Files.size(output) > OUTPUT_LIMIT) {
                    throw failure("Excessive version output from " + command.get(0) + ".");
                } // if
            } // while
            if (process.exitValue() != 0) {
                throw failure("Version probe failed for " + command.get(0) + " (exit " + process.exitValue() + ").");
            } // if
            try (InputStream input = Files.newInputStream(output)) {
                byte[] bytes = input.readNBytes(OUTPUT_LIMIT + 1);
                if (bytes.length > OUTPUT_LIMIT) {
                    throw failure("Excessive version output from " + command.get(0) + ".");
                } // if
                return new String(bytes, Charset.defaultCharset());
            } // try
        } finally {
            try {
                if (process != null) {
                    release(process);
                } // if
            } finally {
                discard(output, cleanup);
            } // try
        } // try
    } // probe

    /**
     * Stops a probe that is still running, together with its descendants.
     *
     * <p>A probe is normally still running here only when it timed out, exceeded the output limit while running,
     * or its caller was interrupted. A probe that has already exited, successfully or not, is left alone: its
     * descendants are not enumerated or killed. On Windows those can include the console host that Windows
     * started for the probe, which is left to exit on its own.</p>
     *
     * @param process probe process
     * @throws InterruptedException if the caller is interrupted while waiting for a stopped probe to exit
     */
    static void release(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(1, TimeUnit.SECONDS);
        } // if
    } // release

    /**
     * Deletes a probe's output file without letting cleanup change the probe's result.
     *
     * <p>On Windows, a file can stay open briefly after the probe exits, for example while security software
     * scans it, and deletion then fails with a sharing violation. A few short retries cover that window; a
     * file that still remains is registered for best-effort deletion when the JVM exits. The probe's result,
     * or the exception it already threw, is reported either way.</p>
     *
     * @param output temporary output file
     * @param cleanup deletes the file
     */
    static void discard(Path output, Cleanup cleanup) {
        for (int attempt = 1; attempt <= CLEANUP_ATTEMPTS; attempt++) {
            try {
                cleanup.delete(output);
                return;
            } catch (IOException held) {
                LockSupport.parkNanos(CLEANUP_PAUSE.toNanos());
            } // try
        } // for
        output.toFile().deleteOnExit();
    } // discard

    /**
     * Adds consistent recovery instructions to an environment diagnostic.
     *
     * @param message specific failure
     * @return diagnostic exception
     */
    private static IOException failure(String message) {
        return new IOException(message + REMEDY);
    } // failure

} // CliEnvironment
