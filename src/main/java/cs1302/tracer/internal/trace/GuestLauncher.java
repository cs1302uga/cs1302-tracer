package cs1302.tracer.internal.trace;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.connect.VMStartException;
import cs1302.tracer.internal.guest.GuestClassPath;
import cs1302.tracer.internal.guest.GuestSystemClassLoader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Launches suspended guests with literal classpaths and reports diagnostics when a guest fails to start. */
final class GuestLauncher {

    /** Bytes of each guest output stream retained in a startup-failure diagnostic. */
    static final int START_OUTPUT_LIMIT = 2048;

    /** Shared bound on waiting for a failed guest's exit status and output. */
    private static final Duration START_DIAGNOSTIC_WAIT = Duration.ofSeconds(2);

    /** Prevents instantiation. */
    private GuestLauncher() {} // GuestLauncher

    /**
     * Launches a suspended guest with a single literal classpath entry.
     *
     * @param mainClass Guest entry point.
     * @param classPath Compiled classes or harness location.
     * @param preview Whether preview bytecode is enabled.
     * @return Suspended guest VM.
     * @throws IOException On process creation failure.
     * @throws IllegalConnectorArgumentsException On invalid JDI arguments.
     * @throws VMStartException On guest startup failure.
     */
    static VirtualMachine launch(String mainClass, Path classPath, boolean preview)
            throws IOException, IllegalConnectorArgumentsException, VMStartException {
        return launch(mainClass, classPath, preview, null, List.of());
    } // launch

    /**
     * Launches a dedicated guest using its native main invocation and the prepared dependency order.
     *
     * @param mainClass Guest entry point.
     * @param output Compiled job output.
     * @param dependencies Resolved dependencies; manifests must not be expanded again.
     * @param preview Whether preview bytecode is enabled.
     * @return Suspended guest VM.
     * @throws IOException On descriptor or process creation failure.
     * @throws IllegalConnectorArgumentsException On invalid JDI arguments.
     * @throws VMStartException On guest startup failure.
     */
    static VirtualMachine launch(String mainClass, Path output, List<Path> dependencies, boolean preview)
            throws IOException, IllegalConnectorArgumentsException, VMStartException {
        return launch(mainClass, output, dependencies, preview, List.of());
    } // launch

    /**
     * Launches a dedicated guest using its native main invocation, prepared dependency order, and program arguments.
     *
     * @param mainClass Guest entry point.
     * @param output Compiled job output.
     * @param dependencies Resolved dependencies; manifests must not be expanded again.
     * @param preview Whether preview bytecode is enabled.
     * @param programArgs Ordered arguments forwarded to {@code main}.
     * @return Suspended guest VM.
     * @throws IOException On descriptor or process creation failure.
     * @throws IllegalConnectorArgumentsException On invalid JDI arguments.
     * @throws VMStartException On guest startup failure.
     */
    static VirtualMachine launch(String mainClass, Path output, List<Path> dependencies, boolean preview,
            List<String> programArgs) throws IOException, IllegalConnectorArgumentsException, VMStartException {
        List<String> safeArgs = programArgs == null ? List.of() : programArgs;
        if (dependencies.isEmpty()) {
            return launch(mainClass, output, preview, null, safeArgs);
        } // if
        Path descriptor = GuestClassPath.write(output, dependencies);
        Path implementation = loaderLocation(GuestSystemClassLoader.class.getProtectionDomain().getCodeSource()
            .getLocation());
        return launch(mainClass, implementation, preview, descriptor, safeArgs);
    } // launch

    /**
     * Converts the loader implementation's code-source URL to its launch path.
     * @param location Loader code-source location.
     * @return Filesystem location.
     * @throws IOException If the code-source URL cannot be represented as a URI.
     */
    static Path loaderLocation(URL location) throws IOException {
        try {
            return Path.of(location.toURI());
        } catch (URISyntaxException failure) {
            throw new IOException("Invalid guest loader location", failure);
        } // try
    } // loaderLocation

