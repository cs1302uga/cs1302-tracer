/**
 * Debugger execution, source analysis, reachable-heap inspection, and job-scoped observation.
 *
 * <p>{@link cs1302.tracer.internal.trace.DebugTraceHelper} coordinates dedicated JDI event handling.
 * The package-private snapshot capture module assembles complete
 * {@link cs1302.tracer.internal.trace.ExecutionSnapshot} values for both guest paths, hiding type prepass ordering,
 * static-field scope and presentation order, and shared heap traversal. Sessions retain budget and admission ownership.
 * Source analysis and prepared class-file descriptors and signatures supply evidence for generic type label
 * and lambda reconstruction; source analysis checks the active {@link cs1302.tracer.internal.execution.TraceSession}
 * deadline per unit and declaration and stops promptly with {@code source_analysis_timeout} if the deadline expires
 * before guest tracing proceeds. Source-derived type, allocation-site, static-lambda, and frame-observation indexes
 * key top-level and member declarations by JVM binary name (and erased binary parameter names for methods) to match
 * JDI lookups, skipping local, anonymous, and enum-constant-body types. Binary declaration identities stay separate
 * from canonical display names.
 * {@link cs1302.tracer.internal.trace.ReifiedTypeMetadata} owns type evidence for one snapshot,
 * {@link cs1302.tracer.internal.trace.InputObservation} owns per-job standard-input tracking (registering no reader
 * method-exit requests when stdin is empty, narrowing raw stream requests to {@code System.in} once initialized, and
 * disabling requests once input is exhausted),
 * package-private {@code FrameCallTracker} owns per-job frame invocation identities ({@code callId}) using one-shot
 * {@code STEP_OUT} requests so consecutive or recursive calls receive distinct identities without intercepting deeper
 * callees. Identities range from zero through {@link java.lang.Integer#MAX_VALUE}, inclusive, are shared across
 * captured threads within one job, and remain stable across line/local changes and snapshot retention. Allocation
 * fails at exhaustion instead of wrapping or recycling an identity.
 * {@link cs1302.tracer.internal.trace.JobOutput} owns each job's captured output and finalization.
 * Hidden binary lambda objects have separate functional-interface views. Heap inspection finalizes their
 * interface-based {@code λ} headings after traversal without changing semantic generic bindings or source
 * implementation bodies. Reconstructed static lambda and pass-through method-reference text is installed only on the
 * object the field's initializer stored, which {@link cs1302.tracer.internal.trace.StaticLambdaOrigins} records through
 * job-owned field-modification watchpoints that suspend no thread.</p>
 *
 * <p>Package-private {@link cs1302.tracer.internal.trace.HeapInspection} owns one snapshot's reachable reference
 * queue, admitted identities, heap values, and JDI inspection. It borrows the snapshot's type evidence;
 * capture retains root ordering, source observations, input/output sampling, and completed-snapshot admission.
 * {@link cs1302.tracer.internal.trace.TraceValue} contains host-owned captured values, independently of JDI
 * conversion. Inspection preserves trusted invocation and field-only policies. Trusted collection capture
 * recognizes implemented interfaces, including set wrappers, preserves returned element order and identities,
 * and falls back for the inspected object when its accessor throws a guest exception or returns null.
 * Reads that inspection's own guest calls make are not observed, so input consumed there can be absent from the
 * logical cursor.
 * {@link cs1302.tracer.internal.trace.JavaTimeInspection} selects validated stored components of supported
 * {@code java.time} objects for trusted inspection without guest calls. Heap inspection retains their
 * budget accounting and descendant admission; field-only inspection retains raw fields. Field-only inspection keeps
 * class objects, class loaders including subclasses, modules, and module layers opaque, as trusted inspection
 * keeps JDK platform objects, so their loader and module fields cannot pull the JDK module graph into a snapshot.</p>
 *
 * <p>Dedicated and persistent guest execution share capture and observation policies. Retained snapshots must remain
 * valid after guest completion or reuse, without depending on mutable buffers from later jobs.
 * {@link cs1302.tracer.internal.trace.PersistentGuestSession} reports, between jobs, an object-ID watermark that
 * bounds the guest debugger's per-object table and whether the last job left work that could still run during a
 * later job; deciding when to replace the guest stays with the batch worker.</p>
 *
 * <p>Package-private {@code GuestInvocation} makes every guest method call the tracer makes, such as trusted
 * inspection's accessor calls and output flushing. Each event loop opens its scope with the loop's class admission,
 * which {@code JobClassRegistration} shares between dedicated and persistent loops, with the sets the loop keeps: the
 * exit of the job's outermost main call and, on a reusable guest, the job-completion sentinel, and with the job events
 * that quiet trusted-inspection calls ({@code toArray}, {@code entrySet}, {@code getKey}, {@code getValue}, and
 * {@code getRGB}, batched across map inspection) pause while running single-threaded when no other thread of the job
 * is alive, until a job thread starts or the call stalls and shares. While a call runs, the scope's helper thread takes
 * the guest's events: the invoking thread's events
 * and other threads' class preparations are handled without a snapshot, and other threads' events are deferred, with
 * their threads kept suspended, until the loop has finished the capture and handles them in order. A call whose thread
 * stops making progress for a stall limit, or that reaches an event limit or a hold limit while threads are kept
 * suspended, releases them, except those at kept sets, and their events during that call are dropped; the event-loop
 * thread then records a diagnostic in its trace session. Event loops keep ownership of snapshots, deferred-set
 * handling, and resumption; the helper never uses the thread's trace session. Output flushing lets only the capturing
 * thread run: it skips both standard streams while any other thread, JVM system threads included, runs an output
 * stream or writer method or owns such an object's monitor, and skips a stream whose JDK internal lock another thread
 * holds or whose chain of streams ends at a JDK stream other than a file stream, such as a pipe. A call that lets
 * only its thread run and runs for the stall limit without raising an event of its own lets the other threads run
 * until it returns, then suspends them again. Guest launchers include virtual threads in the guest's thread list.</p>
 *
 * <p>Guest launchers pass the prepared binary dependency order from
 * {@link cs1302.tracer.internal.CompilationHelper.CompilationResult} through a job-owned descriptor.
 * Dedicated and persistent guests use the explicit loaders in {@code internal.guest};
 * archive views and optional dependency copies remain owned by
 * {@link cs1302.tracer.internal.classpath.PreparedClassPath}, held by
 * {@link cs1302.tracer.internal.SourcePreparation} until guest execution and source analysis finish.
 * Generic superclass and interface bindings compose across hierarchy levels; instance fields use the metadata of
 * their declaring owner, including inherited and hidden fields. Binary generic declarations do not require library
 * source or local-variable debug tables. Unresolved arguments retain conservative erased or wildcard labels.
 * Precompiled dependency classes supply runtime behavior and type evidence, but do not add source-line
 * breakpoints to submitted or discovered Java source.</p>
 *
 * <p>Primitive trace values are immutable. Boolean conversion reuses
 * {@link cs1302.tracer.internal.trace.TraceValue.Primitive.Boolean#TRUE} and
 * {@link cs1302.tracer.internal.trace.TraceValue.Primitive.Boolean#FALSE}; these constants contain no job state.</p>
 */
package cs1302.tracer.internal.trace;
