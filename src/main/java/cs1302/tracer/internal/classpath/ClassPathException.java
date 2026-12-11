package cs1302.tracer.internal.classpath;

import java.io.IOException;
import java.util.Objects;
import org.apiguardian.api.API;

/**
 * Signals a failure while resolving, expanding, reading, or copying a configured class-path dependency.
 * Carries structured {@link ClassPathError} details so execution sessions can distinguish class-path preparation
 * failures ({@code class_path_error}) from source compilation failures ({@code compile_error}).
 */
@API(status = API.Status.INTERNAL, since = "5.0.0")
public final class ClassPathException extends IOException {

    private static final long serialVersionUID = 1L;

    private final ClassPathError error;

    /**
     * Creates a class-path preparation exception without an underlying cause.
     *
     * @param error Structured failure details.
     * @param message Human-readable diagnostic naming the supplied entry and path.
     */
    public ClassPathException(ClassPathError error, String message) {
        super(message);
        this.error = Objects.requireNonNull(error, "error");
    } // ClassPathException

    /**
     * Creates a class-path preparation exception wrapping an underlying failure.
     *
     * @param error Structured failure details.
     * @param message Human-readable diagnostic naming the supplied entry and path.
     * @param cause Underlying failure.
     */
    public ClassPathException(ClassPathError error, String message, Throwable cause) {
        super(message, cause);
        this.error = Objects.requireNonNull(error, "error");
    } // ClassPathException

    /**
     * Returns the structured class-path error details.
     *
     * @return Immutable error record.
     */
    public ClassPathError error() {
        return this.error;
    } // error

    /**
     * Returns the entry as supplied by the caller.
     *
     * @return Entry label.
     */
    public String entry() {
        return this.error.entry();
    } // entry

    /**
     * Returns the resolved or failing path string.
     *
     * @return Path string.
     */
    public String path() {
        return this.error.path();
    } // path

    /**
     * Returns the stable machine-readable reason code.
     *
     * @return Reason code.
     */
    public String reason() {
        return this.error.reason();
    } // reason

    /**
     * Returns the human-readable message directly so session diagnostics omit internal exception class names.
     *
     * @return Diagnostic message.
     */
    @Override
    public String toString() {
        return getMessage();
    } // toString

} // ClassPathException
