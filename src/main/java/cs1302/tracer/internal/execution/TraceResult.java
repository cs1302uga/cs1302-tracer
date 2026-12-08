package cs1302.tracer.internal.execution;

import org.apiguardian.api.API;

import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.classpath.ClassPathError;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Versioned opt-in job result. The trace payload retains its existing format.
 *
 * @param schemaVersion Envelope schema version.
 * @param format Payload format name.
 * @param status completed, stopped, or failed.
 * @param stopReason Machine-readable reason, or null on normal completion.
 * @param phase Phase at completion or failure.
 * @param complete Whether execution and capture completed normally.
 * @param trace Payload; null when unavailable, empty steps when capture ran without snapshots.
 * @param limits Effective trace policy.
 * @param args Ordered program arguments supplied for the job.
 * @param counters Resource accounting and snapshot counters.
 * @param diagnostics Human-readable diagnostics; never an isolation attestation.
 * @param stdout Bounded guest standard output, decoded as UTF-8.
 * @param stderr Bounded guest standard error, decoded as UTF-8.
 * @param classPathError Structured class-path error details when {@code stopReason} is {@code class_path_error},
 *     otherwise null.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public record TraceResult(int schemaVersion, String format, String status, String stopReason, String phase,
        boolean complete, Object trace, TraceLimits limits, List<String> args, Map<String, Long> counters,
        List<String> diagnostics, String stdout, String stderr, ClassPathError classPathError) {

    /**
     * Normalizes program arguments to an immutable list.
     */
    public TraceResult {
        args = args == null ? List.of() : List.copyOf(args);
    } // TraceResult

    /**
     * Constructs a TraceResult without class-path error details.
     *
     * @param schemaVersion Envelope schema version.
     * @param format Payload format name.
     * @param status completed, stopped, or failed.
     * @param stopReason Machine-readable reason, or null on normal completion.
     * @param phase Phase at completion or failure.
     * @param complete Whether execution and capture completed normally.
     * @param trace Payload; null when unavailable, empty steps when capture ran without snapshots.
     * @param limits Effective trace policy.
     * @param args Ordered program arguments supplied for the job.
     * @param counters Resource accounting and snapshot counters.
     * @param diagnostics Human-readable diagnostics.
     * @param stdout Bounded guest standard output.
     * @param stderr Bounded guest standard error.
     */
    public TraceResult(int schemaVersion, String format, String status, String stopReason, String phase,
            boolean complete, Object trace, TraceLimits limits, List<String> args, Map<String, Long> counters,
            List<String> diagnostics, String stdout, String stderr) {
        this(schemaVersion, format, status, stopReason, phase, complete, trace, limits, args, counters,
                diagnostics, stdout, stderr, null);
    } // TraceResult

    /**
     * Constructs a TraceResult without program arguments or class-path error details.
     *
     * @param schemaVersion Envelope schema version.
     * @param format Payload format name.
     * @param status completed, stopped, or failed.
     * @param stopReason Machine-readable reason, or null on normal completion.
     * @param phase Phase at completion or failure.
     * @param complete Whether execution and capture completed normally.
     * @param trace Payload; null when unavailable, empty steps when capture ran without snapshots.
     * @param limits Effective trace policy.
     * @param counters Resource accounting and snapshot counters.
     * @param diagnostics Human-readable diagnostics.
     * @param stdout Bounded guest standard output.
     * @param stderr Bounded guest standard error.
     */
    public TraceResult(int schemaVersion, String format, String status, String stopReason, String phase,
            boolean complete, Object trace, TraceLimits limits, Map<String, Long> counters, List<String> diagnostics,
            String stdout, String stderr) {
        this(schemaVersion, format, status, stopReason, phase, complete, trace, limits, List.of(), counters,
                diagnostics, stdout, stderr, null);
    } // TraceResult

    /**
     * Creates a failed TraceResult with default unlimited limits.
     *
     * @param format Output format.
     * @param phase Failure phase.
     * @param diagnostic Human-readable diagnostic.
     * @return New failed TraceResult instance.
     */
    public static TraceResult failed(String format, String phase, String diagnostic) {
        return failed(format, phase, diagnostic, TraceLimits.unlimited());
    } // failed

    /**
     * Creates a failed TraceResult with specified effective limits.
     *
     * @param format Output format.
     * @param phase Failure phase.
     * @param diagnostic Human-readable diagnostic.
     * @param limits Effective trace limits.
     * @return New failed TraceResult instance.
     */
    public static TraceResult failed(String format, String phase, String diagnostic, TraceLimits limits) {
        return failed(format, phase, diagnostic, limits, List.of());
    } // failed

    /**
     * Creates a failed TraceResult with specified effective limits and program arguments.
     *
     * @param format Output format.
     * @param phase Failure phase.
     * @param diagnostic Human-readable diagnostic.
     * @param limits Effective trace limits.
     * @param args Ordered program arguments supplied for the job.
     * @return New failed TraceResult instance.
     */
    public static TraceResult failed(String format, String phase, String diagnostic, TraceLimits limits,
            List<String> args) {
        return new TraceResult(1, format, "failed", phase + "_error", phase, false, null,
                limits != null ? limits : TraceLimits.unlimited(), args, Collections.emptyMap(), List.of(diagnostic),
                "", "");
    } // failed

    /**
     * Creates a stopped TraceResult with default unlimited limits.
     *
     * @param format Output format.
     * @param reason Machine-readable reason.
     * @param diagnostic Human-readable diagnostic.
     * @return New stopped TraceResult instance.
     */
    public static TraceResult stopped(String format, String reason, String diagnostic) {
        return stopped(format, reason, diagnostic, TraceLimits.unlimited());
    } // stopped

    /**
     * Creates a stopped TraceResult with specified effective limits.
     *
     * @param format Output format.
     * @param reason Machine-readable reason.
     * @param diagnostic Human-readable diagnostic.
     * @param limits Effective trace limits.
     * @return New stopped TraceResult instance.
     */
    public static TraceResult stopped(String format, String reason, String diagnostic, TraceLimits limits) {
        return new TraceResult(1, format, "stopped", reason, "trace", false, null,
                limits != null ? limits : TraceLimits.unlimited(), List.of(), Collections.emptyMap(),
                List.of(diagnostic), "", "");
    } // stopped

} // TraceResult
