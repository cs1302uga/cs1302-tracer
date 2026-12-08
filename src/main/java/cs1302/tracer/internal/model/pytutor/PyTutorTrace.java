package cs1302.tracer.internal.model.pytutor;

import org.apiguardian.api.API;

import com.google.gson.annotations.SerializedName;
import cs1302.tracer.internal.model.SourceMetadata;
import java.util.List;
import java.util.Map;

/**
 * Represents the root OnlinePythonTutor trace output format.
 *
 * @param code The original Java source code.
 * @param sources All submitted source files keyed by relative path.
 * @param entryFile The selected entry point source path.
 * @param stdin The input provided via standard input.
 * @param args The ordered program arguments provided to the program.
 * @param trace The list of trace steps representing memory snapshots.
 * @param userlog User log messages, if any.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public record PyTutorTrace(@SerializedName("code") String code, @SerializedName("stdin") String stdin,
        @SerializedName("args") List<String> args, @SerializedName("trace") List<TraceStep> trace,
        @SerializedName("userlog") String userlog, @SerializedName("sources") Map<String, String> sources,
        @SerializedName("entryFile") String entryFile) {

    /**
     * Normalizes program arguments to an immutable list.
     */
    public PyTutorTrace {
        args = args == null ? List.of() : List.copyOf(args);
    } // PyTutorTrace

    /**
     * Constructs a trace and derives source metadata from the original input.
     *
     * @param code Original source input.
     * @param stdin Standard input.
     * @param trace Trace steps.
     * @param userlog User log messages.
     */
    public PyTutorTrace(String code, String stdin, List<TraceStep> trace, String userlog) {
        this(code, stdin, List.of(), trace, userlog, SourceMetadata.from(code));
    } // PyTutorTrace

    /**
     * Constructs a trace with program arguments using source metadata parsed once.
     *
     * @param code Original source input.
     * @param stdin Standard input.
     * @param args Ordered program arguments.
     * @param trace Trace steps.
     * @param userlog User log messages.
     * @param metadata Parsed source metadata.
     */
    public PyTutorTrace(String code, String stdin, List<String> args, List<TraceStep> trace, String userlog,
            SourceMetadata metadata) {
        this(code, stdin, args, trace, userlog, metadata.sources(), metadata.entryFile());
    } // PyTutorTrace

} // PyTutorTrace
