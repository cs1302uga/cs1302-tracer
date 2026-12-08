package cs1302.tracer.internal.classpath;

import java.io.Serializable;
import java.util.Objects;
import org.apiguardian.api.API;

/**
 * Structured details for a class-path preparation failure, embedded in the version 1 result envelope when
 * {@code stopReason} is {@code class_path_error}.
 *
 * @param entry Class-path entry as supplied by the caller (for example {@code empty/*}, {@code missing.jar}, or a
 *     formatted root/glob selection).
 * @param path Resolved host filesystem path (or the non-host path string when resolution failed).
 * @param reason Stable machine-readable failure code ({@code not_found}, {@code no_matches}, {@code not_a_directory},
 *     {@code invalid_archive}, {@code not_a_file}, {@code link_failure}, {@code nonlocal_filesystem}, or
 *     {@code io_error}).
 */
@API(status = API.Status.INTERNAL, since = "4.4.1")
public record ClassPathError(String entry, String path, String reason) implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * Requires non-null structured fields.
     *
     * @param entry Caller-supplied entry label.
     * @param path Resolved or failing path.
     * @param reason Stable machine-readable failure reason.
     */
    public ClassPathError {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(reason, "reason");
    } // ClassPathError

} // ClassPathError