    /**
     * Configures the connector, optionally selecting the prepared-path system loader.
     *
     * @param mainClass Guest entry point.
     * @param classPath Initial JVM class path.
     * @param preview Whether preview bytecode is enabled.
     * @param descriptor Prepared-path descriptor, or null for the existing JVM loader.
     * @param programArgs Ordered arguments forwarded to {@code main}.
     * @return Suspended guest VM.
     * @throws IOException On process creation failure.
     * @throws IllegalConnectorArgumentsException On invalid JDI arguments.
     * @throws VMStartException On guest startup failure.
     */
    private static VirtualMachine launch(String mainClass, Path classPath, boolean preview, Path descriptor,
            List<String> programArgs) throws IOException, IllegalConnectorArgumentsException, VMStartException {
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> arguments = connector.defaultArguments();
        String path = classPath.toAbsolutePath().toString();
        // JDI removes its quote delimiters before passing the argument to the JVM.
        // Private-use characters cannot collide with JDI's generated ASCII options.
        char quote = '\uE000';
        StringBuilder literals = new StringBuilder(path).append(mainClass)
                .append(System.getProperty("java.home")).append(descriptor);
        for (String arg : programArgs) {
            literals.append(arg);
        } // for
        while (literals.indexOf(String.valueOf(quote)) >= 0) {
            quote++;
        } // while
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        arguments.get("quote").setValue(String.valueOf(quote));
        arguments.get("main").setValue(formatMainArgument(mainClass, programArgs, quote, windows));
        String options = "-Djava.awt.headless=true -classpath " + quote + path + quote;
        if (descriptor != null) {
            options += " -Xshare:off -Djava.system.class.loader=" + GuestSystemClassLoader.class.getName()
                + " -D" + GuestSystemClassLoader.DESCRIPTOR_PROPERTY + "=" + quote + descriptor + quote;
        } // if
        if (preview) {
            options = "--enable-preview " + options;
        } // if
        arguments.get("options").setValue(options);
        // Lists virtual threads among the guest's threads, so guest calls can tell whether one of them may need the
        // capturing thread's call to wait, or may raise events while a call pauses requests.
        arguments.get("includevirtualthreads").setValue("y");
        try {
            return connector.launch(arguments);
        } catch (VMStartException failure) {
            throw startFailure(failure, START_DIAGNOSTIC_WAIT);
        } // try
    } // launch

    /**
     * Formats the JDI {@code main} connector argument from the entry class and ordered program arguments.
     *
     * <p>Each argument is wrapped in the private-use {@code quote} character so JDI's command tokenizer passes it
     * as one array element without splitting on whitespace or dropping empty strings. On Windows, OpenJDK's
     * {@code ProcessImpl} passes elements that begin and end with {@code "} verbatim to {@code CreateProcessW}, so
     * quoting each argument under Windows {@code CommandLineToArgvW} rules preserves spaces, empty strings, embedded
     * double quotes, trailing backslashes, and wildcard characters through Windows process creation.</p>
     *
     * @param mainClass Guest entry point.
     * @param programArgs Ordered arguments forwarded to {@code main}.
     * @param quote Quote character not present in any literal.
     * @param windows Whether the host JVM uses Windows process creation.
     * @return Formatted JDI {@code main} value.
     */
    static String formatMainArgument(String mainClass, List<String> programArgs, char quote, boolean windows) {
        StringBuilder mainCommand = new StringBuilder(mainClass);
        for (String arg : programArgs) {
            String encoded = windows ? windowsQuote(arg) : arg;
            mainCommand.append(' ').append(quote).append(encoded).append(quote);
        } // for
        return mainCommand.toString();
    } // formatMainArgument

