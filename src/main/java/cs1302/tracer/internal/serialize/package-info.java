/**
 * Trace rendering from completed execution snapshots through final JSON.
 *
 * <p>{@link cs1302.tracer.internal.serialize.TraceRendering} owns root selection, presentation, envelope freezing,
 * and batch response encoding. Execution retains status and diagnostics; batch processing retains correlation,
 * ordering, and writing. Its format adapters preserve their distinct wire contracts.
 * {@link cs1302.tracer.internal.execution.TraceCompletion} coordinates snapshot eligibility and rendering-failure
 * rules for envelope CLI and Java/NDJSON workers. Ordinary CLI renders its capture directly.
 * {@link cs1302.tracer.internal.serialize.PyTutorSerializer} produces Python Tutor-compatible output, and
 * {@link cs1302.tracer.internal.serialize.ModernTraceSerializer} produces modern object-graph output.
 * Both apply presentation options and source metadata to captured state.
 * Both preserve captured invocation IDs independently of changing source locations, locals, and output grouping;
 * Python Tutor renders the numeric identity as {@code frame_id} and its decimal string as {@code unique_hash}.
 * Type-style presentation includes generated lambda return and parameter types without rewriting lambda bodies.
 * Prepared rendering uses detached {@link cs1302.tracer.internal.SubmittedSources} rather than reparsing input.
 * Raw-source rendering uses the shared parser without requiring successful compilation or a main method.
 * Metadata projection stays at each format's existing call point to preserve failure precedence.
 * Primitive binary descriptors are derived at rendering time and omitted unless requested.
 * Their <a href="https://github.com/cs1302uga/cs1302-tracer/blob/main/docs/reference/output.md#encoding-definitions-and-references">
 * encoding reference</a> distinguishes normative specifications from informative explanations.
 * Changes to internal Java tracing APIs must
 * preserve these serialized contracts unless an output-format change is explicitly intended.</p>
 */
package cs1302.tracer.internal.serialize;
