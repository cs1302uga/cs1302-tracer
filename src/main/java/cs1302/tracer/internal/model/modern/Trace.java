package cs1302.tracer.internal.model.modern;

import org.apiguardian.api.API;

import com.google.gson.annotations.SerializedName;
import cs1302.tracer.internal.model.SourceMetadata;
import java.util.List;
import java.util.Map;

/**
 * Root output model for the modern trace format.
 *
 * @param code The original Java source code (or delimited multi-file stream).
 * @param sources All submitted source files keyed by relative path.
 * @param entryFile The selected entry point source path.
 * @param format The trace format identifier ("modern").
 * @param stdin The standard input provided to the program.
 * @param args The ordered program arguments provided to the program.
 * @param steps The sequential list of trace steps.
 * @param breakpoints Optional mapping of breakpoint line numbers to steps when tracing specific breakpoints.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public record Trace(@SerializedName("code") String code, @SerializedName("format") String format,
        @SerializedName("stdin") String stdin, @SerializedName("args") List<String> args,
        @SerializedName("steps") List<Step> steps,
        @SerializedName("breakpoints") Map<Integer, Object> breakpoints,
        @SerializedName("sources") Map<String, String> sources, @SerializedName("entryFile") String entryFile) {

    /**
     * Normalizes program arguments to an immutable list.
     */
    public Trace {
        args = args == null ? List.of() : List.copyOf(args);
    } // Trace

    /**
     * Constructs a trace and derives its source metadata from the original input.
     *
     * @param code Original source input.
     * @param format Format identifier.
     * @param stdin Standard input.
     * @param steps Sequential steps, or null for breakpoint output.
     * @param breakpoints Breakpoint output, or null for sequential output.
     */
    public Trace(String code, String format, String stdin, List<Step> steps, Map<Integer, Object> breakpoints) {
        this(code, format, stdin, List.of(), steps, breakpoints, SourceMetadata.from(code));
    } // Trace

    /**
     * Constructs a trace with program arguments using source metadata parsed once.
     *
     * @param code Original source input.
     * @param format Format identifier.
     * @param stdin Standard input.
     * @param args Ordered program arguments.
     * @param steps Sequential steps.
     * @param breakpoints Breakpoint output.
     * @param metadata Parsed source metadata.
     */
    public Trace(String code, String format, String stdin, List<String> args, List<Step> steps,
            Map<Integer, Object> breakpoints, SourceMetadata metadata) {
        this(code, format, stdin, args, steps, breakpoints, metadata.sources(), metadata.entryFile());
    } // Trace

    /**
     * Constructs a full sequential trace with stdin.
     *
     * @param code The source code.
     * @param stdin The standard input.
     * @param steps The trace steps.
     */
    public Trace(String code, String stdin, List<Step> steps) {
        this(code, "modern", stdin == null ? "" : stdin, steps, null);
    } // Trace

    /**
     * Constructs a breakpoint-mapped trace with stdin.
     *
     * @param code The source code.
     * @param stdin The standard input.
     * @param breakpoints The breakpoints map.
     */
    public Trace(String code, String stdin, Map<Integer, Object> breakpoints) {
        this(code, "modern", stdin == null ? "" : stdin, null, breakpoints);
    } // Trace

    /**
     * Constructs a full sequential trace defaulting to empty stdin.
     *
     * @param code The source code.
     * @param steps The trace steps.
     */
    public Trace(String code, List<Step> steps) {
        this(code, "", steps);
    } // Trace

    /**
     * Constructs a breakpoint-mapped trace defaulting to empty stdin.
     *
     * @param code The source code.
     * @param breakpoints The breakpoints map.
     */
    public Trace(String code, Map<Integer, Object> breakpoints) {
        this(code, "", breakpoints);
    } // Trace

} // Trace