    /**
     * Encodes one argument as a double-quoted Windows command-line token following {@code CommandLineToArgvW} rules.
     *
     * @param arg Raw argument value.
     * @return Double-quoted token safe to pass verbatim to Windows process creation.
     */
    static String windowsQuote(String arg) {
        StringBuilder quoted = new StringBuilder(arg.length() + 2).append('"');
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char ch = arg.charAt(i);
            if (ch == '\\') {
                backslashes++;
                continue;
            } // if
            if (ch == '"') {
                quoted.append("\\".repeat(backslashes * 2 + 1)).append('"');
                backslashes = 0;
                continue;
            } // if
            if (backslashes > 0) {
                quoted.append("\\".repeat(backslashes));
                backslashes = 0;
            } // if
            quoted.append(ch);
        } // for
        if (backslashes > 0) {
            quoted.append("\\".repeat(backslashes * 2));
        } // if
        return quoted.append('"').toString();
    } // windowsQuote

    /**
     * Adds the failed guest's exit status and bounded output prefixes to a JDI startup failure.
     *
     * <p>JDI reports only the launch command, but its exception retains the guest process. That process has
     * normally exited; waits are still bounded, a guest that is somehow still running is stopped, and output is
     * read by daemon threads so an inherited open stream cannot block the caller.</p>
     *
     * @param failure JDI startup failure.
     * @param wait Shared bound on waiting for the exit status and both streams.
     * @return Failure with the same process, whose message includes the guest diagnostics.
     */
    static VMStartException startFailure(VMStartException failure, Duration wait) {
        Process process = failure.process();
        if (process == null) {
            return failure;
        } // if
        long deadline = System.nanoTime() + wait.toNanos();
        FutureTask<byte[]> stderr = capture(process.getErrorStream());
        FutureTask<byte[]> stdout = capture(process.getInputStream());
        String status;
        try {
            status = process.waitFor(wait.toNanos(), TimeUnit.NANOSECONDS) ? exitStatus(process.exitValue())
                : "unavailable (the guest was still running and was stopped)";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status = "unavailable (interrupted)";
        } // try
        if (process.isAlive()) {
            process.destroyForcibly();
        } // if
        String message = failure.getMessage() + System.lineSeparator() + "Guest exit status: " + status
            + System.lineSeparator() + "Guest stderr: " + output(stderr, deadline)
            + System.lineSeparator() + "Guest stdout: " + output(stdout, deadline);
        VMStartException detailed = new VMStartException(message, process);
        detailed.initCause(failure);
        return detailed;
    } // startFailure

    /**
     * Formats an exit status, adding hexadecimal for values such as Windows NTSTATUS codes.
     *
     * @param status Process exit status.
     * @return Diagnostic text.
     */
    static String exitStatus(int status) {
        return status >= 0 && status <= 255 ? Integer.toString(status)
            : status + String.format(Locale.ROOT, " (0x%08X)", status);
    } // exitStatus

    /**
     * Starts reading a bounded prefix of one guest stream on a daemon thread.
     *
     * @param stream Guest output stream.
     * @return Pending prefix, one byte longer than the limit when output was truncated.
     */
    private static FutureTask<byte[]> capture(InputStream stream) {
        FutureTask<byte[]> task = new FutureTask<>(() -> {
            try (stream) {
                return stream.readNBytes(START_OUTPUT_LIMIT + 1);
            } // try
        });
        Thread reader = new Thread(task, "guest-start-diagnostic");
        reader.setDaemon(true);
        reader.start();
        return task;
    } // capture

    /**
     * Describes a captured stream prefix, or why it is unavailable by the deadline.
     *
     * @param capture Pending prefix.
     * @param deadline {@link System#nanoTime()} deadline.
     * @return Diagnostic text.
     */
    private static String output(FutureTask<byte[]> capture, long deadline) {
        byte[] bytes;
        try {
            bytes = capture.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException open) {
            capture.cancel(true);
            return "unavailable (the stream was still open)";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "unavailable (interrupted)";
        } catch (ExecutionException unreadable) {
            return "unavailable (" + unreadable.getCause() + ")";
        } // try
        boolean truncated = bytes.length > START_OUTPUT_LIMIT;
        String text = new String(bytes, 0, Math.min(bytes.length, START_OUTPUT_LIMIT), Charset.defaultCharset())
            .strip();
        if (text.isEmpty()) {
            return "(empty)";
        } // if
        return text + (truncated ? " [truncated]" : "");
    } // output

} // GuestLauncher
