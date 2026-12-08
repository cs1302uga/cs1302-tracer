package cs1302.tracer.internal.batch;

import org.apiguardian.api.API;

import cs1302.tracer.internal.SourcePreparation;
import cs1302.tracer.internal.SubmittedSources;
import cs1302.tracer.internal.SourceDelimiters;
import cs1302.tracer.internal.execution.TraceJob;
import cs1302.tracer.internal.execution.TraceCompletion;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceResult;
import cs1302.tracer.internal.execution.TraceSession;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TypeStyle;
import cs1302.tracer.internal.trace.TraceDispatch;
import cs1302.tracer.internal.trace.PersistentGuestSession;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Executes batch trace jobs sequentially, reusing a persistent guest for single-stack jobs and creating
 * a dedicated guest for multithread jobs.
 *
 * <p>A reusable guest is replaced before the next single-stack job when it has completed
 * {@code maxJobsPerWorker} jobs, when it is no longer alive, when its last job left work behind
 * ({@link PersistentGuestSession#hasLeftoverWork()}), or when its debugger agent has issued
 * {@link #OBJECT_ID_LIMIT} object IDs. Replacement happens before the job's trace session starts, so it is not
 * charged to the job's elapsed time or deadline.</p>
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public final class BatchTraceWorker implements AutoCloseable {

    /**
     * Object-ID watermark at which a reusable guest is replaced before the next job (issue #104).
     *
     * <p>The guest's JDWP agent keeps an entry for each object ID it has issued, until the object is collected or the
     * debugger disposes of the ID, and walks all of them on each VM-wide suspend and resume, so jobs that identify
     * many objects, such as trusted inspection of a collection whose iterator creates new elements, make every later
     * job on the same guest slower. Replacing the guest costs one guest startup and discards the table. The limit
     * balances that startup cost {@code S} against the per-entry cost {@code k} each later job pays:
     * {@code L = S / k}, clamped to [5,000, 20,000].</p>
     *
     * <p>Calibrated on 2026-12-06 on macOS (Apple silicon) with JDK 25.0.5 and JDK 21.0.13. {@code S}, the median of
     * 20 {@code close()} plus {@code create()} cycles, was 58 ms on both JDKs. Counting the slower first job on a cold
     * guest, a replacement cost 0.16 to 0.27 s per job in batch runs. {@code k}, the growth in per-job time divided by
     * the 101,757 IDs each job added, was 143 &micro;s (JDK 21) and 186 &micro;s (JDK 25, under heavy host load) per
     * carried ID for trusted inspection of a collection that boxes new elements, and 36 to 37 &micro;s for a
     * field-only job run after such jobs. {@code S / k} is 310 to 1,600, or 860 to 7,500 with the cold-guest cost, so
     * the limit is the clamp's floor.</p>
     *
     * <p>Ordinary jobs also count toward the limit. A fresh guest starts at a watermark of about 240, and its first job
     * adds about 280 one-time IDs. After that, a hello-world job adds about 15 IDs, while a job that reads a
     * {@code Scanner}, builds a short stream or fills a 100-element list of strings adds about 130 to 230. A worker
     * running only such small jobs therefore replaces its guest about every 20 to 35 jobs, often before the default
     * {@code maxJobsPerWorker}; at 0.16 to 0.27 s per replacement that amortizes to about 5 to 14 ms per job.</p>
     */
    static final long OBJECT_ID_LIMIT = 5_000L;

    private final int maxJobsPerWorker;
    private final long objectIdLimit;
    private PersistentGuestSession session;
    private final Callable<PersistentGuestSession> sessionFactory;

    /**
     * Constructs a worker with specified job recycling threshold.
     *
     * @param maxJobsPerWorker Maximum jobs before the guest process is recycled.
     */
    public BatchTraceWorker(int maxJobsPerWorker) {
        this(maxJobsPerWorker, PersistentGuestSession::create);
    } // BatchTraceWorker

    /**
     * Constructs a worker with a supplied guest launcher.
     *
     * @param maxJobsPerWorker Maximum jobs before recycling.
     * @param sessionFactory Launcher used when a new guest is needed.
     */
    BatchTraceWorker(int maxJobsPerWorker, Callable<PersistentGuestSession> sessionFactory) {
        this(maxJobsPerWorker, sessionFactory, OBJECT_ID_LIMIT);
    } // BatchTraceWorker

    /**
     * Constructs a worker with a supplied guest launcher and object-ID limit.
     *
     * @param maxJobsPerWorker Maximum jobs before recycling.
     * @param sessionFactory Launcher used when a new guest is needed.
     * @param objectIdLimit Object-ID watermark at which a reusable guest is replaced before the next job.
     */
    BatchTraceWorker(int maxJobsPerWorker, Callable<PersistentGuestSession> sessionFactory, long objectIdLimit) {
        this.maxJobsPerWorker = Math.max(1, maxJobsPerWorker);
        this.sessionFactory = sessionFactory;
        this.objectIdLimit = objectIdLimit;
    } // BatchTraceWorker

    /**
     * Ensures an active, healthy persistent guest session.
     *
     * <p>The object-ID probe runs last, only for a guest that is otherwise reusable. It runs between jobs, with the
     * guest parked at its ready sentinel, and a probe failure replaces the guest like any other health failure.
     * Leftover work is checked before the object-ID probe, so a guest being replaced for it is not probed.</p>
     *
     * @throws Exception If spawning the guest JVM fails.
     */
    private synchronized void ensureSession() throws Exception {
        boolean healthy = false;
        try {
            healthy = session != null && session.isAlive() && session.completedJobCount() < maxJobsPerWorker
                    && !session.hasLeftoverWork() && session.objectIdWatermark() < objectIdLimit;
        } catch (Throwable t) {
            healthy = false;
        } // try
        if (!healthy) {
            close();
            PersistentGuestSession created = sessionFactory.call();
            if (!created.isAlive()) {
                created.close();
                throw new IllegalStateException("Persistent guest session terminated during startup");
            } // if
            session = created;
        } // if
    } // ensureSession

    /**
     * Executes a single trace job request and produces a correlated response.
     *
     * @param req Job request specification.
     * @return Batch job response containing execution or error results.
     */
    public synchronized BatchJobResponse execute(BatchJobRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("BatchJobRequest cannot be null");
        } // if

        TraceLimits limits = req.resolveLimits();
        TraceFormat format = TraceFormat.PYTUTOR;
        List<String> args = List.of();
        try {
            format = req.resolveFormat();
            TypeStyle typeStyle = req.resolveTypeStyle();
            args = req.resolveArgs();
            TraceJob job = TraceJob.resolve(TraceJob.Profile.NDJSON, format, typeStyle, limits, req.inspection(),
                    req.breakpoints(), Boolean.TRUE.equals(req.allBreakpoints()),
                    Boolean.TRUE.equals(req.accumulateBreakpoints()), Boolean.TRUE.equals(req.multithread()),
                    Boolean.TRUE.equals(req.removeMainArgs()), Boolean.TRUE.equals(req.inlineStrings()),
                    Boolean.TRUE.equals(req.removeMethodThis()), true, Boolean.TRUE.equals(req.includePrimitiveBits()),
                    req.resolveClassPath());
            return new BatchJobResponse(req.id(), execute(req.source(), req.stdin(), args, job));
        } catch (IllegalArgumentException invalid) {
            return new BatchJobResponse(req.id(), TraceResult.failed(format.toString(), "validation",
                    invalid.getMessage(), limits, args));
        } // try
    } // execute

    /**
     * Executes resolved choices with program arguments without interpreting a wire request.
     * @param source Submitted source.
     * @param stdin Guest input, or null for empty input.
     * @param args Ordered program arguments, or null for no arguments.
     * @param job Effective tracing choices.
     * @return Detached execution result model.
     */
    public synchronized TraceResult execute(String source, String stdin, List<String> args, TraceJob job) {
        TraceLimits limits = job.limits();
        TraceFormat format = job.format();
        List<String> programArgs = args == null ? List.of() : List.copyOf(args);
        try {
            job.validateThreadFormat(false);
        } catch (IllegalArgumentException invalid) {
            return TraceResult.failed(format.toString(), "validation", invalid.getMessage(), limits, programArgs);
        } // try
        String input = stdin == null ? "" : stdin;
        try {
            prepareGuest(job);
        } catch (Throwable launchErr) {
            restoreInterruptIfInterrupted(launchErr);
            TraceResult errResult = TraceResult.failed(format.name().toLowerCase(Locale.ROOT), "tracer",
                    "Failed to launch persistent guest session: " + launchErr.getMessage(), limits, programArgs);
            return errResult;
        } // try

        try (TraceSession traceSession = new TraceSession(limits, job.inspection(),
                job.capture().retainsHistory(), job.evalEnumHash())) {
            if (job.multithread()) {
                traceSession.enableMultithread();
            } // if
            SubmittedSources submitted = null;
            try {
                Object payload;
                try (SourcePreparation prepared = prepareSource(source, job, traceSession)) {
                    submitted = prepared.submitted();
                    payload = performTrace(prepared, input, programArgs, job, traceSession);
                } // try
                if (session != null && !session.isAlive() && traceSession.stopReason() == null) {
                    traceSession.stop("guest_exit");
                } // if
                TraceResult result = traceSession.result(format.name().toLowerCase(Locale.ROOT), payload, null,
                        programArgs);
                return result;
            } catch (Throwable caught) {
                restoreInterruptIfInterrupted(caught);
                Object payload = TraceCompletion.workerRecovery(submitted, input, programArgs, job, traceSession,
                        caught);
                TraceResult result = traceSession.result(format.name().toLowerCase(Locale.ROOT), payload, caught,
                        programArgs);
                return result;
            } // try
        } // try
    } // execute

    /**
     * Selects a fresh guest for multithread jobs and reusable guests otherwise.
     *
     * @param job Effective job choices.
     * @throws Exception If guest launch fails.
     */
    private void prepareGuest(TraceJob job) throws Exception {
        if (job.multithread()) {
            close();
        } else {
            ensureSession();
        } // if
    } // prepareGuest

    /**
     * Requires the reusable guest established before dispatching a legacy job.
     *
     * @return Initialized guest session.
     */
    private PersistentGuestSession legacyGuest() {
        return java.util.Objects.requireNonNull(session, "Legacy guest must be prepared");
    } // legacyGuest

    /**
     * Admits source and prepares it at the established point after guest selection.
     * @param source Submitted source.
     * @param job Effective job choices.
     * @param traceSession Active tracing session.
     * @return Owned preparation, including its detached submitted-source description.
     * @throws Exception On source admission or compilation error.
     */
    private SourcePreparation prepareSource(String source, TraceJob job, TraceSession traceSession) throws Exception {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Source code cannot be empty");
        } // if

        TraceLimits limits = job.limits();
        traceSession.enforce((long) source.getBytes(StandardCharsets.UTF_8).length, limits.sourceBytes(),
                "source_limit");
        long files = SourceDelimiters.scan(source).size();
        traceSession.enforce(Math.max(1, files), limits.sourceFiles(), "source_file_limit");

        traceSession.phase("compile");
        SourcePreparation prepared = SourcePreparation.prepare(source, Optional.empty(), job.discovery(),
                job.dependencies());
        traceSession.addDiagnostics(prepared.compilation().diagnostics());
        return prepared;
    } // prepareSource

    /**
     * Captures and renders while the caller retains preparation ownership and detached recovery identity.
     * @param prepared Owned compilation and source evidence.
     * @param stdin Guest input.
     * @param args Ordered program arguments.
     * @param job Effective job choices.
     * @param traceSession Active tracing session.
     * @return Serialized payload.
     * @throws Exception On capture or rendering error.
     */
    private Object performTrace(SourcePreparation prepared, String stdin, List<String> args, TraceJob job,
            TraceSession traceSession) throws Exception {
        traceSession.phase("trace");
        if (session != null) {
            traceSession.attach(session.process(), false);
        } // if
        TraceDispatch dispatcher = job.multithread() ? TraceDispatch.dedicated()
                : TraceDispatch.persistent(legacyGuest());
        TraceDispatch.Capture captured = dispatcher.capture(prepared, job.capture().selection(), stdin, args);
        return TraceCompletion.workerSuccess(prepared.submitted(), stdin, args, job, traceSession, captured);
    } // performTrace

    /**
     * Restores interrupted status on current thread if caught throwable is an interruption.
     *
     * @param caught Throwable caught during execution.
     */
    static void restoreInterruptIfInterrupted(Throwable caught) {
        if (caught instanceof InterruptedException || caught instanceof java.io.InterruptedIOException) {
            Thread.currentThread().interrupt();
        } // if
    } // restoreInterruptIfInterrupted

    @Override
    public synchronized void close() {
        if (session != null) {
            session.close();
            session = null;
        } // if
    } // close

} // BatchTraceWorker
