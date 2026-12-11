# Architecture

The tracer compiles submitted Java programs, executes them in a guest JVM through
JDI, captures stacks and reachable heap objects, and renders Python Tutor or modern
JSON. Guest execution does not establish host isolation. The
[runner contract](../RUNNER_CONTRACT.md) defines separate hosting requirements.

Shared implementation terms and ownership rules are defined in the repository-root
[contributor glossary](https://github.com/cs1302uga/cs1302-tracer/blob/main/GLOSSARY.md);
user-facing terms are in the [glossary](../reference/glossary.md).
The [internal tracing guide](../guides/java-module-migration.md) describes contributor
call conventions; [Java integration](../reference/java-api.md) describes the supported
consumer interface.

## Entry points and execution flow

The supported interface is `cs1302.tracer.api`, plus the CLI launcher
`cs1302.tracer.App`. The executable JAR first enters the Java-8-compatible
`CliBootstrap` to diagnose unsupported runtimes. Supported launcher calls and
that bootstrap converge on `cs1302.tracer.internal.App`, which runs
`CliEnvironment` preflight before dispatching Picocli commands. Preflight owns
tool selection, bounded version probes, and running-JDK identity checks; it does
not change the JVM or apply to supported tracing API calls. A probe that is still
running when it times out, exceeds its output limit, or is interrupted is killed with
its descendants; a probe that has already exited, successfully or not, is left alone. The command class, parser ASTs, debugger objects,
wire models, and serializer configuration are internal implementation details.

`SourceBundle` assembles explicitly supplied source text before tracing. Its builder
captures individual files or caller-selected glob matches when added, owns ordered
logical paths and delimiter framing, and produces an immutable value with text and
UTF-8 exports. It does not prepare
classes, discover dependencies, or execute guests. Callers pass its `source()` to
the existing `TraceRequest` interface.

```mermaid
flowchart TD
    CLI[CLI launcher and internal commands] --> Ordinary[Ordinary CLI trace]
    CLI --> Envelope[Envelope CLI trace]
    CLI --> Batch[BatchTracer]
    Bundle[SourceBundle: immutable source text] --> Java
    Java[Tracer.trace] --> Worker[BatchTraceWorker]
    Batch --> Pool[BatchTraceService: admission and ordering]
    Pool --> Worker
    Ordinary --> Preparation[SourcePreparation]
    Envelope --> Preparation
    Worker --> Preparation
    Dependencies[TraceClassPath: deferred binary dependencies] --> Preparation
    Preparation --> Compiler[CompilationHelper: javac and temporary files]
    Preparation --> Submitted[SubmittedSources: detached text and source identities]
    Ordinary --> Dispatch[TraceDispatch]
    Envelope --> Dispatch
    Worker --> Dispatch
    Dispatch --> Dedicated[DebugTraceHelper: dedicated guest]
    Dispatch --> Persistent[PersistentGuestSession: reusable guest]
    Dedicated --> Capture[SnapshotCapture: stacks, statics, reachable heap]
    Persistent --> Capture
    Capture --> Heap[HeapInspection: reachable objects and JDI conversion]
    Capture --> Retention[SnapshotRetention through TraceSession]
    Ordinary --> Render[TraceRendering: ordinary, envelope, batch JSON]
    Envelope --> Completion[TraceCompletion: result payload and failure rules]
    Worker --> Completion
    Retention --> Completion
    Completion --> Render
    Submitted --> Completion
    Submitted --> Render
    Render --> Result[Ordinary JSON or detached result envelope]
```

`Tracer.trace` resolves a typed `TraceRequest` into an internal `TraceJob` and passes
it directly to the shared worker, without a wire-model conversion. It closes its
worker before returning a detached `TraceOutcome`. The Java caller profile selects
submitted-source discovery with compiled-source resolution. Single-stack requests use a persistent
guest owned for that operation; multithread requests use a dedicated guest.
Because each call owns its worker, thread-bound `TraceSession`, source preparation,
and guest, independent `Tracer` calls may run concurrently; see
[concurrent calls](../reference/java-api.md#concurrent-calls).

`BatchTracer` owns the NDJSON processor. `BatchTraceService` handles admission,
worker scheduling, correlation, and response ordering. Each `BatchTraceWorker`
executes jobs sequentially and owns guest reuse/recycling. Before each single-stack
job, `ensureSession` replaces the reusable guest when it is dead, has completed
`maxJobsPerWorker` jobs, has leftover work from the previous job
(`hasLeftoverWork()`), or has an object-ID watermark at or above
`OBJECT_ID_LIMIT` (5,000). Leftover work is read by `LeftoverWorkProbe` while
every guest thread is suspended at the job's completed sentinel, without running
guest code or creating guest objects: it compares live threads against the
baseline taken at the guest's first ready sentinel and checks
`java.lang.ref.Finalizer`'s unfinalized list and active stack frames, failing
closed (`UNKNOWN`) when the guest cannot be read or lacks that structure
([#107](https://github.com/cs1302uga/cs1302-tracer/issues/107)). Leftover work
is checked before the object-ID watermark, so a guest being replaced for it is
not probed. The watermark is the ID of one string the
`PersistentGuestSession` creates over JDWP while the guest is parked at its ready
sentinel; it is read last, only for a guest that is otherwise reusable, and a
failed read replaces the guest. The guest's JDWP agent assigns object IDs in
order without reuse, keeps a table entry for each ID it has sent, and walks the
whole table on every transition into and out of a VM-wide suspend. Entries leave
mainly when their objects are collected while unpinned; the agent also drops one
when the debugger disposes of its ID, which JDI does rarely and in batches. An
ID-heavy job, such as
trusted inspection of a collection that boxes new elements, would otherwise slow
every later job on that guest ([#104](https://github.com/cs1302uga/cs1302-tracer/issues/104)). The
replacement runs before the job's `TraceSession` exists, outside its elapsed time
and deadline. One-shot `Tracer.trace` calls never probe. Multithread jobs close
any reusable guest and use a fresh guest. The CLI batch command uses `BatchTracer`.

Dedicated and reusable guests both start through `GuestLauncher`. When a guest JVM
exits before the debugger attaches, it adds the guest's exit status and bounded
prefixes of its stderr and stdout to JDI's startup failure, so every caller's
diagnostic includes them.

Ordinary and envelope CLI tracing use dedicated guests. Ordinary output preserves
mode-specific roots, while envelopes contain a sequence root and status metadata.
`TraceRendering` owns ordinary root selection, sequence payload conversion, and final
JSON encoding for detached outcomes and batch responses. Execution supplies status and
diagnostics; batch processing supplies correlation, orders responses, and writes records.
`TraceCompletion` selects sequence-payload snapshots and rendering-failure precedence
for envelope CLI and Java/NDJSON worker results. Ordinary CLI renders its completed
capture directly. Completion coordinates rendering without taking over execution,
source preparation, output detachment, or result classification.

`Tracer.discoverBreakpoints` prepares submitted sources and reads class-file line
tables without launching a guest. CLI `list-breakpoints` also reads line tables,
with its file-input source-discovery behavior.

`TraceJob` resolves caller-specific defaults, effective inspection, source discovery,
capture intent, and presentation settings. Its Java, ordinary CLI, envelope CLI,
and NDJSON profiles preserve their existing contracts. The NDJSON adapter alone
interprets wire values and attaches request correlation. Breakpoint text stays
unparsed until each caller's established validation point: before source access
for CLI commands, and after compilation for Java and NDJSON jobs. Guest ownership,
session accounting, cancellation, and rendering stay with their existing owners.

The separate `cs1302-tracer-maven-plugin` artifact owns the POM-free Maven `run`
goal, argument tokenization, and CLI process cleanup. It launches the supported
`cs1302.tracer.App` entry point in a child JVM with its own resolved runtime
dependencies. Maven project dependencies do not become tracer dependencies.
The existing CLI and tracing subsystems retain compilation, guest, and output ownership.

## Package responsibilities

| Package | Responsibility |
| --- | --- |
| `cs1302.tracer.api` | Source bundles, binary dependency configuration, supported requests, detached outcomes, limits, presentation choices, discovery, and batch processing. |
| `cs1302.tracer` | Supported CLI launcher. |
| `cs1302.tracer.internal` | CLI commands, submitted source identity, source delimiters and naming, portable glob matching and file selection, preparation, compilation, and license notices. |
| `cs1302.tracer.internal.classpath` | Deferred binary dependency preparation, manifest closure, correlated dependency/archive-view ownership, copying, and bytecode type resolution. |
| `cs1302.tracer.internal.trace` | Guest launching/execution, snapshot assembly, reachable-heap inspection, captured values, source observations, type inference, input observation, and job output. |
| `cs1302.tracer.internal.execution` | Session lifecycle, budgets, cancellation, snapshot retention, job resolution/options, caller-specific trace completion, and internal result envelopes. |
| `cs1302.tracer.internal.batch` | NDJSON request/response models, bounded scheduling, and workers. |
| `cs1302.tracer.internal.guest` | Persistent harness and prepared-dependency loaders for persistent and dedicated guest JVMs. |
| `cs1302.tracer.internal.model` | Source, breakpoint, and primitive binary metadata; `modern` and `pytutor` subpackages hold wire models. |
| `cs1302.tracer.internal.serialize` | Trace rendering: root selection, format conversion, JSON policy, and detached outcomes. |

Supported types declare API Guardian `STABLE`, and public implementation types
(including nested types) declare `INTERNAL`. Existing types date their status to
4.0.0; new types and builders introduced in 4.1.0 date it to 4.1.0. API Guardian annotations
are the sole permitted external metadata in supported declarations. Exposure tests
reject other third-party/internal types, including in generics and annotations.
Public internal classes remain accessible on the classpath and through the automatic
module, but are outside the supported compatibility contract and public **Javadoc**.

Builders stay with their owning values: requests preserve caller settings, limits
reuse the existing presets and validation, and wire values preserve nullability and
ordering. They detach immediate collections without recursively copying payloads or
changing existing constructor ownership. Trace-job resolution still interprets raw
settings; serializers still assemble correlated step fields; trace rendering still
freezes coherent outcomes. `BatchTracer.Builder` records explicit resource settings,
while existing batch construction validates ranges and allocates independently owned
processors. See [Java integration](../reference/java-api.md#build-and-customize-values)
and [internal value construction](../guides/java-module-migration.md#building-internal-values).

## Source preparation and observations

`SourceBundle` validates transport structure without requiring explicitly named
source text to be valid Java. `SourceDelimiters` remains the authority for the
existing delimiter grammar, including collision detection. `SourceNames` shares
source-name inference with `CompilationHelper`: bundle inference can use a sole
non-public top-level type, while legacy undelimited input still requires exactly
one public top-level type. Inference does not select an entry point. Logical path
validation and immutable bundle construction belong to `SourceBundle`; compilation
continues to validate actual output destinations independently. See
[source bundle construction](../reference/java-api.md#bundle-source-files) for
framing, UTF-8, and file ownership contracts.

Bulk file additions keep matching, filesystem selection, and captured state with
separate owners. `SourceGlob` parses the portable root-relative grammar before any
traversal and matches paths using bounded states rather than host-specific glob
semantics or expanded combinations of brace alternatives. `FileSelection` owns the
resolved traversal root, regular-file selection, symbolic-link policy, encountered
relative paths, and lexical ordering. It detects cycles along active ancestry,
so separate aliases to one physical file remain separate candidates. Following
links may visit targets outside the root, and traversal errors abort selection
even when the failing path would not match. `SourceBundle.Builder` stages captures
through the existing naming, UTF-8, delimiter, and duplicate checks, then commits
the entire group only after success. Atomicity applies to builder state; selection
and reads do not provide a simultaneous filesystem snapshot. Source preparation's
dependency-discovery policy and compilation lifecycle remain independent of this
explicit file collection. Its named `sources` and `dependencies` operations share
one traversal implementation. Source matches pair portable logical names with
paths beneath the resolved traversal root for immediate reading. Dependency matches
project the same encountered relative paths onto the caller's original normalized
root, preserving root aliases for dependency identity and manifest references.
Native relative path components are retained when constructing filesystem paths.

`CompilationHelper.parseSources` returns one `ParsedSources` containing the parsed
submitted files and their correlated `SubmittedSources` description. The description
retains exact original input and per-file text, ordered logical and debug paths,
and entry selection without retaining ASTs or resources. `SourcePreparation`
retains it alongside compiled classes, parsed source evidence, and one
`PreparedClassPath` until tracing finishes. The prepared class path owns both
effective dependency locations and their host archive views. Closing source
preparation releases compiled output before closing the dependency owner, which
closes readers before removing owned copies. Preparation failures keep the original
failure primary and retain cleanup failures as secondary evidence.
`CompilationHelper` splits delimited bundles, identifies the entry point, validates
source destinations, and invokes javac with debug information. It parses every
submitted file before reporting a JavaParser failure; `SyntaxDiagnostics` then
has javac parse, without type resolution or output, every submitted file under its
reported name (the input path, delimiter path, or inferred public-type path). Javac's
syntax errors use the compilation-failure message. When javac's parser accepts the
files, each JavaParser problem is reported by location without `Problem.toString()`,
whose text includes JavaParser's stack trace. That case includes JavaParser validator
problems, such as an illegal modifier, that javac would reject only in a full compile,
which this check does not run. `SourceNames` uses the same problem form.
`CompilationHelper` returns a closeable compiled-program description; source evidence is reparsed with symbol
resolution under the selected discovery policy. Normal preparation resolves
dependencies before parsing source. CLI listing parses first and passes that
same correlated result to `prepareParsed`, preserving its source-error precedence.

Prepared rendering and CLI listing reuse the detached description without parsing
source identity again. Logical destinations remain distinct from package-relative
debug identities. Compiler destination checks run during preparation; duplicate
debug identities fail only when rendering requests `SubmittedSources.metadata()`.
Each failed projection creates a fresh exception, including on worker recovery.
Listing retains its exact logical/native lookup and first basename-suffix fallback
when the exact line set is empty. Raw-source rendering uses the same parser and
identity implementation without requiring compilation or a launchable main method.
See [submitted source identity](../guides/java-module-migration.md#submitted-source-identity)
for rendering order and internal call conventions.

`TraceClassPath` records ordered literal paths and explicit glob selections without
reading files. Each operation resolves them during preparation. `PreparedClassPath`
selects and sorts pattern groups, follows local manifest dependencies in search
order, and optionally captures their available transitive closure. Original locations
remain the base for manifest references and diagnostics; effective locations
identify borrowed inputs or owned copies. Duplicate normalized absolute paths keep
their first position; distinct physical aliases are not collapsed. JAR contents
and signatures remain intact, including when manifests use absolute local URLs.
`FileSelection.dependencies` supplies dependency glob matches during preparation;
`ClassPathFiles` owns directory copying and owned-tree deletion. Source capture
remains immediate, while dependency selection remains deferred until each job.

The prepared owner opens archive views only after selection, manifest expansion,
and optional copying finish, before parsing or compiling submitted sources.
Its internal `BinaryClassPath` implementation exposes JARs as runtime-version
ZipFS directory views, preventing javac from expanding their manifests again.
The internal compilation interface accepts the prepared owner instead of unrelated
guest-location and host-root lists, so callers cannot pair different selections.
Readers remain available through lazy type analysis and guest execution.
The compiler uses an empty processor
path and `-proc:none`; generated sources must be supplied explicitly. A job-local
`BinaryTypeSolver` reads those same selected class files through Javassist without
loading dependency classes into the host tracer. Compiled output takes application
precedence over dependencies. The output root remains separate from the effective
dependency list and owns only compilation artifacts.

Dependency-aware dedicated guests install `GuestSystemClassLoader` while retaining
native JVM main invocation. Persistent jobs create a new `GuestClassLoader` for
each request. Both use the prepared paths without re-expanding manifests, delegate
to platform classes first, and retain signature verification, package sealing,
multi-release selection, resources, and services. Defining/context-loader lookup
is supported; `getSystemClassLoader()` and `java.class.path` need not describe the
job identically in persistent and dedicated modes. Existing no-dependency launch
paths are retained. Libraries do not gain source-line breakpoints; dependency
objects and stack frames remain subject to existing capture rules.

Borrowed locations must stay available and unchanged. Copying captures files before
compilation, but is not an atomic snapshot of a concurrently changing filesystem.
Source-byte/file budgets do not bound binary dependencies or copied resource trees.
See [binary dependencies](../reference/java-api.md#binary-dependencies) for caller
configuration and ownership rules.

Discovery is caller-specific. Trusted ordinary CLI and batch tracing permit
neighbor discovery with compiled-source fallback; bounded CLI uses neighbor
discovery without that fallback. One-shot Java tracing permits submitted sources
with compiled-source resolution. Field-only inspection and supported breakpoint
discovery restrict evidence to submitted sources. These policies are not identical;
see the [internal guide](../guides/java-module-migration.md) for the four choices.

`SourceAnalysis` builds source indexes, final-variable observations, and lambda
implementation text. Capture requests observations for a declaring class binary
name, method name, erased binary argument type names, and source line. Method
matching and location-sensitive lambda selection remain with source analysis,
including the first-assignment fallback. Both frame-local method observations
and static-field lambda text are indexed by the declaring type's binary name
(and, for methods, erased binary parameter names), matching the identities JDI
reports; local, anonymous, and enum constant body types, and types nested inside
them, are not indexed so they cannot overwrite an enclosing type's method key.
Each static-field entry
keeps its declarator's source lines; a field whose name its type also assigns on
one of those lines, in code that may run in the static initializer, is not
indexed. Assignments in lambda bodies, methods, constructors, and other types'
bodies do not count.
Lambda rendering uses a call-local parser, so independent workers do not share
mutable parser state. `AstTypeResolver` keys its source-derived type,
method-variable, and allocation-site indexes by declaring binary name (skipping
local and anonymous types) and lazily
supplements them with immutable class-file descriptors and signatures supplied by
the prepared job's `BinaryTypeSolver`. That solver reuses its ordered bytecode
lookup and class pool without loading dependency classes into the host JVM.
Binary declaration caches and hierarchy composition retain exact binary identities;
canonical display names require evidence that they resolve to the same declaration.
This preserves legal `$` identifiers and distinguishes a nested class from a
different class whose package produces the same dotted spelling. Generic hierarchy
traversal composes superclass and interface arguments; heap inspection resolves
each instance field against its JDI declaring owner. These declaration caches belong
to the job, while snapshot-specific bindings remain with the type evidence described
below. Binary declarations do not add library source listings or source-line
breakpoints.

`BreakpointReader` uses ASM to read SourceFile and line-number attributes without
loading or executing guest classes. All compiled classes contribute to its index,
including unused nested classes and records. The build targets Java 21; the active
**JDK**, parser, and bytecode-reader support together constrain guest compatibility.
Dependency versions are selected in `pom.xml`.

## Capture and reified type metadata

`TraceDispatch` selects final-state, selected-breakpoint, or chronological capture
without rendering output. Its dedicated and persistent adapters retain distinct
launch, event-loop, cleanup, and reuse rules. Both event loops admit a submitted
class for capture and breakpoints, and recognize a `main` exit, only from the job's
class loader: the first submitted class prepared in the job pins it. Persistent
jobs keep that loader in their job context; each dedicated loop keeps a
`JobLoaderScope`. Exception reporting stays name-based on dedicated guests. Multithread capture uses dedicated
execution and `ThreadCapture`; it observes application threads and invokes no guest
methods during inspection.

When an event loop admits a submitted class, `StaticLambdaOrigins` gives each of
its fields with reconstructed static lambda or method-reference text (the latter
built by `MethodReferenceReconstruction` as pass-through SAM declarations) a
field-modification watchpoint, before the class's static initializer runs. The store from that initializer at
the field's declarator lines identifies the initializer's object, which the
request keeps as a property before it is disabled. The request is the job's: a
dedicated guest discards it with the VM, and a persistent guest deletes it with
the job's other requests, so no identity outlives its job. Capture installs the
static lambda text only while the field holds that object; any other value takes
the ordinary static path.

These watchpoints use the `SUSPEND_NONE` policy. JDWP queues a thread's store
event before that thread's next breakpoint, method-exit, or exception event, so
the loop records the object before it next captures the thread. JDI watchpoint
requests have no location filter that could limit events to the initializer's
store. Dedicated loops resume once per event set, which is a no-op for a
non-suspending set; the persistent job loop also resumes once per event set when
at least one event in the set suspends threads, so neither a non-suspending
watchpoint nor a co-delivered step event releases threads prematurely.

`FrameCallTracker` owns per-job frame invocation identities (`callId`, serialized
as `callId` in modern `callStack` and `threads[].callStack` frames and as
`frame_id` / `unique_hash` in Python Tutor `stack_to_render` frames). Each
thread's active frames are tracked by bottom-up raw JDI frame depth, receiving a
fresh monotonic non-negative ID on first emission and keeping that ID while the
frame stays on the stack. After each snapshot capture, the tracker arms a
one-shot `StepRequest(STEP_MIN, STEP_OUT)` per captured thread that holds
tracked IDs (disarming the event thread before capture so `GuestInvocation`
calls never see a pending step request on it) and pops unwound frames when that
step completes; deeper callees raise no step events. Each job starts with a
fresh tracker starting at `0`, and `clear()` deletes any remaining step requests
in job teardown.

The counter is shared across captured threads in the job. Captured IDs are
non-negative Java `int` values; the allocator keeps its next value in a `long`
and throws before issuing an ID above `Integer.MAX_VALUE`. Existing active IDs
remain readable at exhaustion. The normal tracing-failure path handles cleanup
and partial results. This exhaustion guard was added after 5.0.0. Capture assigns
identity independently of line/local metadata, and retention and serializers
preserve it across selected-breakpoint buckets. See the consumer
[invocation identity contract](../reference/output.md#frame-invocation-identity).

### Guest calls and their events

Every guest method that the tracer itself calls, such as trusted inspection's
collection, map, wrapper, enum-hash, and color accessors and output flushing,
goes through `GuestInvocation`. JDI returns from such a call only when the
invoking thread finishes the method, and the code it runs can raise events: it
can be the first code to load a submitted class, whose class-prepare request
suspends the guest, or it can hit a breakpoint, a method exit, an exception, or a
static lambda watchpoint. A call made with options `0` also lets every other
guest thread run. Each dedicated loop and the persistent job loop therefore
open a `GuestInvocation.Scope` with their class-prepare handling; both admit a
class through `JobClassRegistration`, which registers its breakpoints and static
lambda watchpoints once. The call runs on the event-loop thread while the scope's
helper thread drains the event queue:

- A set that the invoking thread raises is inspection-internal. A class-prepare
  event is admitted before the class's code can run, a static lambda watchpoint
  store is recorded, and no event produces a snapshot, input observation, or
  exception record; the set is then resumed.
- A class-prepare set that another thread raises is admitted and resumed the same
  way.
- Any other set that another thread raises is deferred. A suspending one is held:
  its thread is suspended once more and the set is resumed, so the call can run.
  Before the loop resumes the set that it captured, it settles the scope, which
  restores each held set's `SUSPEND_ALL` suspension. The loop's event source
  serves deferred sets before the queue, so the loop handles each one as if it
  had arrived right after the capture.
- A VM death or disconnect set is deferred unresumed in place of every earlier
  deferred set, so the job ends as it would if the guest died between events.

JDWP sends events and call replies from one agent thread in the order they
occur, and JDI queues an event before it delivers a later reply. When a call
returns, the helper handles every set already queued before the loop continues,
so the call's class admissions and watchpoint records are complete before the
capture continues. Capture reads statics after output flushing and before heap
inspection, so a static initializer run by a flush shows its text at that step,
and one run by heap inspection shows from the next step. Between calls the
helper only queues sets: resuming the guest would invalidate the stack frames
that the capture is reading.

A held thread can be one the call needs, such as a thread that owns a monitor
the call's code enters, and the helper cannot tell whether it is. While threads
are held, the helper treats each event the invoking thread raises, and each poll
(every `GuestInvocation.POLL_MILLIS`, 50 ms) that finds it
`THREAD_STATUS_RUNNING`, as progress; `ThreadReference.status()` needs no
suspension. JDWP reports a thread as running while it handles an event, and an
invoking thread handles the event that suspended it until the call raises an
event of its own, so a blocked call can read as running. For a platform thread
the helper therefore also reads `java.lang.Thread.holder.threadStatus`, the
JVMTI state bits that the JVM keeps current, and counts the thread as running
only while they include `JVMTI_THREAD_STATE_RUNNABLE`. A virtual thread has no
such field, so before its call raises an event, only the event and hold limits
can release threads that it holds. If the call shows no progress for
`GuestInvocation.STALL_LIMIT_MILLIS` (500 ms), because its thread is blocked,
waiting, or sleeping, the helper releases held threads whether or not the call
needs them. The stall counts from the first hold at the earliest: a call that
was already sleeping when another thread was held was not waiting for it. A call that spins until a held thread acts keeps progressing, so the
helper also releases them once the call has raised
`GuestInvocation.EVENT_LIMIT` (10,000) events of its own since the first hold,
or has run for `GuestInvocation.HOLD_LIMIT_MILLIS` (5 s) without raising one. On
release, a held class-prepare set is admitted, and every other held set, and any
other thread's suspending set for the rest of that call, is resumed without a
snapshot, input observation, or exception record. The event count depends only
on the code the call runs, so a call whose progress shows in its own events
keeps held threads equally long however slowly the guest runs; only a stall of a
call that did not need them, or a stretch of five seconds without the call's own
events, still drops events because of timing. The helper checks the limits after
each set it handles as well as at each poll, so a call whose own thread raises
events continuously cannot postpone the release past the event limit. Each loop also names the sets
it keeps: the exit of the job's outermost main call, where the loop captures the
final state, and, in `PersistentGuestSession`, the harness's job-completion
sentinel. `DebugTraceHelper.exitsMain` recognizes the outermost call by the
frames below it: none, when a dedicated guest's launcher calls `main` natively,
or only reflection frames above `GuestHarness`. A `main` call that the program
makes itself, such as a recursive one, can return while its thread holds a
monitor that the call needs, so its exit is held and released like any other.
A kept set is held like any other but never released or dropped, and does not
start the hold limit. A call running when `main` returns therefore keeps the
final state, and a reusable guest's harness cannot end the job, or judge the
thread making the call to linger, until the call finishes; if the harness
reaches its sentinel during a later call, the loop still ends the job there. The
scope takes its clock as a parameter, so unit tests move time explicitly. When
the call ends, the event-loop thread tells its `TraceSession`, which adds a
diagnostic to the job's result.

The wrapper accessors on an exact `java.lang` primitive wrapper (used as a
fallback when a wrapper's `value` field is not read directly), the final
`java.lang.Enum.hashCode`, and `getKey`/`getValue` declared directly by standard
JDK `Map.Entry` implementations (`HashMap$Node`, `TreeMap$Entry`,
`AbstractMap$SimpleEntry`, `AbstractMap$SimpleImmutableEntry`, `KeyValueHolder`,
and `ConcurrentHashMap$Node`) cannot run submitted code, load a class, or raise
a requested event; they run with `ObjectReference.INVOKE_SINGLE_THREADED` and
skip the helper's acknowledgement. Every other non-quiet call keeps the options
its caller chose and lets other threads run, so a call waiting on a monitor or
lock that another thread owns completes once that thread releases it.

Output flushing decides and flushes while every other thread stays suspended.
The capture's event has suspended every thread, and both flushes run with
`ObjectReference.INVOKE_SINGLE_THREADED`, so unless a flush stalls, no other
thread can take a lock between the checks and the end of both flushes. Capture
checks every other live thread of the guest, including JVM system threads such
as the finalizer, which runs a program's `finalize`, and a reusable guest's
harness, and skips both flushes when one of them is
suspended in a method of an `OutputStream` or `Writer` subclass, for example
inside `println` or a `printf` whose argument's `toString` takes steps, or owns
the monitor of such an object, as a thread in a `synchronized` block on
`System.out` does (`SnapshotCapture.usingStreams`). `ThreadReference.ownedMonitors`
reports virtual threads' monitors on Java 21 and 25, unlike
`ObjectReference.owningThread`, which reports no virtual owner from Java 23.
`GuestLauncher` launches every guest with JDI's `includevirtualthreads` option,
so the guest's thread list includes virtual threads. Each flush is also skipped
(`SnapshotCapture.flushable`) when another thread holds the JDK-internal lock
that Java 21 gives an exact `PrintStream`, of the stream or of a stream it
writes to through `FilterOutputStream.out`: `Throwable.printStackTrace` holds
that lock outside any stream method, for example while a submitted `getMessage`
takes steps. It is skipped as well when that chain of streams ends at a JDK
stream, one the boot loader defines, other than a `FileOutputStream` or a
subclass of it, such as the `java.lang.System$Out` that Java 25 gives the
standard streams. Skipped ends include a
`PipedOutputStream`, a `ByteArrayOutputStream`, and a channel's or socket's
stream. Such a flush adds nothing to the job's output, which the guest writes
to the files of its standard streams, and it can wait for another thread rather
than a lock: a pipe's writer waits until its reader makes room, and the reader
can be a thread suspended in `PipedInputStream.read`, which no check reports, or
the capturing thread itself, which no other thread can stand in for. The JDK's
streams take their other locks only inside their own methods, and the flush of
a chain of JDK streams that ends at a `FileOutputStream` waits only for the
locks of those streams, so these checks find every thread that can block it.

A program's own stream can wait for something the checks cannot see: a
`PrintStream` subclass installed as `System.out`, or a stream of the program's
own class at the end of its chain, can enter another monitor, take a
`java.util.concurrent` lock, wait for another thread, such as the reader of a
pipe that it writes to, or initialize a class that another thread is
initializing. Such a flush
would otherwise wait until the deadline, so `GuestInvocation` polls a
single-threaded call. Once the call has run for
`GuestInvocation.STALL_LIMIT_MILLIS` without raising an event of its own,
whatever its thread's status, the helper resumes every other thread once,
letting them run until the call returns as a call made with options `0` would,
and their events are held and released as during any other call. Time alone
decides because letting other threads run loses nothing that such a call keeps,
and because JDWP reports no blocking of an invoking virtual thread. When the call returns, those threads are suspended again
before the helper's acknowledgement, so the capture goes on with them suspended.
A thread that one of them starts meanwhile needs no such suspension: the
capture's event suspended the whole guest, so JDWP keeps a thread that starts
before the loop resumes the guest suspended from its start until then.
A flush that waits for a thread that, once running, raises an event before it
releases the lock still loses that thread's steps when held threads are
released; one that waits for something no thread does, even when all run, such
as a program's stream that writes to a pipe whose only reader is the capturing
thread, still waits until the deadline. Skipped output reaches a later step, and the job's
output is drained in full at the end.

Collection `toArray`, map `entrySet`, entry-set `toArray`, map entry `getKey`
and `getValue`, and `Color.getRGB` calls are quiet calls
(`GuestInvocation.invokeQuietly`). Each loop opens its scope with the job's
pausable events: a dedicated guest's breakpoint, method-exit, and exception
requests, or a reusable guest's job requests of those kinds, which exclude the
harness's sentinel breakpoints. When no live thread other than the caller can
raise them, a quiet call disables the enabled ones for the call, enables them
again afterwards, and adds `ObjectReference.INVOKE_SINGLE_THREADED` with the
same `STALL_LIMIT_MILLIS` stall-and-share fallback that output flushing uses
([#108](https://github.com/cs1302uga/cs1302-tracer/issues/108)). Map inspection
opens a quiet batch (`GuestInvocation.quiet`) so those thread checks and request
pauses run once across `entrySet`, `toArray`, and all entry calls rather than
per entry; if a job thread starts or a call stalls and shares during the batch,
subsequent calls in that batch revert to the caller's options. JVM system
threads, which are daemon threads in a top-level thread group or the JDK's
innocuous-thread group, do not count as job threads, and neither does a reusable
guest's harness thread, which runs no job code; any other thread, including a
virtual thread or its carrier and a program's non-daemon thread in the system
group, does. Keeping other threads suspended during isolated quiet calls avoids
two VM-wide `commonRef` table walks per call while letting a call that waits on
another thread recover via stall-and-share; JVM system threads such as finalizers
and `Cleaner` threads stay paused during those calls (unless the call stalls and
shares) and resume when the step continues. The pause loses only the call's own
events, which produce no step, and spares a submitted collection's or map's
iteration a helper round trip per step under chronological capture. While another
job thread is alive, every request stays enabled and the call keeps options `0`,
so that thread's steps during the call are captured afterward, at the cost of a
round trip for each event the call raises. While the requests are paused, the
scope watches thread starts, with a request that suspends only the starting
thread unless an enabled thread-start request already exists. When a thread that
can run job code starts during the call, the helper enables the paused requests
before it resumes that thread, so the thread's events are deferred and handled
after the capture like those of any other thread.

The helper runs handlers only while the loop waits inside a call or for the
helper's acknowledgement, under the scope's lock, so loop state is never used
by both threads at once. A deadline or cancellation destroys the guest, which
ends a pending call, and closing the scope joins the helper. Multithread capture
and field-only inspection make no guest calls.

`SnapshotCapture` constructs complete `ExecutionSnapshot` values from stacks, static
fields, and a reachable heap. Dedicated and persistent execution call the same capture
operation with suspended threads, source/input observations, and the job output owner.
Capture owns output synchronization, all-thread type prepasses, stack/static extraction,
static-field scope and presentation order, root type evidence, and the final session admission
call. One package-private
`HeapInspection` per snapshot owns JDI conversion, reference admission, FIFO traversal,
descendant discovery, and the heap map. All captured threads share it and the same
`ReifiedTypeMetadata`. Admitted identities remain known after dequeue, preserving
sharing and cycles. Source-observed lambda text is installed before traversal and
retains precedence. Successful inspection transfers its existing map to the snapshot;
a failed inspection publishes no partial snapshot. Thread-local `TraceSession`
access remains in place for budgets and completed-snapshot admission. Guest launch,
event handling, suspension, and cleanup remain with execution. `TraceValue` contains
captured host-owned values, without JDI inspection. Trusted inspection has specialized
collection, map, wrapper, and lambda
representations. Collection recognition follows interfaces, including inherited set
interfaces. Capture preserves the inspected wrapper identity and the element array's
order and references; a guest exception or null array uses the ordinary fallback
for that object. Serializers consume the existing collection value without a new
set-specific kind. Heap inspection disables no event request itself: its
`toArray`, `entrySet`, `getKey`, `getValue`, and `getRGB` calls are quiet guest
calls, which pause requests and run single-threaded only while no other job
thread could reach them (and recover via stall-and-share if blocked); map entry
arrays are read in chunks (`ARRAY_READ_CHUNK`), and primitive wrappers read
their `value` field directly before falling back to their getter. The guest-call helper handles the accessor's own events without
a snapshot or input observation, so accessor reads consume guest input without
updating the logical cursor, and later observed reads do not reliably
reconstruct them. See the
[input-observation boundary](../reference/output.md#input-and-output-observations).
`JavaTimeInspection` selects validated stored component fields for
recognized `java.time` value objects under trusted inspection, without guest calls.
Heap inspection retains field conversion, budget accounting, and descendant admission;
unknown layouts retain opaque platform-object fallback. Field-only inspection avoids
those guest method calls and uses raw fields for ordinary objects. Arrays, strings, and `java.awt.Color` retain
dedicated handling; field-only color inspection reads the stored color value
without invoking a guest method. Field-only inspection also keeps instances of
`java.lang.Class`, `java.lang.ClassLoader` and its subclasses, `java.lang.Module`,
and `java.lang.ModuleLayer` as fieldless entries named by their runtime type, the
shape trusted inspection gives JDK platform objects, so their fields cannot pull
the JDK module graph into a snapshot.

`ReifiedTypeMetadata` owns inferred object types and dependent frame bindings for
one snapshot. All captured threads share it. Callers submit fallback or refined
evidence instead of mutating a map or invalidating bindings. Frame bindings are
read-only. `InvocationTypeResolver` contributes source-based method substitutions.

Hidden binary lambda objects retain observed functional-interface views separately
from concrete runtime type evidence. Reference observations verify actual JDI
interface membership and a resolvable single abstract method. `HeapInspection`
finalizes these object headings after traversal, using the interface type with a
`λ` presentation marker only when the accumulated evidence supports it.
This keeps late field evidence effective without feeding display markers into
generic substitution or changing source-reconstructed lambda bodies.

Fallback evidence fills missing entries. Refinement preserves runtime-name,
generic, and concrete-over-wildcard precedence; conflicting concrete arguments
retain the earlier candidate. All captured threads finish their type prepasses
before stack rendering, followed by heap traversal. Refinement does not rewrite
already-rendered values. These descriptions are conservative evidence, not recovery
of erased runtime generic arguments; see [type labels](../reference/output.md#generic-method-variable-types).

## Per-job input and output

`InputObservation` owns standard-input identity, supported reader recognition,
nested-read suppression, and the logical consumed-input cursor for one job.
`InputTracker` maintains cursor progress, including UTF-16 offsets. When a job's
supplied standard input is empty, `InputObservation` registers no reader
`MethodExitRequest`s; when input is non-empty, it narrows `InputStream` and
`BufferedInputStream` exit requests with an instance filter on `System.in` once
that stream is initialized (immediately on reusable guests, and on first class
preparation on dedicated guests) and disables its requests once the supplied
input is exhausted, preventing unrelated JDK stream reads such as `tzdb.dat`
loading from raising debugger events. Guest execution owns event processing and
reader-request cleanup. Each job gets a fresh observation, including when its
guest is reused.

`JobOutput` owns stdout/stderr ranges and leading JVM-banner filtering. Persistent
execution starts after previously drained bytes; dedicated execution starts at zero.
Capture samples prefix lengths and byte cost together. Execution establishes guest
completion and requests draining before finishing output.

Finishing returns immutable output and is idempotent. Retained snapshots are detached
onto prefixes of that output before reusable drainers reset. `PersistentGuestSession`
returns finished output from job cleanup. `TraceSession` and `SnapshotRetention`
decide whether trailing output fits the budgets; guest termination and reuse stay
with the execution path.

## Budgets and snapshot retention

`TraceSession` owns cancellation, the tracing deadline, guest/process attachment,
output drainers, first stop reason, and access to retained snapshots. Its thread-local
binding bridges internal extraction helpers; it is not inherited by child threads.
The independent watchdog can stop a guest while JDI method invocation blocks.
When a dedicated guest's event loop ends, the session waits for the guest process
to exit so the result reports the guest's own exit status; the deadline bounds that
wait, or a fixed 30-second bound when there is no deadline.
Supported consumers configure `TraceLimits` through requests rather than manipulating
sessions. Limits and status semantics are documented in [bounded tracing](../BOUNDED_TRACING.md).

`SnapshotRetention` owns admitted history, retained-byte accounting, replacement,
duplicate handling, and final-output projection. A rejected snapshot leaves history
and accounting unchanged. A replacement must fit while the prior state remains
charged. Completed snapshots are committed atomically; interrupted captures are
not published with partial heap graphs.

The byte counter writes internal snapshot JSON into a counting sink rather than
allocating an intermediate string. Its special-floating-point support is internal
accounting, not consumer JSON. Retained-byte accounting does not measure all host
allocations or replace an external memory ceiling.

## Trace completion

`TraceCompletion` has named envelope, worker-success, and worker-recovery operations.
Envelope completion prefers supplied snapshots and otherwise uses raw retained
history when a guest was launched; available empty history can still be rendered.
A rendering `RuntimeException` replaces an earlier envelope failure and changes the
phase to `serialize`. Worker success selects chronological capture, finalized
multithread history, or targeted retained presentation and sets `serialize` before
rendering. Worker recovery requires available, nonempty raw retained history and
preserves the original failure and phase, suppressing a rendering failure onto it.

These operations preserve their callers' resource scopes. Envelope CLI finishes
output inside source preparation and renders after preparation closes; worker
success renders inside preparation. The worker's existing recovery path can retry
rendering after success rendering or preparation cleanup fails. Envelope and worker
adapters retain the detached submitted-source description before capture, so recovery
does not need live compilation resources or a second source parse. Adapters retain
their exception scopes, interrupt handling, guest-health decisions, and final
`TraceSession.result` call after cleanup. Session result construction owns status,
diagnostics, counters, and stop-reason precedence.

Completion delegates retained presentation and accounting to `SnapshotRetention`
through the session and format conversion to `TraceRendering`. Guest execution
continues to detach output before persistent drainers reset. Envelope recovery uses
raw history even for targeted jobs; worker completion uses targeted presentation
for nonchronological jobs. These differences follow the existing caller profiles.

## Rendering and consumer formats

`TraceRendering` is the caller-facing rendering module. It selects ordinary roots,
constructs opaque sequence payloads for execution results, freezes detached outcomes,
and encodes correlated batch responses. Callers do not choose format adapters or
JSON configuration. Ordinary modern output remains indented; Python Tutor ordinary
output and result envelopes honor the requested indentation. Legacy null policies
remain distinct between ordinary modern output and envelopes.

`PyTutorSerializer` emits tagged tuple arrays, reference tuples, and auxiliary type
metadata. `ModernTraceSerializer` emits explicit stack/heap records and reference
objects. Both consume completed snapshots and source metadata. Their per-job presentation
options can request primitive binary metadata. `PrimitiveBits` derives shared
`PrimitiveBinary` descriptors from typed snapshot values without guest calls or
retained snapshot mutation; each serializer owns metadata placement. The extension
is omitted by default and does not alter existing literal values or capture budgets.
Binary strings are allocated during rendering rather than snapshot retention. Non-finite numbers
use each format's documented valid-JSON representation.
See [encoding definitions and references](../reference/output.md#encoding-definitions-and-references)
for the descriptor formats' normative specifications and informative explanations.

Ordinary CLI rendering branches on capture shape; selected-breakpoint output can be
a mapping rather than a sequence root. Envelope and batch payloads use sequence
roots and may retain completed partial snapshots. `TraceRendering` serializes the
internal result into a dependency-free, detached `TraceOutcome`. Neither supported
outcomes nor their JSON require guest or compilation resources to remain alive.
See [JSON output](../reference/output.md) and [batch protocol](../reference/batch.md)
for the consumer contracts.
