# Changelog

Published software releases are listed newest first. Publication dates are UTC dates from
[GitHub release records](https://github.com/cs1302uga/cs1302-tracer/releases), verified
for historical entries through 4.1.0 on 2026-10-17; the 4.2.0 and 4.2.1 entries
were verified on 2026-10-18. Version bumps without a published release are included
in the next published range, not presented as separate releases.

This history was reconstructed from release records, tagged source/documentation
diffs, and Git commits. Most historical release bodies are empty. Compatibility
notes describe identified changes, including changes shipped under patch versions;
"no breaking changes identified" is not a historical binary-compatibility certification.
Java API compatibility has not been exhaustively checked with a binary API comparison
tool. Additive JSON fields and corrected labels/values are called out separately
from changes to structure. Consumers should tolerate unknown additive fields.

Every commit reachable in each consecutive release range is linked, including
merge and release-preparation commits; overlapping work may therefore have more
than one historical commit. The first release includes all available ancestors.
The historical audit through 4.1.0 found a non-shallow checkout, all 44 published
software-release tags matching origin, and no missing published software-release tag.
The 4.2.0 and 4.2.1 entries were reconciled separately against their actual tags
and release metadata.
Separate `docs-*` prereleases formerly published documentation artifacts and were
removed after the Maven-site cutover on 2026-11-08; their Git tags remain. They are
not software-version entries. There are no published records for the skipped
version numbers (for example 2.2.0, 2.12.1, and 3.2.0).

Maintain curated summaries here as changes land. Add final commit links after
committing; at release time reconcile the range, use the actual publication date,
and move Unreleased into a release entry. Do not infer publication from pom.xml.

## Unreleased

[Changes since v5.0.1](https://github.com/cs1302uga/cs1302-tracer/compare/v5.0.1...HEAD).

### Breaking changes

No breaking changes.

### Non-breaking changes

- Begin the 5.0.2-SNAPSHOT development iteration. Finalize the published 5.0.1
  changelog and pin its retained guide to the signed release commit and exact
  snapshot/navigation bytes. No Java API, CLI, JSON/batch protocol, tooling, or
  runtime requirement changes.

### Commits

- [`16bc900`](https://github.com/cs1302uga/cs1302-tracer/commit/16bc900cd04048b18016853df014a96f8107d586) Prepare the next development iteration, 5.0.2-SNAPSHOT.

## 5.0.1 — 2026-12-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v5.0.1) · [Compare v5.0.0...v5.0.1](https://github.com/cs1302uga/cs1302-tracer/compare/v5.0.0...v5.0.1)

Patch release documenting the v5 invocation-identity contract and preventing
allocation overflow from reusing positional IDs. See the
[frame-identity contract](https://cs1302uga.github.io/cs1302-tracer/docs/5.0.1/reference/output/#frame-invocation-identity)
for JavaScript adapter guidance, numeric range, retention, and per-job scope.

### Breaking changes

No breaking changes.

### Non-breaking changes

- Clarify the v5 frame-invocation identity contract for visualizers: stable
  identities across line/local changes, distinct recursive and repeated calls,
  valid zero IDs, per-job scope, breakpoint retention, and JavaScript-safe
  integer values. Add regression coverage in both formats and consecutive batch
  jobs. Guard allocation exhaustion after `Integer.MAX_VALUE` so capture fails
  through the existing `tracer_error` path instead of wrapping to positional
  IDs. Existing identities, supported Java APIs, CLI arguments, JSON/batch
  shapes, tooling, and runtime requirements are unchanged. The overflow guard
  is a correction to 5.0.0 introduced in 5.0.1.

- Begin the 5.0.1-SNAPSHOT development iteration. Finalize the published 5.0.0
  changelog and pin its retained guide to the signed release commit and exact
  snapshot/navigation bytes. No Java API, CLI, JSON/batch protocol, or runtime
  requirement changes.

- Prepare the 5.0.1 guide snapshot and identify the allocation-overflow guard
  as a 5.0.1 correction. Preserve the published 5.0.0 guide and its semantics.

### Commits

- [`3ade0a1`](https://github.com/cs1302uga/cs1302-tracer/commit/3ade0a16655d9c707833edccf7a5924ebec03c11) Prepare the signed 5.0.1 release.
- [`3eeb0af`](https://github.com/cs1302uga/cs1302-tracer/commit/3eeb0afea2fe2148ebe5292c843836ecbda6db3d) Prepare the 5.0.1 guide snapshot and release documentation.
- [`14df3af`](https://github.com/cs1302uga/cs1302-tracer/commit/14df3af9aed77e60d77b627d17892856560ee3ea) Stabilize the frame invocation identity contract, regression coverage, and allocation boundary.
- [`0252c24`](https://github.com/cs1302uga/cs1302-tracer/commit/0252c243fa1e68df61134d6cd0ed09e28c53fcac) Finalize the published 5.0.0 release records and guide provenance.
- [`2e54905`](https://github.com/cs1302uga/cs1302-tracer/commit/2e5490558baaebd35b9560dc322a5538ee2d0426) Prepare the next development iteration, 5.0.1-SNAPSHOT.

## 5.0.0 — 2026-12-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v5.0.0) · [Compare v4.4.0...v5.0.0](https://github.com/cs1302uga/cs1302-tracer/compare/v4.4.0...v5.0.0)

Major release with Java source-overload, CLI source-selection, and JSON/batch
stop-reason changes. Existing supported Java binary descriptors and runtime
minimums are retained. See the migration guidance below and the
[4.x to 5.0 guide](https://cs1302uga.github.io/cs1302-tracer/docs/5.0.0/BOUNDED_TRACING/#upgrading-from-4x-to-50).

### Breaking changes

- **Java source overload resolution:** the new
  `Tracer.trace(TraceRequest, List<String>)` overload can make a previously
  compiling call with an unconstrained generic second argument ambiguous with
  `Tracer.trace(TraceRequest, TraceClassPath)`. Supply a `TraceClassPath`-typed
  variable or an explicit type argument for the dependency expression. Use
  `Tracer.trace(request)` for no dependencies or program arguments. Bare null
  also becomes ambiguous, but null dependencies were already invalid. Existing
  method descriptors are retained for binary callers.

- **Structured class-path preparation errors (`class_path_error` / `classPathError`)**
  ([#88](https://github.com/cs1302uga/cs1302-tracer/issues/88)): class-path
  preparation failures across CLI `trace --result-envelope`, `batch-trace` /
  `BatchTracer`, and Java `Tracer.trace` now report
  `stopReason: "class_path_error"` (with `status: "failed"`, `phase: "compile"`,
  `complete: false`, and CLI exit status `1`) instead of `compile_error`, so
  callers can distinguish bad class-path entries from Java source compilation
  errors without matching exception names or message text.
  - **Additive envelope field:** the version 1 result envelope adds
    `"classPathError": { "entry", "path", "reason" }` when `stopReason` is
    `class_path_error` (and `null` on all other results), with stable reason
    codes `not_found`, `no_matches`, `not_a_directory`, `invalid_archive`,
    `not_a_file`, `link_failure`, `nonlocal_filesystem`, and `io_error`.
  - **Caller-typed entry diagnostics:** `ClassPathOptions.entryLabels()` passes
    the user's raw CLI entries into `PreparedClassPath`, so diagnostics and
    `classPathError.entry` report what the caller typed (for example `empty/*`
    instead of the internal `*.{jar,JAR}` rewrite), without leaking internal
    exception class names.
  - **Compatibility:** `TraceOutcome`'s 4.x `STABLE` Java record components and
    fail-fast behavior on missing explicit class-path entries are unchanged;
    callers that previously matched `stopReason == "compile_error"` for
    class-path failures will now observe `"class_path_error"`.

  **Migration from 4.x:** handle `class_path_error` separately from
  `compile_error`, or accept both when classifying preparation failures.
  Read `classPathError.reason` for the dependency failure category. The
  envelope remains schema version 1; that version does not imply unchanged
  stop-reason semantics across major software versions. This documented
  protocol change requires the 5.0.0 major release.

- **Explicit `--source-path` and default-package single-file discovery**
  ([#86](https://github.com/cs1302uga/cs1302-tracer/issues/86)): `trace` and
  `list-breakpoints` now accept repeatable `--source-path <dirs>` (platform-
  separated with `:` on Unix and `;` on Windows) to pass explicit source roots
  to compilation and type resolution, overriding automatic inference. This
  supports layouts where a file's `package` declaration does not match its
  folder hierarchy and multi-root layouts such as Maven (`src/main/java` plus
  `src/test/java`). Missing or non-directory `--source-path` entries fail
  preparation (exit status `1`, or a `compile_error` envelope with
  `--result-envelope`), and combining `--source-path` with `--inspection FIELDS`
  or `--multithread` is rejected as a usage error (exit status `2`). When
  `--source-path` is omitted and `--input` names a single undelimited Java file
  without a `package` declaration, compilation now uses that file's parent
  directory as its source root (matching `javac Driver.java`) while parsing
  only the extra `.java` files that `javac` actually compiled for AST evidence,
  avoiding both large-directory scans and collisions with unrelated `.java`
  files in the same folder. Combined with `-Xprefer:source`, edited sibling sources
  now override in-place `.class` files on `--class-path`. Default-package
  delimited bundles and stdin inputs keep having no inferred root. The
  optional `--source-path` CLI flag is additive, but implicit sibling discovery
  changes the documented 4.x CLI behavior for default-package file inputs.

- **Discovered sources win over newer class files on `--class-path`**
  ([#82](https://github.com/cs1302uga/cs1302-tracer/issues/82)): guest
  compilation now passes `-Xprefer:source` to `javac`. Previously `javac`'s
  default `-Xprefer:newer` picked freshly compiled `.class` files on
  `--class-path` (such as `bin/` right after `javac -d bin ...`) over matching
  `.java` files under the input's discovered source root, so those helper
  classes were loaded from the class path without source-line breakpoints and
  did not appear in traces until edited. Discovered sources under the source
  root now always compile and take precedence over class-path entries for the
  same type regardless of file timestamps. A command that previously selected
  a newer dependency binary can now execute the discovered source instead.

  **Migration from 4.x:** keep conflicting `.java` files outside inferred or
  explicitly selected source roots when the dependency binary must win.
  For a default-package program, omit `--input` and submit the source on
  stdin, or use a delimited source bundle, without `--source-path` to
  retain no inferred neighboring-source root. `--inspection FIELDS --result-envelope`
  also restricts trace discovery to submitted sources, but changes
  inspection behavior and is not an option for `list-breakpoints`.

- **Bounded source analysis and compiled-only neighbor parsing**
  ([#89](https://github.com/cs1302uga/cs1302-tracer/issues/89)): source
  preparation now parses only submitted sources plus the extra `.java` files
  that `javac` actually compiled across all neighboring-discovery modes
  (packaged roots, `--source-path`, and default-package single-file inputs),
  sharing one `CombinedTypeSolver` per job instead of constructing a separate
  `JavaParserTypeSolver` per file. Previously, a packaged entry inside a large
  source tree parsed and resolved every unused `.java` file under the source
  root with unshared per-file solvers, causing quadratic work and memory growth
  by package size and running past `--timeout-ms`. Source analysis loops
  (`SourceAnalysis`, `AstTypeResolver`, `InvocationTypeResolver`) now also check
  the active tracing deadline per compilation unit and declaration on both
  dedicated and reusable guests, running before dedicated guest launch so a
  deadline expiry during analysis stops promptly without spawning a guest and
  reports `stopReason: "source_analysis_timeout"` instead of `timeout` (status
  `stopped`, CLI exit status `3`) with a diagnostic naming the number of
  compilation units being analyzed. This splits the previous deadline-failure
  classification: callers matching only `timeout` no longer recognize source-
  analysis deadline stops. **Migration:** handle both `timeout` and
  `source_analysis_timeout` for tracing deadlines, or distinguish source
  analysis explicitly; status remains `stopped` and CLI exit status remains `3`.

### Non-breaking changes

- **Release preparation:** select `5.0.0-SNAPSHOT` and retain the 5.0.0
  documentation snapshot. The changed class-path failure code requires a major
  release independently of additive program arguments, the optional source-path
  flag and new trace metadata. Implicit discovery and source precedence also
  change behavior as described above. Existing supported Java declarations, CLI option
  spellings and runtime minimums are retained. See the breaking-change migration
  guidance above; the patch snapshot left after 4.4.0 did not determine the
  release number.

- **Test-suite maintenance:** remove empty-constructor reflection checks,
  generated record/enum assertions, a duplicate release-order test, and a
  callback-only smoke test. Consolidate primitive conversion cases into the
  JDI contract suite while retaining their typed values, cleanup-failure
  coverage, and JSON assertion negative controls. Document the removed patterns
  in agent guidance. No production code, Java API, CLI, JSON/batch protocol, or
  runtime requirement changes.

- **Internal snapshot-accounting cleanup**
  ([#141](https://github.com/cs1302uga/cs1302-tracer/issues/141)): remove the
  unreachable null check in `SnapshotRetention.OutputSliceTypeAdapter.write`
  (already wrapped in `.nullSafe()`) and replace its unused `read` body with an
  `UnsupportedOperationException` stub on the private write-only accounting
  `Gson`. Internal cleanup only; no Java API, CLI, JSON/batch protocol, or
  retained-byte accounting changes.

- **Test stability:** harden native-guest execution in
  `GuestDependencyIntegrationTest`
  ([#136](https://github.com/cs1302uga/cs1302-tracer/issues/136)). The helper
  now consumes the JDI `EventQueue` (resuming `VMStartEvent` only after
  `VM_INIT` instead of issuing an unguarded `vm.resume()`), raises the guest
  wait bound from 15 seconds to 30 seconds with a 10-second post-`VMDeath` exit
  grace window, drains stdout and stderr concurrently into a bounded
  session-independent buffer with EOF assertions, reports structured timeout
  diagnostics, and guards process reaping and `vm.dispose()` so live processes
  are terminated before JDI disposal and pipe closure. Tests only; no Java API,
  CLI, or output changes.

- **Reusable-guest source-analysis deadline ordering**
  ([#146](https://github.com/cs1302uga/cs1302-tracer/issues/146)):
  `PersistentGuestSession.runJobInternal` now runs `SourceAnalysis.from` inside
  the job `try` block before any JDI harness field mutations or event-request
  registrations (matching dedicated guests in `DebugTraceHelper`), checks for an
  already-stopped `TraceSession` before checking `isAlive()`, and translates a
  mid-dispatch `VMDisconnectedException` to `TraceSession.Stopped` when the
  active session has already stopped. `SourceAnalysis.from` also performs a
  trailing deadline check before returning so a watchdog expiry during the final
  compilation unit records the source-analysis diagnostic and stops with
  `source_analysis_timeout` instead of returning into JDI dispatch. Applies to
  reusable single-stack guests (`batch-trace`, `BatchTracer`, and single-stack
  `Tracer.trace`) in both `modern` and `pytutor` formats while preserving job
  cleanup and output counters. No Java API, CLI, or JSON schema changes.

- **Build quality gates, repository `.agents/`, and dependency upgrades**
  ([#134](https://github.com/cs1302uga/cs1302-tracer/issues/134)): remove strict
  100% minimum coverage thresholds across root Java (`pom.xml`), the Maven CLI
  launcher (`maven-plugin/pom.xml`), and Python support scripts
  (`scripts/pyproject.toml`), delete `.githooks/pre-commit-coverage`, and remove
  `-Ppre-commit-coverage` from CI and release preparation while preserving
  informational JaCoCo and `coverage.py` reporting and all non-coverage quality,
  Checkstyle, fixture, documentation, and release gates. Consolidate and track
  first-party `.agents/` conventions and the `check-pr` skill in Git, update
  contributor documentation to reflect behavioral testing, and upgrade stable
  dependencies and build tooling (Maven wrapper `3.10.2` while keeping the Maven
  launcher targeting Maven `3.10.0+` APIs, Gson `2.15.0`, Guava `33.8.0-jre`,
  JsonUnit `6.4.1`, Checkstyle `14.5.0`, JaCoCo `0.8.16`, Supa Maven Skin
  `0.2.1`, Surefire/Failsafe `3.6.1`, Enforcer `3.7.0`, License Maven Plugin
  `2.10.1`, and Python dev tooling `coverage 7.18.0`, `ruff 0.17.6`, `ty 1.3.0`,
  `uv 0.13.13`). Supported Java API, CLI, JSON/batch formats, and runtime
  behavior are unchanged.

- **Development version:** advance to `4.4.1-SNAPSHOT` after the 4.4.0 release.
  Runtime behavior and supported interfaces are unchanged.

- **Published guide provenance:** pin the 4.4.0 guide to its release commit and
  frozen snapshot digest, so documentation deployment rejects retargeting or
  changes to its retained prose. No Java API, CLI, or output changes.

- **Dedicated-guest exit status without a deadline**
  ([#73](https://github.com/cs1302uga/cs1302-tracer/issues/73)): with no tracing
  deadline, the tracer now waits up to thirty seconds, instead of 200 milliseconds,
  for a dedicated guest to exit after its trace ends. JVM shutdown can outlast the
  shorter wait (HotSpot waits at least 300 milliseconds for threads blocked in
  native code), and cleanup's forced termination then won the race. Results reported
  `stopReason: guest_exit` with `guestExitCode` 137 for a program that exited with
  status 0 or 7, or omitted the exit code so that a nonzero exit was reported as
  `completed`. This affected CLI `trace --result-envelope` without `--timeout-ms`,
  `--unlimited`, or `--timeout-ms 0` in both formats and with `--multithread`, and
  multithread `Tracer` jobs with a zero timeout (for example
  `TraceLimits.unlimited()`) and multithread batch jobs whose timeout is omitted or
  zero. Envelope `status`, `stopReason`, `complete`, `guestExitCode`, diagnostics,
  and the CLI exit status now reflect the guest's own exit. If a guest is still
  running after thirty seconds, the tracer terminates it: the result omits
  `guestExitCode`, adds a diagnostic that its exit status is unknown, and, without
  an earlier reason, reports `failed` / `guest_exit` with `complete: false` (CLI
  exit status 1) rather than success. Runs with a finite deadline and
  reusable single-stack guests are unchanged. JSON structure is unchanged; only these
  values are corrected, and an affected run can take longer to return.

- **JDK environment preflight timeout**
  ([#74](https://github.com/cs1302uga/cs1302-tracer/issues/74)): the CLI's version
  probes of the selected `java` and `javac` now have thirty seconds each instead of
  five. On a heavily loaded machine, a cold JVM start could exceed five seconds,
  so the CLI and Maven launcher failed with `JDK environment check failed: Timed out
  probing ... after 5000 ms` before doing any work; this failed a launcher
  integration test on CI. A tool that hangs now takes up to thirty seconds per probe
  to report the same error. The CLI's arguments, exit statuses, and output are
  otherwise unchanged; Java API callers do not run the preflight.

- **Process-start diagnostics**
  ([#84](https://github.com/cs1302uga/cs1302-tracer/issues/84)): when a guest JVM
  exits before the debugger attaches, the error now includes the guest's exit status
  (with hexadecimal for Windows status codes such as `0xC0000142`) and the first
  2,048 bytes of its stderr and stdout. Previously only JDI's `VM initialization
  failed for: ...` line was reported, so transient Windows CI failures could not be
  classified. This applies to CLI tracing, batch and `BatchTracer` reusable guests,
  `Tracer` calls, and multithread capture. The text appears in the existing CLI
  stderr diagnostic and in the `diagnostics` of envelope, batch, and `Tracer`
  results; JSON structure is unchanged, and diagnostic text is not a stable
  identifier.

- **JDK version probe cleanup**
  ([#84](https://github.com/cs1302uga/cs1302-tracer/issues/84)): the CLI's JDK
  version probes no longer fail when their temporary output file cannot be deleted
  after the probe finishes. On Windows this produced `JDK environment check failed:
  ... code-tracer-jdk-....txt: The process cannot access the file because it is
  being used by another process`. Deletion is retried briefly; a file that is still
  held is left for best-effort removal when the JVM exits. Probe limits and error
  messages are otherwise unchanged.

- **Probe cleanup no longer force-kills exited probes**
  ([#84](https://github.com/cs1302uga/cs1302-tracer/issues/84)): the CLI's JDK
  version probes now kill the probe and its descendants only while the probe is
  still running, that is, after a timeout, excessive output while it runs, or an
  interruption.
  Previously cleanup also force-killed the descendants of a probe that had already
  exited, successfully or not; on Windows these can include the console host that
  Windows starts for the probe. Whether that contributed to the Windows CI start
  failures with status `-1073741502` (`0xC0000142`) is not established. No
  in-process retry was added for that status: in every affected CI job, every
  later process start observed in the same job also failed, while rerunning the
  job on a fresh VM passed; how long the condition lasts is not known.
  The launcher integration test follows the same cleanup rule and, after such a
  failure on Windows, prints process counts and whether a trivial JVM start
  succeeds 1, 5, and 15 seconds later; the test still fails. Probe limits, error
  messages, exit statuses, and output are unchanged; Java API callers do not run
  the preflight.

- **Windows CI reruns crashed runners once**
  ([#84](https://github.com/cs1302uga/cs1302-tracer/issues/84)): a new Windows
  runner rerun workflow reruns a failed CI run's failed jobs once when every
  failure matches a Windows runner that can no longer start processes: both the
  `checkout` and `setup-java` post steps failed, at most one Windows test step
  failed, and the log contains exit status `-1073741502` (`0xC0000142`). It covers
  first attempts of pull requests from this repository and pushes to `main`, never
  tags or `release/**` branches, stops at 8 bot reruns in 7 days, and reports each
  decision in its step summary. After a successful rerun of a `main` push it
  dispatches the documentation deployment. The Windows matrix no longer fails fast,
  and the launcher verification step reports each failing exit status and, after
  this crash, whether a trivial process starts 1, 5, and 15 seconds later.
  `Regression gates` still requires every job to succeed in the latest attempt.
  CI only; no Java API, CLI, or output changes.

- **Launcher build downloads:** the Maven launcher build and the release workflow's
  launcher bundle step read artifacts the root build already resolved from the
  main local repository, read-only, instead of downloading them again from Maven
  Central ([#64](https://github.com/cs1302uga/cs1302-tracer/issues/64)). This
  reduces the HTTP 429 rate-limit failures seen in CI and documentation deployment.
  The launcher repository is still searched first and receives every write, so the
  freshly installed tracer and launcher take precedence. The launcher integration
  tests also get the two JUnit BOMs their graph imports from that repository.
  Build and CI only; no Java API, CLI, or output changes.

- **Checkstyle resource scope:** Checkstyle no longer fails the build on
  properties files Maven generates under `target/`. Both builds use the repository
  root as a resource directory to package `LICENSE`, so resource checks scanned
  every properties file beneath it. When a download failed, Maven wrote a resolver
  status file with long lines under `target/launcher-repository/.meta`, and the
  line-length rule failed the launcher build; this failed a Windows CI job for
  [#77](https://github.com/cs1302uga/cs1302-tracer/pull/77), and a later build
  without `clean` would fail the tracer build too. The tracer build now excludes
  `target/` along with `release.properties` and still checks its authored
  resources; the launcher build, which has no authored resources, checks only its
  Java sources. Build only; no Java API, CLI, or output changes.

- **Static lambda reconstruction**
  ([#59](https://github.com/cs1302uga/cs1302-tracer/issues/59)): static fields
  initialized with lambdas now show their source body when declared in enums,
  records, and annotation interfaces at any level, and in nested classes and
  interfaces. Previously only top-level classes and interfaces were matched. Source
  evidence is matched by the declaring type's binary name, so a top-level class no
  longer shows the lambda of a same-named nested class or a class in another
  package. The JSON structure is unchanged, but affected values change in both
  directions: newly matched fields change from a hidden-class heap object to the
  existing lambda representation (Python Tutor `JAVA_LAMBDA`, modern `sam`), and a
  field that showed another class's lambda text now shows its actual heap object.
  Regenerate cached traces to obtain the corrected values. In the internal
  `SourceAnalysis` class, `findClassDeclaration` is removed and
  `findStaticLambdaImplementation` accepts binary names only.

- **Static lambda identity**
  ([#67](https://github.com/cs1302uga/cs1302-tracer/issues/67)): a static field
  whose lambda initializer is reconstructed from source now shows that body only
  while it holds the object the initializer created. Previously the body was
  attached to whatever object the field held, so after `F = new Twice()` or
  `F = y -> y * 3`, later steps still showed `F` as its initializer's lambda.
  Because the text was attached to the object, other references to it, such as
  another static field or a local variable, showed the wrong body too: after
  `static { T = K; }`, both `K` and `T` showed `T`'s initializer. Now any other
  value is captured like an ordinary static: a named class instance keeps its
  class label, `null` stays `null`, and a different lambda is captured like any
  other lambda object. It shows a source body only when other source evidence
  supplies one, such as another static field's own initializer or a local
  variable's lambda assignment, and is otherwise labeled as an ordinary lambda heap
  object. Reassigning the original object restores the text. A local variable that
  keeps the initializer's object after the field is reassigned no longer shows its
  body. The tracer records the initializer's object with a field-modification
  watchpoint while the declaring class initializes; the record belongs to the job,
  so consecutive jobs on a reusable guest do not share it. A static field whose
  name its declaring type also assigns on one of its declarator's lines, in code
  that may run in the static initializer, is no longer reconstructed, because its
  initializer's store cannot be told apart. The watchpoints do not suspend guest
  threads. Under trusted inspection, a capture can run a static initializer inside
  a guest call, such as a collection's `toArray`, a map's `entrySet`, or an
  overridden `Color.getRGB` or `PrintStream.flush`. The store is still recorded,
  and the trace does not stall however many times the call stores to the field.
  A call that is the first to load the class no longer stalls either; see the
  guest-call entry for [#96](https://github.com/cs1302uga/cs1302-tracer/issues/96).
  As in the released version, capture flushes output before it reads static
  fields and makes its other guest calls after, so an initializer that a flush
  runs shows its body from the step being captured, and one that any other guest
  call runs leaves that step showing the field as it was before the call; later
  steps show the body while the field keeps that object.
  This applies to the CLI and to Java API and batch jobs on dedicated and reusable
  guests, in final-state, selected-breakpoint, chronological, and multithread
  capture, under both inspection policies, and to both formats (Python Tutor
  `JAVA_LAMBDA` and modern `sam`). The JSON structure is unchanged. Values change
  only for reassigned static lambda fields and for objects that such a field
  shared. Regenerate cached traces of such programs. Raw heap object IDs, which
  are not stable across runs, can also differ in traces with reconstructed static
  lambdas. Method-reference initializers are still not reconstructed. No supported
  Java API or CLI changes; in the internal `SourceAnalysis` class,
  `findStaticLambdaImplementation` returns no text for a field excluded by the
  same-line rule.

- **Guest calls during trusted capture**
  ([#96](https://github.com/cs1302uga/cs1302-tracer/issues/96)): trusted
  inspection and output flushing call guest methods while the tracer captures a
  step, such as a collection's `toArray`, a map's `entrySet` and its entries'
  accessors, a wrapper's value accessor, an enum's `hashCode`, and
  `PrintStream.flush`. The tracer previously took no debugger events during such a
  call, so the call, and the trace, stalled until the tracing deadline (`timeout`)
  whenever the call or another thread raised an event that pauses the guest. That
  happened when the call was the first code to load a class the job compiled, for
  example a submitted `Map` whose `entrySet` creates the first instance of its
  entry class; when it hit a breakpoint in submitted code, as a submitted `Map`'s
  accessors do under chronological capture; when submitted code it ran threw an
  exception, as a submitted `Map` whose `entrySet` throws does; and when another
  thread reached a selected breakpoint, a chronological step, an observed input
  read, or an uncaught exception while the call ran. Without a deadline
  (`--unlimited`, `--timeout-ms 0`, or the unlimited defaults of
  `trace --result-envelope` and batch requests), such traces never finished.
  The tracer now takes events during every guest call. The calling thread's
  events produce no steps; a class it loads is admitted, with its breakpoints and
  static lambda watchpoints, before the class's code runs, so the class's later
  steps are captured as if the program had loaded it. Another thread's event is
  handled right after the step whose capture made the call, as if the thread had
  reached it then. The call might need that paused thread, for example to enter a
  monitor the thread holds, and the tracer cannot tell whether it does. The thread
  stays paused while the calling thread keeps running or raising events of its
  own, however slowly the machine runs. Once the calling thread has been blocked,
  waiting, or sleeping for half a second since a thread was first paused (for a
  virtual calling thread, only after the call has raised an event of its own), or,
  while a thread is paused, the call
  has raised 10,000 events of its own or run for five seconds without raising
  one, as a call that spins until the paused thread acts does, the tracer lets
  the paused threads go on. Their events
  during the call, and other threads' events during the rest of the call, are then
  not captured: their steps are missing, input read in them is missing from later
  `stdinConsumed` and `stdinOffset` values, and the result's diagnostics say that
  events were released. Such a trace previously stopped with `timeout`. The event
  count does not depend on the machine's speed or load, but a call that waits half
  a second for a slow thread it does not need, or runs five seconds without
  events of its own, can still drop steps, so such traces can differ between
  runs. The exit
  of the program's outermost `main` call and a reusable guest's job-completion
  sentinel are never released: a call running when `main` returns keeps the final
  state, and a reusable guest ends the job only after the call. A `main` call that
  the program makes itself, such as a recursive one, is released like any other
  step. A guest exit during a call still ends the job as
  `guest_exit` with the snapshot being captured. A call still ends at the deadline
  when its code never returns on its own. Flushing `System.out` and `System.err`
  before a snapshot lets only the capturing thread run, so when the capture
  paused another thread that held the stream's lock, for example in the middle of
  a `println`, the flush previously waited for the lock until the deadline.
  Capture now skips both flushes while another thread is running a
  method of an output stream or writer or owns such an object's monitor, as in
  its own `synchronized` block on `System.out`, including a virtual thread, a
  JVM thread such as the finalizer running a program's `finalize`, and a
  thread printing to a stream that a program-installed `System.out` or
  `System.err` wraps, and skips the flush of a stream whose JDK-internal lock
  another thread holds, as a thread printing a stack trace does on Java 21, so
  that buffered output appears at a later step; the job's full output is still
  collected when it ends. Capture also no longer flushes a program-installed
  `System.out` or `System.err` whose output a JDK stream sends somewhere other
  than a file, such as a `PipedOutputStream` or a `ByteArrayOutputStream`: that
  output never reached the trace, and once the pipe's buffer filled, the flush
  waited for the pipe's reader, until the deadline when the reader was the thread
  being captured or reached a step during the flush. The buffered text now
  reaches the pipe or buffer when the program flushes or closes the stream. Flushes still let only the capturing thread run, so no
  other thread can take a lock between the check and the flush. A flush that
  waits for something the check cannot see, such as a monitor that a program's
  `PrintStream` subclass enters in `flush`, now lets the other threads run once it
  has taken half a second without reaching a debugger event of its own, and pauses them again
  when it returns, instead of waiting until the deadline; a thread that reaches an
  event before it releases that lock is let go as above, and its steps during the
  flush are missing. To see virtual threads, the tracer now launches every guest
  JVM with JDI's `includevirtualthreads` option.
  Wrapper value accessors and `Enum.hashCode` now run with only the capturing
  thread running; other threads previously ran during these calls too. In a
  multithreaded program, other threads therefore advance while a step is captured
  during its collection or map accessors but not during its wrapper or enum
  accessors or, unless a flush stalls, its output flush, and timing-dependent
  values and output can differ. Collection
  `toArray` inspection previously disabled breakpoint, method-exit, and exception
  requests while it ran. It now does so only while no other thread of the program
  is alive, counting a virtual thread and a non-daemon thread in the JVM's system
  thread group, and a thread that the call itself starts ends the pause before it
  runs, so its steps are captured after the call; a `finalize` method or `Cleaner`
  action run by the JVM's own threads during such a call is still not captured.
  Other threads run during the call, so in a multithreaded program their
  selected breakpoints, chronological steps, uncaught exceptions, and observed
  input reads during it were previously missing from the trace without a
  diagnostic; they are now captured after the call. While another thread is
  alive, each event that a program-defined collection's iteration raises during
  the call costs a debugger round trip, so chronological traces of such
  multithreaded programs take longer than before and can reach a deadline they
  previously met. Reads that
  trusted inspection's own calls make are still not observed. This applies to the
  CLI and to Java API and batch jobs on dedicated and reusable guests, in
  final-state, selected-breakpoint, and chronological capture, and to both
  formats. Field-only inspection and multithread capture make no guest calls and
  are unchanged. The JSON structure is unchanged. Traces that previously stopped
  with `timeout` for these reasons now complete or end as the program does, and
  the guide's
  [blocked-call explanation](docs/explanation/inspection-policies.md#a-blocked-call-ends-at-the-tracing-deadline)
  describes what still blocks. No Java API or CLI changes.

- **Reusable-guest initialization frames**
  ([#76](https://github.com/cs1302uga/cs1302-tracer/issues/76)): single-stack Java
  API and batch jobs no longer show the reusable guest harness's `Class.forName`
  frames beneath a main class's static initializer. Previously, every snapshot taken
  while a non-constant static initializer ran, chronologically or at a breakpoint on
  one of its lines, had one or two `java.lang.Class` frames below `<clinit>` that
  the CLI trace of the same program does not have. Under field-only inspection those
  frames exposed the job class loader, so even a program with
  `static int count = 0;` walked the JDK module graph and, with default limits,
  stopped at `element_limit` without a trace; with unlimited budgets such traces
  reached tens of megabytes. Call stacks during main-class initialization now match
  the dedicated guest's. Only JDK frames the harness uses to load and start the
  program are omitted; JDK frames that submitted code calls, including its own
  `Class.forName`, and those under the harness's uncaught-exception reporting, such
  as callers of an overridden `getMessage`, are unchanged. The JSON
  structure is unchanged; affected traces lose those frames, so regenerate cached
  traces of such programs. The CLI and multithread capture are unaffected. No Java
  API or CLI changes.

- **Dedicated guest class-loader scope**
  ([#60](https://github.com/cs1302uga/cs1302-tracer/issues/60)): when guest code
  defines a submitted class again in another class loader, dedicated guests (the
  CLI `trace` command in every mode, and multithread Java API and batch jobs) now
  ignore that copy, as persistent guests already did. Its static fields are no
  longer listed a second time under the same names, its lines get no breakpoints,
  and its `main` exit no longer adds a final state or step. The 4.4.0 output
  reference documented the duplicate names as known dedicated-guest behavior.
  Uncaught exceptions thrown in the copy are still reported with stop reason
  `guest_exception` on dedicated guests. The JSON structure is unchanged; only
  traces of such programs change. No Java API or CLI changes.

- **Opaque runtime objects under field-only inspection**
  ([#78](https://github.com/cs1302uga/cs1302-tracer/issues/78)): field-only
  inspection (`--inspection=FIELDS`, batch `"inspection": "FIELDS"`,
  `InspectionPolicy.FIELDS`, and multithread capture, which always uses it) now
  shows instances of `java.lang.Class`, `java.lang.ClassLoader` and any subclass of
  it, `java.lang.Module`, and `java.lang.ModuleLayer` as heap entries with their
  runtime type and no fields. That is the shape trusted inspection already gives
  JDK platform objects. Previously, capture walked their raw fields from the loader
  to its modules and layers and into the whole JDK module graph, so one reachable
  `Class<?>` local, or the `caller` and `loader` locals of a `Class.forName` frame
  that submitted code calls, added about 4,900 heap objects and several megabytes
  per trace. In local measurements on JDK 25, the two reproductions in the issue
  shrink under the CLI from 5.5 MB and 3.7 MB to a few kilobytes, with snapshots of
  at most four heap objects, matching trusted inspection. A class loader declared
  in submitted code also loses its fields under field-only inspection. These
  entries count one heap object and no elements toward tracing budgets, and
  references to them resolve in both formats. The JSON structure is unchanged;
  field-only traces that reach these objects change, so regenerate cached
  field-only traces of such programs. Trusted inspection is unchanged. No Java API
  or CLI changes.

- **Faster heap inspection:** heap inspection reads all of an object's captured
  fields in one debugger request and reads arrays in chunks of up to 4,096
  elements. It previously made one request per field and one per element. The
  difference matters most for field-only inspection (`--inspection=FIELDS` and
  multithread capture), which walks JDK objects' internal fields and buffers. In
  local measurements on JDK 21, a chronological trace of a program holding a
  `Scanner` took about 7.4 s of the 10-second default deadline under the CLI with
  `--inspection=FIELDS` and now takes about 0.8 s. Element and heap budgets are
  charged as before, and an array that exceeds the element budget still stops the
  trace before any of its elements are read. The captured values are the same, so
  a trace that ends the same way is unchanged; a trace that used to reach its
  deadline during heap inspection may now finish or stop later. No Java API, CLI,
  or output-format changes.

- **Main in a nested class**
  ([#87](https://github.com/cs1302uga/cs1302-tracer/issues/87)): a program whose
  only `main` is declared in a member type, such as `static class Inner` inside
  `Outer`, now traces. The guest is launched with the binary name `Outer$Inner`
  (or `pkg.Outer$Inner`), as `java` would launch it. Previously the tracer used the
  dotted name `Outer.Inner`, which fails before the first step. Dedicated guests
  (the CLI `trace` command and multithread batch and Java API jobs) stopped with
  `guest_exit` and `Could not find or load main class Outer.Inner`; reusable
  guests (single-thread `batch-trace`, `BatchTracer`, and `Tracer` jobs) stopped
  with `tracer_error` and a `ClassNotFoundException`. A `main` in a local or
  anonymous class, including an enum constant's body, now fails in the compile
  phase (`compile_error`) with a diagnostic saying that it must be declared in a
  top-level or member type; such a `main` could not be launched before either. A
  compact source file that is a delimited bundle's entry file, a form the guide
  already lists as unsupported, now also fails in the compile phase instead of at
  guest launch. The main class name does not appear in trace or envelope output, so
  the JSON structure is unchanged; only these programs' results change, from
  failures to completed traces or compile-phase failures. In the internal
  `CompilationHelper.CompilationResult`, `mainClass` now holds the binary name its
  documentation already promised. No CLI changes.

- **Batch slowdown after ID-heavy jobs**
  ([#104](https://github.com/cs1302uga/cs1302-tracer/issues/104)): a reusable
  batch guest no longer slows down job after job once a job has identified many
  objects to the debugger. The guest's debugger agent keeps an entry for each
  object ID it has sent, until the object is collected, and walks all of them
  whenever it pauses or resumes the guest, which happens many times per traced
  step. Nothing pruned those entries between jobs, so each job that identified many objects made every later job on
  that guest slower. Trusted inspection of a submitted collection whose iterator
  creates new element objects is such a job: each inspection identifies every
  element afresh. In local measurements on macOS with JDK 21, five such jobs on one
  guest took 32, 47, 62, 76, and 91 seconds, and a field-only job run after three of
  them took four times as long as the same job run before them; with this change
  the five jobs take 31 to 33 seconds each and the field-only job is unchanged
  (JDK 25 behaved the same). Single-stack batch workers (`batch-trace` and
  `BatchTracer`) now replace the reusable guest before the next job once its
  agent has issued 5,000 object IDs, a fixed internal limit with no setting. The
  replacement uses the existing recycling path, before the next job's tracing time
  starts, so it is not charged to that job's `elapsedMillis` or timeout; batch
  throughput pays one guest startup after each such job, and a cold guest can
  make that next job slightly slower. Small jobs count toward the limit too: one
  that reads input or builds a short list or stream adds a few hundred IDs at
  most, so in local measurements a guest that runs only such jobs is replaced
  about every 20 to 35 jobs, at about 5 to 14 ms per job when amortized. `--max-jobs-per-worker` is unchanged and
  remains the maximum number of jobs per guest; JDK-global state that earlier
  jobs left on the guest is now also reset after each replacement. CLI `trace`,
  multithread jobs, and one-shot `Tracer.trace` calls are unchanged. The JSON
  structure is unchanged. Two kinds of values change, and neither was ever stable
  across runs. Raw heap object IDs restart after a replacement, and on a reused
  guest the worker's check between jobs uses one ID. Identity hash codes, such as
  `Object.hashCode()`, default `toString()` text, and enum hash codes, can also
  change in standard output and traces: on JDK 25, where they repeat from run to
  run, every job after the first on a reused guest now prints different values,
  and a job that follows a replacement prints those of a first job. They already
  varied between runs on JDK 21 and between machines, and already depended on how
  many jobs had run earlier on the guest. No Java API, CLI, or protocol changes.
  Known limitations: within one long job, step transitions still pin and unpin
  the agent's table (per-call inspection walks and wrapper invocation overhead
  are reduced separately below,
  [#108](https://github.com/cs1302uga/cs1302-tracer/issues/108)); and the
  leftover work an earlier job leaves on a reused guest is handled separately
  below ([#107](https://github.com/cs1302uga/cs1302-tracer/issues/107)).

- **Faster within-job trusted inspection as the JDWP object table grows**
  ([#108](https://github.com/cs1302uga/cs1302-tracer/issues/108)): quiet
  trusted-inspection calls (`toArray`, `entrySet`, `getKey`, `getValue`, and
  `getRGB`) now run with `INVOKE_SINGLE_THREADED` when no other job thread is
  alive (recovering via `GuestInvocation`'s 500 ms stall-and-share fallback if
  blocked), avoiding two VM-wide `commonRef` object-table walks per call. Map
  inspection batches its request pause and thread check across `entrySet`,
  `toArray`, and all entry calls, reads entry arrays in chunks
  (`ARRAY_READ_CHUNK`), and fast-paths standard JDK `Map.Entry` `getKey`/
  `getValue` accessors as platform accessors. Primitive wrapper inspection
  reads the wrapper's `value` field directly before falling back to its guest
  getter. In local measurements on JDK 25, a 200-step `AbstractCollection<Integer>`
  job boxing 300 integers per step dropped from ~55.6 s to ~16.3 s (3.4×
  faster), a 50-step 100-entry `HashMap` job from ~14.9 s to ~3.6 s (4.1×
  faster), and a 60-step custom `AbstractMap` job from ~19.2 s to ~4.1 s (4.7×
  faster). Because JVM system threads stay paused during isolated quiet calls
  (matching output flushes), a job's own asynchronous finalizer or `Cleaner`
  action resumes when the step continues rather than interleaving inside an
  inspection call. No Java API, CLI, or JSON schema changes.

- **Earlier job's leftover work no longer prints into a later batch job**
  ([#107](https://github.com/cs1302uga/cs1302-tracer/issues/107)): a reusable
  batch guest is now replaced before the next job when the job it just ran left
  work that could still run code during a later job: a live thread that was not
  alive when the guest started, an object awaiting finalization, or a
  `finalize()` call still in progress. Before this change, a garbage collection
  or thread left on a reused guest could run an earlier job's finalizer or
  `Cleaner` action during a later job, and that action's output appeared in the
  later job's result. The job that left the work keeps its own result, and the
  replacement happens before the next job's tracing time starts, so it is not
  charged to that job's `elapsedMillis` or timeout. Programs that create a
  `Cleaner` with `Cleaner.create()`, start a virtual thread or a process, or
  leave an unfinalized object therefore cost one guest startup before the next
  job; on JDK 25, parallel streams and `CompletableFuture`'s default executor
  do too. When the tracer cannot read the guest it replaces it rather than
  reusing it unchecked. Two kinds of leftover work are not detected and can
  still print into a later job: cleanup actions for automatic-arena
  `MemorySegment`s and JMX notification listeners (and `sun.misc.Signal`
  handlers); use `--max-jobs-per-worker 1` for batches that may contain such
  programs. No Java API, CLI, or JSON changes.

- **Atomic `println` writes on reusable-guest standard streams:**
  `GuestHarness.createForwardingPrintStream` now returns a `ForwardingPrintStream`
  that overrides the typed `println(...)` overloads to write each value together
  with `System.lineSeparator()` in one underlying write, restoring standard
  `PrintStream`'s `writeln` behavior. Previously, the anonymous `PrintStream`
  subclass bypassed `PrintStream`'s `getClass() == PrintStream.class` fast path
  and fell back to separate `print(...)` and `newLine()` writes, each flushed to
  the guest stdout/stderr pipe; when a lingering background thread called
  `System.out.println(...)` concurrently with `GuestHarness.onJobCompleted()`,
  the VM-wide completion pause could freeze the thread between the text write
  and the newline write and leave the job's captured output ending in a torn
  line without its trailing newline (observed in
  `EarlierJobCleanupIsolationTest.uninterruptibleJobThreadEndsItsGuestBeforeALaterJob`).
  Applies to reusable single-stack guests (`batch-trace`, `BatchTracer`, and
  single-stack `Tracer` jobs); dedicated guests already used `PrintStream`
  directly. No Java API, CLI, or JSON schema changes.

- **Frame source observations and allocation-site keys**
  ([#66](https://github.com/cs1302uga/cs1302-tracer/issues/66)): `SourceAnalysis`
  now indexes frame-local method observations (`final` variable flags and local
  lambda assignments) under the declaring type's binary name and erased binary
  parameter names (recursively erasing chained type-variable bounds and
  formatting varargs as arrays), matching JDI's `ReferenceType.name()` and
  `Type.name()` lookups. `AstTypeResolver` likewise keys its source-derived
  type, method-variable, and allocation-site maps by declaring binary name.
  Both skip local types, anonymous classes, enum constant bodies, and types
  nested inside them, so an anonymous class method such as `Runnable.run()` no
  longer overwrites an enclosing type's same-named method key. Previously,
  dotted nested names (such as `p.Main.Inner`) and generic or type-variable
  parameter signatures (such as `java.util.List<java.lang.String>`) missed JDI
  lookups, causing locals in nested-class methods and in methods with generic,
  nested-type, varargs, or type-variable parameters to lose `final` flags,
  reconstructed local lambda bodies, and allocation-site reified types. Applies
  to CLI, Java API, and batch jobs on dedicated and reusable guests, single-stack
  and multithread capture, both inspection policies, and both formats. The JSON
  structure is unchanged; affected traces now recover the previously missing
  `final` flags, local lambda bodies, and constructor `this` reified types. No
  supported Java API or CLI changes; in the internal `SourceAnalysis` and
  `AstTypeResolver` classes, map lookups require binary declaring names (and
  erased binary parameter names for `SourceAnalysis.observations`).

- **Fork-safe CI Maven mirror**
  ([#130](https://github.com/cs1302uga/cs1302-tracer/issues/130)): `scripts/configure_maven.py`,
  `.github/actions/configure-maven/action.yml`, and the Maven-invoking CI
  workflows (`.github/workflows/build.yml` and
  `.github/workflows/docs-deploy.yml`) now route Maven Central and legacy JVNet
  artifact resolution through an authenticated pull-through mirror
  (`ops-maven-central`, `mirrorOf: central,jvnet-nexus-releases`) when
  `MAVEN_MIRROR_URL` (HTTPS), `MAVEN_MIRROR_USERNAME`, and
  `MAVEN_MIRROR_PASSWORD` are all set, using `${env.MAVEN_MIRROR_*}` server
  interpolation so plaintext credentials are never written to `settings.xml`.
  When any variable is empty or unset (fork pull requests and local contributor
  builds), `configure_maven.py` removes any stale `ops-maven-central` entries
  and falls back to `.mvn/jvnet-mirror.xml` against direct Maven Central. CI and
  tooling only; no Java API, CLI, or output changes.

- **Static method-reference reconstruction**
  ([#97](https://github.com/cs1302uga/cs1302-tracer/issues/97)): static fields
  initialized with method or constructor references (such as `Math::abs`,
  `Integer::compareTo`, `ArrayList::new`, `int[]::new`, `STR::length`, or
  `System.out::println`) are now reconstructed as pass-through SAM method
  declarations matching the format produced for static lambda initializers,
  including `--type-style simple` and `fqn` signature formatting and
  watchpoint-backed runtime identity tracking via `StaticLambdaOrigins`.
  Previously, static method-reference initializers fell back to ordinary heap
  objects with JVM-generated hidden lambda class labels. Bound-receiver
  references display the written receiver expression (with the output reference
  documenting Java's creation-time receiver evaluation semantics). Applies to
  CLI, Java API, and batch jobs on dedicated and reusable guests, single-stack
  and multithread capture, both inspection policies, and both formats. No Java
  API, CLI, or JSON schema changes.

- **Per-call frame identities (`callId`, `frame_id`, `unique_hash`)**
  ([#100](https://github.com/cs1302uga/cs1302-tracer/issues/100)): every captured
  stack frame now carries a monotonic non-negative invocation identity unique
  within the trace, assigned when the frame first appears and kept until that
  invocation leaves the stack.
  - **Modern JSON:** adds `"callId"` to every frame in `callStack` and
    `threads[].callStack` (additive field).
  - **Python Tutor JSON:** `frame_id` and `unique_hash` now use the frame's
    per-call `callId` instead of its stack index, matching Python Tutor's
    semantics so consecutive calls (`dbl(3) + dbl(3)`) and unwound recursive
    calls (`down(1) + down(2)`) no longer share one frame ID.
  - **Implementation & performance:** `FrameCallTracker` tracks active bottom-up
    JDI frame depths per thread and arms one-shot `StepRequest(STEP_MIN, STEP_OUT)`
    watches after each capture (avoiding `MethodEntryRequest` overhead on deeper
    callees; in local measurements on macOS arm64 running `FibHelper.fib(18)`
    twice between two breakpoints, `STEP_OUT` ran in 223 ms on JDK 25 / 807 ms
    on JDK 21 with 3 events vs ~19 s with 16,725 `MethodEntryEvent`s).
    `PersistentGuestSession` also now resumes the guest once per suspending
    event set rather than after each individual event in a multi-event set.
  - Applies to CLI, Java API, and batch jobs on dedicated and reusable guests,
    single-stack and multithread capture, and both formats. Committed regression
    fixtures were regenerated for the new `"callId"` field and updated per-call
    `frame_id`/`unique_hash` values; consumers comparing exact frame JSON should
    regenerate cached traces. No Java API or CLI changes.

- **Faster cold-guest I/O and time-zone loading**
  ([#75](https://github.com/cs1302uga/cs1302-tracer/issues/75)):
  `InputObservation` no longer registers reader `MethodExitRequest`s when a job's
  standard input is empty, narrows `java.io.InputStream` and
  `java.io.BufferedInputStream` exit requests to the guest's `System.in` instance
  once initialized (immediately on reusable guests and on first class preparation
  on dedicated guests), and disables its reader requests as soon as the supplied
  input is exhausted.
  Previously, every job installed unfiltered `BufferedInputStream` method-exit
  requests even with empty stdin, so cold-guest `ZoneId.of("America/New_York")`
  loading of `tzdb.dat` raised over 15,000 debugger `MethodExitEvent` round-trips
  and spent 5–7 seconds before user code continued (exceeding the 10-second
  default deadline on slower CI runners). In local measurements on macOS arm64,
  cold-guest `ZoneId.of("America/New_York")` dropped from ~5.6 s to ~0.3 s on
  JDK 25 and from ~6.8 s to ~0.3 s on JDK 21 (and ~0.65–0.70 s with non-empty
  stdin), and `JavaTimeIntegrationTest` dropped from 27.5 s to 3.9 s on JDK 25
  and from 19.2 s to 3.8 s on JDK 21 while restoring the default 10-second
  tracing deadline. Applies to CLI, Java API, and batch jobs on dedicated and
  reusable guests in both formats. No Java API, CLI, or JSON schema changes.

- **Program arguments to `main`**
  ([#91](https://github.com/cs1302uga/cs1302-tracer/issues/91)): callers can now
  pass ordered program arguments to the traced program's `main(String[] args)`
  across all entry points and guest modes:
  - **CLI `trace`:** accepts optional positional `<arg>...` arguments (place
    after `--` when any value starts with `-`, e.g.,
    `trace -i Greet.java -- -v "two words" ""`). `list-breakpoints` is unchanged.
  - **Batch NDJSON:** `BatchJobRequest` accepts an optional `args` JSON array of
    strings; omitted or `null` means no arguments. A `null` element fails the
    job in validation (`validation_error`, retaining `id`), and a non-string
    element (including JSON numbers or booleans) or non-array value fails
    parsing (`parse_error`) without coercing to strings.
  - **Java API:** adds `Tracer.trace(TraceRequest, List<String>)`,
    `Tracer.trace(TraceRequest, TraceClassPath, List<String>)`, and
    `Tracer.trace(TraceRequest, TraceClassPath, boolean, List<String>)`
    (keeping `TraceRequest`'s 4.x record components and constructors unchanged).
  - **Dedicated and reusable guests:** dedicated guests (CLI `trace` and
    multithread jobs) forward quoted arguments through JDI's `main` connector
    argument with Windows `CommandLineToArgvW` quoting on Windows; reusable
    guests (`batch-trace`, `BatchTracer`, and single-stack `Tracer.trace`) pass
    length-prefixed arguments via `GuestHarness.nextArgs` on every job (reset on
    every job so consecutive jobs never leak arguments) and ignore arguments
    when `main` takes no parameters.
  - **Additive JSON echo:** both formats (`modern` and `pytutor`) now include
    `"args": [...]` at the trace root next to `stdin`, and result envelopes also
    include `"args": [...]` next to `limits` (so `compile_error` envelopes with
    `"trace": null` still confirm the arguments). `--remove-main-args` continues
    to hide only the `args` local variable in the `main` frame.

- **Skipping `module-info.java` during class-path compilation**
  ([#103](https://github.com/cs1302uga/cs1302-tracer/issues/103)): because the
  tracer compiles and runs programs on the class path (never on a module path),
  any `module-info.java` discovered under a source root or submitted in a source
  bundle is now skipped during compilation rather than handed to `javac`.
  Previously, a project whose `module-info.java` required a module shipped in a
  `--class-path` / `TraceClassPath` JAR failed compilation with `module not
  found`, even though the program compiled and ran on the class path without
  `module-info.java`. Programs that require only JDK modules keep tracing as
  before. Envelope CLI runs (`--result-envelope`), `Tracer.trace`,
  `Tracer.discoverBreakpoints`, and `batch-trace` / `BatchTracer` jobs record a
  non-fatal note in `diagnostics` naming each skipped `module-info.java`. No
  Java API, CLI, or JSON schema changes.

- **Unreadable `--stdin-file`**
  ([#102](https://github.com/cs1302uga/cs1302-tracer/issues/102)): a CLI
  `trace --stdin-file` that is missing, names a directory, cannot be read, or is
  not valid UTF-8 (for example UTF-16 written by Windows PowerShell 5.1's `>`, or
  ISO-8859-1 text) no longer ends the run with a Java stack trace and empty stdout.
  With `--result-envelope` the tracer now reads the file inside the job and writes
  a failed envelope shaped like the one for a missing `--input` file:
  `stopReason: "compile_error"`, `phase: "source"`, and a diagnostic such as
  `cannot read --stdin-file missing.txt: no such file`. The reasons are
  `no such file`, `not a regular file`, `access denied`, and
  `not valid UTF-8 at byte offset N`, which locates the first invalid byte. Without
  an envelope, stderr receives that diagnostic as one line prefixed with
  `code-tracer: `, with no stack trace. The exit status stays `1` in both modes, and
  the old `Failed to read stdin file` text no longer appears. The file is now read
  after all argument validation, so a command that also has an invalid option
  combination, such as `--multithread` without `--format modern` or, without an
  envelope, `--inspection FIELDS`, reports exit status `2` before reading the file
  instead of failing on the read. A name that is not a valid path, such as
  `in?.txt` on Windows, now gets the same diagnostic form; before, an envelope
  named the Java exception and an ordinary run printed a stack trace. A UTF-8
  byte-order mark is still passed through to the program as U+FEFF, as
  `java Main < file` does; the CLI reference now documents it. No JSON fields or
  stop codes were added, and `--stdin`, source read from the tracer's stdin,
  batch requests (whose `stdin` field is already a string), and the Java API are
  unchanged.

- **Syntax errors in the entry file**
  ([#101](https://github.com/cs1302uga/cs1302-tracer/issues/101)): a syntax error
  in submitted source is now reported as javac reports it, like a syntax error in
  any other file. Previously JavaParser rejected the file before javac ran, and the
  diagnostic was `Parsing failed with the following errors: [...]` (or `Parsing
  failed for PATH with errors: [...]` for a bundle file): the first error only, a
  location without a file name, a list of every token JavaParser expected, and
  JavaParser's stack trace, about 31 lines for one error. Now javac parses every
  submitted file, and the diagnostic is `Compilation of provided Java source code
  failed with the following messages:` followed by every javac syntax error with
  its path, line, source line, and caret. An undelimited `--input` file is named by
  the path as given, a bundle file by its delimiter path, and other undelimited
  source (stdin, `Tracer`, batch `source`) by its public type's package-relative
  path, such as `app/Two.java`. When javac's parser accepts source that JavaParser
  rejects, the job still fails, now with `Source analysis rejects Java source that
  javac's parser accepts:` and one `path:line:column: error: message` line per
  JavaParser problem, without the expected-token list or stack trace. This covers
  syntax JavaParser does not support, such as a local enum declared inside a
  method, and rules JavaParser checks after parsing, such as a top-level `private`
  class, which javac rejects only when compiling; those keep JavaParser's message
  rather than javac's. `SourceBundle.Builder.addInferredSource` and
  `addInferredFile` report unparseable source in that form after `Cannot infer
  source path:`. `status`, `stopReason`, and `phase` are unchanged (`failed`,
  `compile_error`, `compile`), as are the CLI exit status and the JSON structure.
  Diagnostic text has never been a stable identifier, but callers that match
  `Parsing failed` or parse JavaParser's `(line N,col M)` form will see different
  text. Affects CLI `trace` (ordinary and `--result-envelope`, both formats) and
  `list-breakpoints`, `Tracer.trace`, `Tracer.discoverBreakpoints`, and
  `batch-trace` jobs with dedicated or reusable guests. In the internal API,
  `CompilationHelper.parseSources(String, Optional)` is new and
  `SourceNames.inferPath` takes the input's identifier.

- **Windows CI Maven cache:** the Windows packaging and launcher job restores the
  `setup-java` Maven cache like the other Maven jobs, so it downloads fewer
  dependencies from Maven Central. Its wrapper bootstrap still downloads and
  verifies the Maven distribution in a fresh directory on every run. CI only; no
  Java API, CLI, or output changes.

- **Test stability:** `JavaTimeIntegrationTest` no longer races the 10-second
  default tracing deadline. A cold guest can spend several seconds loading
  time-zone rules for `ZoneId.of`, which exceeded the deadline on a slow macOS CI
  runner. The test keeps every other default budget and uses a JUnit timeout as
  its hang guard. The underlying cold-guest cost is tracked in
  [#75](https://github.com/cs1302uga/cs1302-tracer/issues/75). Tests only; no Java
  API, CLI, or output changes.

- **Launcher test stability:** the launcher's process-cleanup tests no longer read
  a child's process ID before it is written. The child created the PID file and
  wrote the ID in two steps, so a test that waited only for the file to exist
  could read an empty string and fail with `NumberFormatException` on a loaded CI
  runner. The child now writes a partial file and atomically renames it. Tests
  only; no Java API, CLI, or output changes.

- **Runner contract and coverage documentation**
  ([#115](https://github.com/cs1302uga/cs1302-tracer/issues/115)): the runner
  contract and the trust-model explanation now say that the JDK's default
  launching connector selects the debugger transport: loopback TCP on Linux and
  shared memory (`dt_shmem`) on Windows. The contract's loopback rules apply to
  Linux, and it does not cover the Windows transport. The development guide now
  distinguishes the default build's JaCoCo check, which covers two packages, from
  the bundle-wide 100% line and branch gate in the `pre-commit-coverage` profile.
  That coverage description records the state at #117; #135 subsequently removed
  minimum coverage thresholds while retaining informational reports and the
  non-coverage gates. Documentation only; no Java API, CLI, or output changes.

### Commits

- [`a72a112`](https://github.com/cs1302uga/cs1302-tracer/commit/a72a11231d759beb9ed2f93813301721b9d0dc23) Prepare the signed 5.0.0 release.
- [`f939536`](https://github.com/cs1302uga/cs1302-tracer/commit/f939536e3562cd21343b821f2a1c8bd4d4853c76) Prepare 5.0.0 documentation and compatibility migration guidance (#152).
- [`91c34ec`](https://github.com/cs1302uga/cs1302-tracer/commit/91c34ec80d095da946129f03346d82558ea56e53) test: prune low-value tests while preserving regression coverage (#151).
- [`c1130d0`](https://github.com/cs1302uga/cs1302-tracer/commit/c1130d0d2e64ee45645b4f8343594879df40e930) docs: consolidate agent coverage guidance (#150).
- [`6eb4c8f`](https://github.com/cs1302uga/cs1302-tracer/commit/6eb4c8f3b42de3f43cb657e082988131830ba4e7) chore: remove unreachable OutputSliceTypeAdapter.read and null branch in SnapshotRetention (#149).
- [`66a7319`](https://github.com/cs1302uga/cs1302-tracer/commit/66a7319857ac7c0c548acbec50f2acd7a736e566) test: harden native-guest JDI lifecycle, capture, and timeout diagnostics in GuestDependencyIntegrationTest (#148).
- [`a3b5699`](https://github.com/cs1302uga/cs1302-tracer/commit/a3b5699db28bc2a6f75fe4272fc11fe6019e0137) test: tighten synchronization and assertions in GuestHarnessTest, TraceSessionLifecycleTest, and BatchTraceWorkerTest (#145).
- [`046bad8`](https://github.com/cs1302uga/cs1302-tracer/commit/046bad8dc7fe410b1a87405ccbf91694338afd64) test: remove unused Docusaurus-era fake npm and node stand-ins (#144).
- [`abed041`](https://github.com/cs1302uga/cs1302-tracer/commit/abed04188063bdf36e91523a5fed51a9485c9c9d) fix: run source analysis before JDI dispatch on reusable guests (#147).
- [`087ff44`](https://github.com/cs1302uga/cs1302-tracer/commit/087ff44ff5e3dd2d92d78d1cfc5e9a6671963a07) test: prune low-value coverage-padding Java tests (Batch 2b) (#143).
- [`5927f38`](https://github.com/cs1302uga/cs1302-tracer/commit/5927f3850cc347dc62497209e72487201e0a438c) test: prune low-value coverage-padding Python script tests (Batch 2a) (#139).
- [`a26845a`](https://github.com/cs1302uga/cs1302-tracer/commit/a26845ab90f24c2df8f014962a1dd969eeb004ec) chore: remove 100% coverage gates, consolidate .agents, upgrade deps, and update docs (#135).
- [`4b34565`](https://github.com/cs1302uga/cs1302-tracer/commit/4b34565f436c12a4124361cc8b9dbecfaaef9037) Keep reusable-guest PrintStream.println writes atomic (#133).
- [`90f6b8e`](https://github.com/cs1302uga/cs1302-tracer/commit/90f6b8ee8e349ce43bf04692113317d630727732) Report structured class_path_error stop reason and envelope details (#132).
- [`c5606e3`](https://github.com/cs1302uga/cs1302-tracer/commit/c5606e3baff62fa95689b3db5eb206c9bb780e34) Key frame source observations and AST maps by binary, erased names (#131).
- [`242c8b6`](https://github.com/cs1302uga/cs1302-tracer/commit/242c8b64d7d7aac676e7a3805527013fac424e7d) Configure fork-safe authenticated Maven CI mirror (#129).
- [`0c39b58`](https://github.com/cs1302uga/cs1302-tracer/commit/0c39b5885a5848e4a6212097c6bfa5281b574d05) Reconstruct static method-reference initializers as pass-through lambdas (#128).
- [`d340bd3`](https://github.com/cs1302uga/cs1302-tracer/commit/d340bd39a1741a09bb8db71f102daeae1499cda2) Add per-call frame identities (callId, frame_id, unique_hash) (#127).
- [`f7b8760`](https://github.com/cs1302uga/cs1302-tracer/commit/f7b8760953cda2df73e1541d6816c24d51b0e61f) Scope InputObservation MethodExitRequests to non-empty stdin and System.in (#126).
- [`2a38151`](https://github.com/cs1302uga/cs1302-tracer/commit/2a381510f4572b83ad212b3b538071f249963002) Forward program arguments to main across CLI, batch, and Java API (#125).
- [`a02247e`](https://github.com/cs1302uga/cs1302-tracer/commit/a02247e83d1b49dddcc1f9eb8f8b862423ddc4c5) Bound source analysis to compiled sources and tracing deadline (#124).
- [`91a5de5`](https://github.com/cs1302uga/cs1302-tracer/commit/91a5de574684f9f7b983eacb0281f972fd3bd6cf) Add --source-path option and default-package single-file source discovery (#123).
- [`83d131c`](https://github.com/cs1302uga/cs1302-tracer/commit/83d131c7300c66b59ea819a7e92bcf5c02c55096) Prefer discovered sources over newer class-path classes (#122).
- [`64cbc53`](https://github.com/cs1302uga/cs1302-tracer/commit/64cbc53861f08d31ca9ce9f785c6d72d205f67aa) Skip module-info.java during class-path compilation and report a diagnostic.
- [`22f949e`](https://github.com/cs1302uga/cs1302-tracer/commit/22f949ec393af903f9c81522bf791c5e6d8b844a) Run isolated quiet trusted-inspection calls single-threaded.
- [`1e85aad`](https://github.com/cs1302uga/cs1302-tracer/commit/1e85aad8ca7653c1f8c8c42d26784cecf883fd75) Replace reusable batch guests that retain leftover cleanup work.
- [`28718df`](https://github.com/cs1302uga/cs1302-tracer/commit/28718dfecc183587542381c0bfd44c4f56c8205c) Link #114 and #117 in the Unreleased changelog.
- [`5f88766`](https://github.com/cs1302uga/cs1302-tracer/commit/5f88766dba4f6c37db71b720dc7f9516b522496f) Correct Windows JDI transport and JaCoCo scope in docs.
- [`a52ee02`](https://github.com/cs1302uga/cs1302-tracer/commit/a52ee02323212e46c14f4691a9181edbc8701cc5) Let the Windows rerun workflow read job logs.
- [`5350520`](https://github.com/cs1302uga/cs1302-tracer/commit/5350520e711602b942f456793529be2dbdff0272) Rerun Windows CI jobs once after a runner start crash.
- [`6cfed0b`](https://github.com/cs1302uga/cs1302-tracer/commit/6cfed0b280320bc4793f297872d5e3af66506b1a) Link #110 and #111 in the Unreleased changelog.
- [`8d30c7f`](https://github.com/cs1302uga/cs1302-tracer/commit/8d30c7f085c28de0b85171f47479c3943acd6c0c) Report entry-file syntax errors as javac reports them.
- [`b2e16d6`](https://github.com/cs1302uga/cs1302-tracer/commit/b2e16d6dbc1580fd31071b8b1850c0dec3c0b151) Report an unreadable `--stdin-file` without a stack trace.
- [`c222d73`](https://github.com/cs1302uga/cs1302-tracer/commit/c222d73f1226e7aac3f0cc54477fe79ea8294405) Replace a reused batch guest once its debugger has issued 5,000 object IDs.
- [`be36a6a`](https://github.com/cs1302uga/cs1302-tracer/commit/be36a6aa4aa383c1dbe5cefc6eb9bd5ac71ffcf2) Link #99 and #105 in the Unreleased changelog.
- [`c011622`](https://github.com/cs1302uga/cs1302-tracer/commit/c0116220c0316d17a9e09008db30e6528a2af6fd) Take other threads' events during tracer guest calls so trusted inspection no longer blocks.
- [`b3eecc7`](https://github.com/cs1302uga/cs1302-tracer/commit/b3eecc725a9d5d7f3179b8fdc1775f39ca054d3c) Link #94, #95 and #98 in the Unreleased changelog.
- [`64a4d94`](https://github.com/cs1302uga/cs1302-tracer/commit/64a4d94f1a202b107e78e3e1da587fd6fa625181) Show static lambda text only on the initializer's object.
- [`c8670a9`](https://github.com/cs1302uga/cs1302-tracer/commit/c8670a9e61624c7cf5b9f65812899455be3a59c7) Wait for dedicated guests to exit when no deadline is set.
- [`09849d8`](https://github.com/cs1302uga/cs1302-tracer/commit/09849d84ef9217f309ea3dff3ee6554dd9be5df5) Link #92 and #93 in the Unreleased changelog.
- [`30a1523`](https://github.com/cs1302uga/cs1302-tracer/commit/30a1523142643ce57af17992e1e75425559b30f0) Launch a nested main by its binary name.
- [`74d6fcd`](https://github.com/cs1302uga/cs1302-tracer/commit/74d6fcd1c9bbdd369941573f20c7b618449df2d0) Publish launcher test PIDs atomically.
- [`166f164`](https://github.com/cs1302uga/cs1302-tracer/commit/166f1640fad7ab26d93eafbe733a39a361aeb3bf) Keep runtime class objects opaque under field-only inspection.
- [`c1f0644`](https://github.com/cs1302uga/cs1302-tracer/commit/c1f064491148d52c9999893ba03d360bc63c8b94) Report guest start failures and tolerate held probe files.
- [`bdc9258`](https://github.com/cs1302uga/cs1302-tracer/commit/bdc92585e4bed59b34dbb311fdf9113f406d7021) Link the merged commits in the Unreleased changelog.
- [`089c5bf`](https://github.com/cs1302uga/cs1302-tracer/commit/089c5bfd849e0fa063533ab0c752623ee6d5a6b2) Allow thirty seconds for each JDK environment probe.
- [`71b976c`](https://github.com/cs1302uga/cs1302-tracer/commit/71b976cf08cff13cf959b4981e317faa1f117045) Hide the reusable guest harness's startup frames.
- [`e87e2e2`](https://github.com/cs1302uga/cs1302-tracer/commit/e87e2e28c401241efab0d61bec069325119b3de5) Batch JDWP reads during heap inspection.
- [`4db33ea`](https://github.com/cs1302uga/cs1302-tracer/commit/4db33ea052fcbeace442ab7eda8ffbc5cafff937) Stop JavaTimeIntegrationTest from racing the default deadline.
- [`4b3dc3f`](https://github.com/cs1302uga/cs1302-tracer/commit/4b3dc3fe04202460b0af320ef63af195cb963b52) Keep generated files out of Checkstyle resource checks.
- [`0464806`](https://github.com/cs1302uga/cs1302-tracer/commit/04648062660f11cee1ca02b10b88e2bd18672ed5) Cache Maven dependencies in the Windows CI job.
- [`73bf7bd`](https://github.com/cs1302uga/cs1302-tracer/commit/73bf7bd7980557e3e6b7385edbb1aa25c386066e) Scope dedicated-guest capture to the job's class loader.
- [`5b3d565`](https://github.com/cs1302uga/cs1302-tracer/commit/5b3d565b088424eba4b1686683309367bf832a94) Reconstruct static lambdas declared in member types.
- [`5838ed3`](https://github.com/cs1302uga/cs1302-tracer/commit/5838ed3d2ae820e4055566111374ed85c1cc459b) Reuse resolved artifacts in the launcher build instead of re-downloading.
- [`3e8c1aa`](https://github.com/cs1302uga/cs1302-tracer/commit/3e8c1aa604159db48d557c52c70e6d949d944fc2) Finalize the 4.4.0 changelog and pin its published guide.
- [`1f4078f`](https://github.com/cs1302uga/cs1302-tracer/commit/1f4078fe219ae53ff41d4394a812bb68bf031114) Prepare the next development iteration, 4.4.1-SNAPSHOT.

## 4.4.0 — 2026-12-05

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.4.0) · [Compare v4.3.1...v4.4.0](https://github.com/cs1302uga/cs1302-tracer/compare/v4.3.1...v4.4.0)

Minor release. The only breaking entry affects contributor
documentation tooling. The supported Java API, CLI arguments, JSON/batch protocols,
and runtime requirements remain compatible, and the Maven CLI launcher is new
compatible functionality.

### Breaking changes

- **Documentation tooling:** replace the Docusaurus/npm site with Maven Site Plugin
  3.22.0 and Supa Maven Skin 0.2.0. Build with `./mvnw -B -ntp -Pdocsite verify`
  and preview with `scripts/serve_docs.py`. The internal `--guides all|active`,
  frontend-only flags, `docs_timing.py npm-ci`, and archive-only publishing commands have been removed;
  retained guides now build locally. Software Java API, tracer CLI and JSON/batch
  protocols are unchanged.

### Non-breaking changes

- **Maven CLI launch:** add `io.github.cs1302uga:cs1302-tracer-maven-plugin:VERSION:run`
  for running CLI commands without creating a POM. Maven resolves the matching
  tracer and launches it in a child JVM. Requires Maven 3.10.0 and a full JDK 21
  or later. Existing Java API, CLI arguments, and JSON/batch formats are unchanged.
  New releases publish both signed artifact families in a frozen Central bundle;
  older releases retain their original library-only publication contract.
  Interrupted launcher cleanup waits for the CLI child to exit before returning,
  so the child no longer holds redirected output files. On Windows, another
  process such as a malware scanner can still hold a new file briefly.
  [Implementation commit](https://github.com/cs1302uga/cs1302-tracer/commit/ed3cce927d7be5352b7580a51cc292a743eaa1e2).

- **Static field order:** captured static fields now follow a
  [documented order](docs/reference/output.md#static-field-order) instead of JDI
  hash order: classes by binary name, compared by UTF-16 code units, then each
  class's static fields in class-file order.
  Modern `statics` and Python Tutor `ordered_globals`, `globals`, and
  `globals_attrs` no longer change with runtime type IDs, for example between
  consecutive jobs on a reused batch guest
  ([#54](https://github.com/cs1302uga/cs1302-tracer/issues/54)). Which classes have
  been prepared at a step still follows program execution. This ordering change
  alone leaves field names, values, metadata, capture scope, and JSON structure
  unchanged; see **Static field scope** for the scope change. Guest collection
  order is not affected. No Java API or CLI changes.
  [Implementation commit](https://github.com/cs1302uga/cs1302-tracer/commit/bcbaa62456319a496f2fc1b8702751e011fcd8c8).

- **Static field scope:** each captured static field is now listed once, under the
  submitted class that declares it, so names are unique within a step
  ([#55](https://github.com/cs1302uga/cs1302-tracer/issues/55)). Subclasses no
  longer repeat their supertypes' static fields: `Visa.FEE_PERCENTAGE` and
  `PayPal.FEE_PERCENTAGE` are replaced by the one `PaymentProcessor.FEE_PERCENTAGE`.
  A hiding field and the field it hides are separate entries, such as `Base.X` and
  `Child.X`. Single-stack capture no longer lists static fields declared by JDK or
  binary-dependency (`--class-path`) supertypes and interfaces, matching multithread
  capture; this removes JDK-version-dependent entries such as
  `MyEx.serialVersionUID` and the heap objects reachable only through them. Python
  Tutor `globals` and `globals_attrs` no longer lose a hiding field's value. A hidden
  static lambda that the tracer reconstructs from source now shows its own body
  rather than the hiding field's. Chronological traces can omit a main-exit step that
  differed from the last line step only in removed entries, and tracing budgets
  spend no more than before. The name format, the order of the remaining entries,
  and JSON structure are unchanged; no Java API or CLI changes. Migration: look up
  an inherited static field under the class that declares it, for example
  `PaymentProcessor.FEE_PERCENTAGE` rather than `Visa.FEE_PERCENTAGE`; statics
  declared by JDK or class-path supertypes are no longer available. Regenerate
  stored traces that depend on the removed entries.
  [Implementation commit](https://github.com/cs1302uga/cs1302-tracer/commit/aee67281e48357d39e7b3bb57df828b325783a41).

- **Test stability:** the primitive-binary snapshot-limit test no longer races a
  10-second tracing deadline on slow CI runners, and the launcher interruption test
  retries removing redirected output files that another Windows process can briefly
  hold. It still requires the CLI child to have exited. Tests only; no Java API,
  CLI, or output changes.
  [Implementation commit](https://github.com/cs1302uga/cs1302-tracer/commit/4b7bebeb4ca5c42a061db8774f7328a5aef7bf25).

- **Documentation navigation:** remove consumer channel-navigation and version-picker
  overrides so Supa supplies palette-aware, responsive, keyboard-accessible styles.
  No Java API, CLI, or output changes.

- **Documentation skin:** use Supa's latest published 0.2.1 snapshot, pinned to
  `0.2.1-20261108.125920-2` for reproducible builds. Resolve it through Sonatype
  Central's snapshot repository and report the descriptor's coordinates in the
  deployment manifest.

- **Documentation channels:** introduce `docs/latest/`, `docs/dev/` and
  `docs/VERSION/`, with a root landing page, version-specific navigation/API links,
  frozen source provenance and stale deployment rejection. Preserve old deep links,
  heading fragments and downloadable JSON assets. Retire guide archive downloads
  and frontend build dependencies while retaining release/Javadoc verification.

- **Publication cleanup:** remove the three obsolete Documentation archives release
  entries and their 27 assets after verifying the live Maven site. Preserve all
  software releases, release assets, and documentation tags; retain private backups.

- **Published guide retention:** pin the verified 4.2.1 guide archive so its
  existing routes remain available when 4.3.1 and 4.3.0 are the active guides.

- **Development version:** advance to `4.3.2-SNAPSHOT` after the 4.3.1 release.
  Runtime behavior and supported interfaces are unchanged.

- **Release validation:** exclude the Maven Release Plugin's generated
  `release.properties` from the Maven launcher build's resource style checks, as
  the tracer build already does. The launcher treats the repository root as a
  resource directory for `LICENSE`, so release preparation failed its Checkstyle
  check on that state file. Authored sources and resources remain checked. Build
  only; no Java API, CLI, or output changes.

- **Release preparation:** set the development version to `4.4.0-SNAPSHOT` and add
  the pending 4.4.0 documentation snapshot. The installation guide now names 4.4.0
  as the first release with the Maven launcher, and the Java integration tutorial's
  example checkout version is `4.4.0-SNAPSHOT`. Runtime behavior and supported
  interfaces are unchanged.

### Commits

- [`0b6eb89`](https://github.com/cs1302uga/cs1302-tracer/commit/0b6eb896b05ab32151a912013d4a9a845241aac7) Prepare the signed 4.4.0 release.
- [`5b427e3`](https://github.com/cs1302uga/cs1302-tracer/commit/5b427e3d0a2cd90605ced61dc2a9f432cc78cdd8) Exclude release state from launcher resource style checks.
- [`19f4f2d`](https://github.com/cs1302uga/cs1302-tracer/commit/19f4f2d3b2b5f313e0a28736025ee7e9043dbf1f) Prepare documentation and version for the 4.4.0 release.
- [`181a396`](https://github.com/cs1302uga/cs1302-tracer/commit/181a3967bcdff3a6b980a5ff9c07097ab17dbf81) Link the static field scope commit in the changelog.
- [`aee6728`](https://github.com/cs1302uga/cs1302-tracer/commit/aee67281e48357d39e7b3bb57df828b325783a41) Capture each static field once under its declaring class.
- [`4b7bebe`](https://github.com/cs1302uga/cs1302-tracer/commit/4b7bebeb4ca5c42a061db8774f7328a5aef7bf25) Stabilize CI-sensitive primitive-bits and launcher tests.
- [`bcbaa62`](https://github.com/cs1302uga/cs1302-tracer/commit/bcbaa62456319a496f2fc1b8702751e011fcd8c8) Order captured static fields deterministically.
- [`8e7867f`](https://github.com/cs1302uga/cs1302-tracer/commit/8e7867fcab9f1ce60a564c38dcc40dde9fd3e3f7) Wait for an interrupted Maven launcher child to exit.
- [`02554b9`](https://github.com/cs1302uga/cs1302-tracer/commit/02554b92aaaee4776fd9bc1ab15512e2f154fab3) Preserve repository-root Python version selection.
- [`41fa2b4`](https://github.com/cs1302uga/cs1302-tracer/commit/41fa2b45d9923732014f35515f7d14ae61d4ee66) Link the Maven launcher implementation in the changelog.
- [`ed3cce9`](https://github.com/cs1302uga/cs1302-tracer/commit/ed3cce927d7be5352b7580a51cc292a743eaa1e2) Add the project-free Maven CLI launcher and Central release integration.
- [`88ac1ce`](https://github.com/cs1302uga/cs1302-tracer/commit/88ac1cef330fc7d1d0c5561e6779a1b307807959) Align the navigation CSS test with skin-owned styles.
- [`39cad29`](https://github.com/cs1302uga/cs1302-tracer/commit/39cad296748ec75b64e807b1ee5baf4ed05e1f4d) Use Supa channel styles from the newly published snapshot.
- [`1f992a8`](https://github.com/cs1302uga/cs1302-tracer/commit/1f992a855b411b24dfc8d3c485c8cf13ddc52f1b) Use the latest published Supa skin snapshot.
- [`f17cdea`](https://github.com/cs1302uga/cs1302-tracer/commit/f17cdeaa083e6dc45cd2ee0a4f69c6dd488505ca) Record verified documentation cutover and archive cleanup.
- [`fe99531`](https://github.com/cs1302uga/cs1302-tracer/commit/fe9953190dfab95f9938717ec1c278cd9cb3e8bb) Link documentation migration commits in the changelog.
- [`fa269bd`](https://github.com/cs1302uga/cs1302-tracer/commit/fa269bd9f075dd1cbc376eb7f52c04cde1007a8f) Migrate documentation to Maven Site and Supa skin.
- [`9b94c1b`](https://github.com/cs1302uga/cs1302-tracer/commit/9b94c1b7dc7fe3473883b02b9df3dcbc81923b67) Retain verified 4.2.1 guides after the 4.3.1 release.
- [`75661b4`](https://github.com/cs1302uga/cs1302-tracer/commit/75661b4d43d64bb1dc751052c06a01224e7f5cf8) Finalize the 4.3.1 publication changelog.
- [`091fd96`](https://github.com/cs1302uga/cs1302-tracer/commit/091fd96944095f1653db2e886a7bb3ed971d67df) Prepare the next development iteration, 4.3.2-SNAPSHOT.

## 4.3.1 — 2026-11-07

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.3.1) · [Compare v4.3.0...v4.3.1](https://github.com/cs1302uga/cs1302-tracer/compare/v4.3.0...v4.3.1)

### Breaking changes

Maven consumers must change the dependency group ID from `cs1302uga` to
`io.github.cs1302uga`; the artifact ID remains `cs1302-tracer`. This coordinate
migration is breaking for Maven consumers. The maintainer explicitly approved
4.3.1 as an exception to the normal major-release policy. Supported
Java API signatures, CLI arguments, runtime requirements, and JSON/batch schemas
are unchanged.

### Non-breaking changes

- **Release procedure:** validate signed version transitions through push-triggered
  CI, preserving the pending stable-parent documentation context.

- **Release validation:** exclude generated Maven Release Plugin state from
  resource style checks while retaining authored-source checks.

- **Release tooling:** publish the library, sources, Javadoc, and POM to Maven
  Central in addition to existing GitHub distributions. Retain signed bundles
  and deployment records for retry and cross-destination verification.

- **Published guide retention:** pin the verified `4.2.0` guide archive so published
  documentation can retain its existing routes when `4.3.0` and `4.2.1` become
  the two active stable guides. Preserve earlier approved archive records and
  the published software tags, runtime assets, and guide snapshots.

- **Development version:** advance the Maven project to `4.3.1-SNAPSHOT` after
  the 4.3.0 release. Tracing behavior, the supported Java API, CLI arguments,
  JSON/batch protocol, and runtime requirements are unchanged. Preserve the
  retained 4.3.0 guide snapshot.

### Commits

- [`9125142`](https://github.com/cs1302uga/cs1302-tracer/commit/9125142b95053f20016d13702dfb9855abe49406) Prepare the signed 4.3.1 release.
- [`70764eb`](https://github.com/cs1302uga/cs1302-tracer/commit/70764eb18925e86a18f69366c52d2b67c68ebd5a) Document push-only validation for signed release transitions.
- [`0e2d26c`](https://github.com/cs1302uga/cs1302-tracer/commit/0e2d26c0deab2236c30bf5ddd65129003d7408ce) Exclude generated Maven release state from resource style checks.
- [`debc5ea`](https://github.com/cs1302uga/cs1302-tracer/commit/debc5eaa07097a8f3aee08d74d492179e273192c) Prepare 4.3.1 guides and record the approved versioning exception.
- [`25138e1`](https://github.com/cs1302uga/cs1302-tracer/commit/25138e1d2d7f6df9d5e12edbd61aa98b4529246f) Link the Maven Central implementation in the changelog.
- [`ff9cb9c`](https://github.com/cs1302uga/cs1302-tracer/commit/ff9cb9cdaa00c51f33e7778be23060c509a1d02e) Retain the 4.2.0 guide archive and finalize the 4.3.0 changelog.
- [`7c9cd1a`](https://github.com/cs1302uga/cs1302-tracer/commit/7c9cd1a7f05834c7c1562cb1d03071de2922f120) Publish signed Maven Central artifacts alongside GitHub releases and migrate Maven coordinates.
- [`42cf6d3`](https://github.com/cs1302uga/cs1302-tracer/commit/42cf6d3be26fe9e86cd263e92e59ba3bb958d13d) Prepare the next development iteration, 4.3.1-SNAPSHOT.

## 4.3.0 — 2026-10-21

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.3.0) · [Compare v4.2.1...v4.3.0](https://github.com/cs1302uga/cs1302-tracer/compare/v4.2.1...v4.3.0)

### Breaking changes

No breaking changes. Supported Java API signatures, CLI arguments, runtime
requirements, and JSON/batch schemas are unchanged.

### Non-breaking changes

- **Release preparation and publication:** prepared the compatible feature version
  `4.3.0` and its matching guide while preserving earlier published snapshots.
  The signed release workflow set the stable Maven version and SCM tag to
  `4.3.0` and `v4.3.0`. The matching 4.3.0 guide snapshot is retained;
  verified software and Javadoc assets are published.

- **Set inspection:** verify interface-based capture across JDK and custom sets,
  including unmodifiable views with distinct wrapper identities and live backing
  membership. Preserve modern arrays, Python Tutor `SET`, element order, nulls,
  and shared references. A null `toArray()` result now uses the same object
  fallback as a guest exception, for lists and other collections as well as sets.
  Collection accessor exceptions can now reach that fallback without blocking
  on the tracer's own breakpoint, method-exit, or exception requests; normal source capture
  and program exception observation resume after the call.
  Input observation is paused during collection accessor calls: input consumed
  there can be absent from the logical cursor, even after later observed reads.
  Reader observation resumes when the accessor finishes.
  Field-only and multithread capture retain raw fields. No Java API, CLI,
  JSON/batch schema, or runtime requirement changes.

- **Date/time inspection:** expose stored components of core `java.time` values,
  including `Duration`, under trusted inspection without invoking their methods.
  Preserve guest identity, primitive types, and both existing JSON object formats.
  Unknown layouts retain opaque fallback; field-only and multithread inspection
  retain raw fields. Previously opaque entries now have fields and can consume
  additional heap/element budget. Java API signatures, CLI arguments, JSON/batch
  schemas, and runtime requirements are unchanged.

- **Shared-reference tutorial:** add a runnable lesson that follows two local
  references into one object, observes a field mutation, and distinguishes it
  from an earlier primitive copy. Executable documentation checks verify the
  assignment timing, reference relationships, field and local values, and output.
  Java API, CLI, JSON/batch protocol, and runtime requirements are unchanged.
  Implementation: [2926b86](https://github.com/cs1302uga/cs1302-tracer/commit/2926b86c951edc59b6c48bcef6685f55a194be2e).
- **Development version:** advance the Maven project to `4.2.2-SNAPSHOT` after the
  4.2.1 release. Tracing behavior, the supported Java API, and JSON/batch protocol
  are unchanged.
- **Development documentation:** initially aligned Java integration references
  and the CLI version-report example with the intermediate `4.2.2-SNAPSHOT`
  version, then prepared the `4.3.0-SNAPSHOT` development line and matching
  stable guide. Preserved the published 4.2.1 guide snapshot and earlier
  published documentation.
- **Java API documentation:** clarify entry-point selection, runtime and packaging
  requirements, result metadata, per-job budgets, and resource ownership. Describe
  CLI launcher termination, reusable-guest state, stream-processing failures, and
  the existing single-stack exception-reporting limitation. Qualify format-specific
  presentation options and improve the generated API examples and cross-references.
  These comment corrections preserve Java API signatures, CLI behavior, and
  JSON/batch protocol formats; the documented runtime limitations remain.
  Implementation: [20e4a69](https://github.com/cs1302uga/cs1302-tracer/commit/20e4a694c6b2bede067680e50a37507c644acab7).
- **User and integration documentation:** correct selected-output shapes, null and
  empty payloads, exception reporting, exit statuses, source selection and
  discovery, all stop codes, batch request parsing, and reusable-guest state.
  Add a complete Maven consumer recipe and improve JDK selection, offline API
  verification, and whole-job teardown guidance. Clarify that frame/thread CLI
  budgets apply only to multithread capture. Preserve Java API signatures, CLI
  arguments and defaults, and JSON/batch formats; documented runtime limitations
  remain. The historical audit and separate remediation record retain remaining
  findings rather than presenting documentation corrections as runtime fixes.
  Keep generated file-download URLs free of route trailing slashes so the site's
  JSON evidence downloads remain accessible.
  Complete modern field and counter definitions, distinguish visible null locals
  from absent variables, and document caller-specific phases and Java stream
  cleanup. Define breakpoint-listing fields and path/line-ending limitations,
  provide budget-tuning recipes, and check tutorial failures before continuing.
  Executable string-inlining help now identifies its Python Tutor-only scope.
  Implementation: [efd38ef](https://github.com/cs1302uga/cs1302-tracer/commit/efd38efac4f87148466d82eb48ff5db777ddaf7e), [81c2217](https://github.com/cs1302uga/cs1302-tracer/commit/81c2217b9ad6bdc2dec911ce288be99ab36f94c9), [830d019](https://github.com/cs1302uga/cs1302-tracer/commit/830d01945fa645e1e1599bd8b6b500a66833129e), [2501a00](https://github.com/cs1302uga/cs1302-tracer/commit/2501a001648fdf86f8cdf17fb2effe8ac4820c92), [af12d9c](https://github.com/cs1302uga/cs1302-tracer/commit/af12d9c6b88e20662845718c5fbc7161db66b3ac), [a04a2e2](https://github.com/cs1302uga/cs1302-tracer/commit/a04a2e2f4dbb0098b073ac422401eda52f93e7b6), [93a5fb9](https://github.com/cs1302uga/cs1302-tracer/commit/93a5fb9af01c8f9aea8680f94eab27660fb67b47), [8b6b284](https://github.com/cs1302uga/cs1302-tracer/commit/8b6b2847a8cf342e0ce8b6e5eb099094f13c03b9), and [78d1ee6](https://github.com/cs1302uga/cs1302-tracer/commit/78d1ee630afbd961910c035fe85a26d23dc79b5e).
- **Audit follow-up documentation:** state the runner contract's JDK, loopback
  debugger transport, temporary-file, and per-integration-mode requirements; add
  a CLI option-interaction table with the inspection and enum-hash defaults;
  explain standard input as a consumption cursor, including which reads each
  guest kind observes; add a verified multithread tracing recipe; link the 3.x
  migration guide to its reference sections; list the Java runtime requirements;
  and add an installation section, linked from the license and dependency
  references, identifying the third-party code in each release asset and how to
  print its notices. Consolidate duplicated envelope and omitted-limit guidance.
  Java API, CLI, JSON/batch protocol, and runtime behavior are unchanged.
  Implementation: [c148fa4](https://github.com/cs1302uga/cs1302-tracer/commit/c148fa4e2b85e80b9930863d6306373ddf87c775).
- **Explanation pages:** add "Why the tracer is not a sandbox", which follows
  untrusted code from parsing through the guest JVM and contrasts tracing budgets
  with the runner contract's whole-job isolation; add an inspection-policies
  explanation of `TRUSTED` guest calls versus `FIELDS`; and explain the Python
  Tutor and modern formats in the trace model, including how the project's
  visualizer consumes them. Link them from the sidebar, index, runner contract,
  and bounded-tracing reference. Java API, CLI, JSON/batch protocol, and runtime
  behavior are unchanged.
  Implementation: [c081be2](https://github.com/cs1302uga/cs1302-tracer/commit/c081be2afc082bdf52c03ec0611de8e057fb04ea).
- **Java API concurrency contract:** document that every `Tracer.trace` and
  `Tracer.discoverBreakpoints` overload may be called concurrently from multiple
  threads in one JVM with independent results, and that a `BatchTracer` processor
  runs one `processStream` call at a time. Add a concurrent API regression test.
  Java API signatures, CLI behavior, runtime requirements, and JSON/batch protocol
  are unchanged.
  Implementation: [5cdaf25](https://github.com/cs1302uga/cs1302-tracer/commit/5cdaf25ce0508692d90ca29e67c2cdad152631b8).
- **Embedding lifecycle explanation:** explain how `Tracer` calls and
  `BatchTracer` processors own workers, guest JVMs, and caller streams, what
  guest reuse carries between jobs, what the tracing deadline covers, and how
  shutdown drains admitted jobs. Link it from the sidebar and Java reference.
  Java API, CLI, JSON/batch protocol, and runtime behavior are unchanged.
  Implementation: [e7c9d44](https://github.com/cs1302uga/cs1302-tracer/commit/e7c9d4463e2ef025565c00b1994feced46722f3d).
- **Integrator reference and recipes:** add a delimited source bundle reference
  defining the delimiter grammar, file contents, path rules, entry-file selection,
  and file counting; add a verified recipe that builds batch requests from
  submission folders with a standard-library Python script; and add a CLI launcher
  reference for JAR location, Java selection, `CODE_TRACER_JAR_DIR`, and quoting.
  Java API, CLI, JSON/batch protocol, and runtime behavior are unchanged.
  Implementation: [9ade6d7](https://github.com/cs1302uga/cs1302-tracer/commit/9ade6d72aa9d4fac6dedb95e3fc345bf09f436d5).
- **Java recipes, glossary, and visualizer guide:** add verified Java recipes for
  budgets and field-only inspection, standard input and source bundles, format and
  presentation choices, outcome handling with partial traces, and `BatchTracer`
  request processing. Add a user glossary to the sidebar and label the
  repository-root glossary for contributors. Add a guide that renders Python Tutor
  traces as memory diagrams with cs1302-code-visualizer. Correct the source bundle
  reference: traces and file-qualified breakpoints name files by their
  package-relative debug source paths, not their bundle paths. Java API, CLI,
  JSON/batch protocol, and runtime behavior are unchanged.
  Implementation: [5f4aa48](https://github.com/cs1302uga/cs1302-tracer/commit/5f4aa486edfbeb51c7d3aba3d3c07db7d5630adf).

### Commits

- [`0531d34`](https://github.com/cs1302uga/cs1302-tracer/commit/0531d34079c914eaf43aee16d66bc9ebdbbd5953) Prepare the next development iteration, 4.2.2-SNAPSHOT.
- [`57157db`](https://github.com/cs1302uga/cs1302-tracer/commit/57157dbbe812f000133ba02c4865a7dae4d9aad7) Finalize tracer 4.2.1 release history (#33).
- [`2f46621`](https://github.com/cs1302uga/cs1302-tracer/commit/2f4662139eb3a52873e441eba83095b25191f063) Link 4.2.0 implementation notes to published commits (#34).
- [`2926b86`](https://github.com/cs1302uga/cs1302-tracer/commit/2926b86c951edc59b6c48bcef6685f55a194be2e) Teach shared references with a verified tutorial.
- [`15d1e1a`](https://github.com/cs1302uga/cs1302-tracer/commit/15d1e1a79db38838ac4ae7be160178b3c2d29aa2) Link the shared-reference tutorial in the changelog.
- [`ccc278b`](https://github.com/cs1302uga/cs1302-tracer/commit/ccc278b12173ef33ed8334905b5455a517fbdef3) Keep the rebased tutorial in the unreleased changelog.
- [`20e4a69`](https://github.com/cs1302uga/cs1302-tracer/commit/20e4a694c6b2bede067680e50a37507c644acab7) Clarify supported Java API Javadoc contracts.
- [`efd38ef`](https://github.com/cs1302uga/cs1302-tracer/commit/efd38efac4f87148466d82eb48ff5db777ddaf7e) Record the reviewed Diataxis audit and selected correction scope.
- [`81c2217`](https://github.com/cs1302uga/cs1302-tracer/commit/81c2217b9ad6bdc2dec911ce288be99ab36f94c9) Correct result, batch, and Java integration documentation.
- [`830d019`](https://github.com/cs1302uga/cs1302-tracer/commit/830d01945fa645e1e1599bd8b6b500a66833129e) Clarify CLI usage, installation, and integration workflows.
- [`2501a00`](https://github.com/cs1302uga/cs1302-tracer/commit/2501a001648fdf86f8cdf17fb2effe8ac4820c92) Record documentation remediation and validation evidence.
- [`af12d9c`](https://github.com/cs1302uga/cs1302-tracer/commit/af12d9c6b88e20662845718c5fbc7161db66b3ac) Qualify string inlining in executable help.
- [`a04a2e2`](https://github.com/cs1302uga/cs1302-tracer/commit/a04a2e2f4dbb0098b073ac422401eda52f93e7b6) Complete the modern JSON field reference.
- [`93a5fb9`](https://github.com/cs1302uga/cs1302-tracer/commit/93a5fb9af01c8f9aea8680f94eab27660fb67b47) Document batch metadata and Java stream failures.
- [`8b6b284`](https://github.com/cs1302uga/cs1302-tracer/commit/8b6b2847a8cf342e0ce8b6e5eb099094f13c03b9) Clarify breakpoint listings and budget recovery.
- [`78d1ee6`](https://github.com/cs1302uga/cs1302-tracer/commit/78d1ee630afbd961910c035fe85a26d23dc79b5e) Record follow-up documentation corrections and fresh validation.

- [`70a1ad9`](https://github.com/cs1302uga/cs1302-tracer/commit/70a1ad908e280decfc21571643136296b94fa21d) Link the rebased documentation audit commits in the changelog.

- [`3570a78`](https://github.com/cs1302uga/cs1302-tracer/commit/3570a789008e208b0060328d7698624a7e381499) Refresh audit provenance after the published-history rebase.
- [`e3cd608`](https://github.com/cs1302uga/cs1302-tracer/commit/e3cd60874182a271d7b2c28e32bf4a818cece8af) Match displayed changelog IDs to the rebased commits.
- [`c148fa4`](https://github.com/cs1302uga/cs1302-tracer/commit/c148fa4e2b85e80b9930863d6306373ddf87c775) Document runner, CLI, input, and thread contracts found by the audit.
- [`fba9ef0`](https://github.com/cs1302uga/cs1302-tracer/commit/fba9ef0526f53fcfb0bee05ab3cb7a7b167bf721) Link the audit follow-up documentation in the changelog.
- [`c081be2`](https://github.com/cs1302uga/cs1302-tracer/commit/c081be2afc082bdf52c03ec0611de8e057fb04ea) Explain the trust model, inspection policies, and trace formats.
- [`a4330bb`](https://github.com/cs1302uga/cs1302-tracer/commit/a4330bb4ebfd5ce0dc3e15fb44c0cacabcf85c73) Link the explanation pages in the changelog.
- [`5cdaf25`](https://github.com/cs1302uga/cs1302-tracer/commit/5cdaf25ce0508692d90ca29e67c2cdad152631b8) Promise independent concurrent Tracer calls.
- [`b3c72b3`](https://github.com/cs1302uga/cs1302-tracer/commit/b3c72b320fb2aefdc93a8c7a0e8787f2b0c6ac6d) Link the concurrency contract in the changelog.
- [`e7c9d44`](https://github.com/cs1302uga/cs1302-tracer/commit/e7c9d4463e2ef025565c00b1994feced46722f3d) Explain how embedding applications own tracing resources.
- [`cb209e4`](https://github.com/cs1302uga/cs1302-tracer/commit/cb209e471be77224d89fbb5a43e384e3232c27a5) Link the embedding lifecycle explanation in the changelog.
- [`9ade6d7`](https://github.com/cs1302uga/cs1302-tracer/commit/9ade6d72aa9d4fac6dedb95e3fc345bf09f436d5) Add source bundle, batch request, and launcher references.
- [`da3ba11`](https://github.com/cs1302uga/cs1302-tracer/commit/da3ba11acd5e5eef1f1b5f75fd6627243933fb62) Link the integrator references in the changelog.
- [`5f4aa48`](https://github.com/cs1302uga/cs1302-tracer/commit/5f4aa486edfbeb51c7d3aba3d3c07db7d5630adf) Add Java recipes, a user glossary, and a visualizer guide.
- [`9d31ff6`](https://github.com/cs1302uga/cs1302-tracer/commit/9d31ff6929580fa8d35dd855d9eb27e626668135) Link the recipes, glossary, and visualizer guide in the changelog.
- [`f89dc1b`](https://github.com/cs1302uga/cs1302-tracer/commit/f89dc1b4a42a41425eac56aa28cc27c5eccefdb6) Support Java time and Set values; prepare 4.3.0 (#42).
- [`c1421f6`](https://github.com/cs1302uga/cs1302-tracer/commit/c1421f6503f100094be9fe2c1fad752f00a768eb) Prepare the signed 4.3.0 release.

## 4.2.1 — 2026-10-18

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.2.1) · [Compare v4.2.0...v4.2.1](https://github.com/cs1302uga/cs1302-tracer/compare/v4.2.0...v4.2.1)

Implementation: [b0f8ac3](https://github.com/cs1302uga/cs1302-tracer/commit/b0f8ac313ad802c577e3beef694363e96ae047f9)
— Correct binary generic and lambda heap labels without requiring library sources
or local-variable debug tables.

### Breaking changes

No breaking changes. Supported Java API signatures, CLI arguments, JSON/batch
schemas, and documented runtime requirements are unchanged. Existing type-label
values can change to correct or more informative labels; regenerate cached traces
and images to obtain those corrections.

### Non-breaking changes

- **Generic heap type labels (CLI, Java API, and batch):** compose superclass and
  interface type arguments through multiple hierarchy levels, including renamed
  or reordered parameters. Resolve inherited and hidden instance fields against
  their declaring owners, including null generic fields and fully concrete field
  declarations on nongeneric classes. Read prepared class-file declarations and
  signatures without executing guest methods, requiring dependency sources, or
  rebuilding a library with `javac -g`. Preserve legal dollar characters and exact
  binary declaration identities; canonical display aliases are used only when
  they resolve to that same declaration. Missing, unsupported, partial, and
  conflicting evidence retains conservative raw, wildcard, or erased labels
  rather than fabricated concrete arguments.
- **Binary lambda heap labels:** use a proven declared functional-interface view
  with a `λ` marker, such as `Comparator<Person>λ`, in both JSON formats' existing
  type fields. Object identity and captured fields remain intact; visualizers may
  retain their existing identity suffix, such as `Comparator<Person>λ@91`.
  Finalize headings after reachable-heap traversal so later field evidence can
  refine an object first observed through `Object`. Marker interfaces supply no
  functional view. Raw aliases plus one consistent parameterization retain the
  known arguments; conflicting parameterizations retain the raw interface, and
  incompatible functional views retain the generated runtime label. Lambda bodies
  reconstructed from source and ordinary named implementation labels remain
  unchanged.
- **Development and documentation maintenance:** the previous next-development
  transition selected `4.2.1-SNAPSHOT`; current integration/version-report guidance
  followed that development version while retaining the published 4.2.0 guide.
  The 4.2.0 release-history entry was reconciled with actual published metadata.
- **Release preparation:** the signed release workflow set the stable Maven
  version and SCM tag to `4.2.1` and `v4.2.1`. The matching 4.2.1 guide and verified
  release assets are published.

### Commits

- [`debe2cb`](https://github.com/cs1302uga/cs1302-tracer/commit/debe2cb9988f5c7ff98d10304d8b5d0ae56b8c3f) Prepare the next development iteration, 4.2.1-SNAPSHOT.
- [`211cdf3`](https://github.com/cs1302uga/cs1302-tracer/commit/211cdf30f2bd50106d97c78b6c934d520850cbd3) Finalize the 4.2.0 release history and current development references (#31).
- [`b0f8ac3`](https://github.com/cs1302uga/cs1302-tracer/commit/b0f8ac313ad802c577e3beef694363e96ae047f9) Preserve binary generic metadata and lambda labels (#32).
- [`c4bb0f0`](https://github.com/cs1302uga/cs1302-tracer/commit/c4bb0f0181657cf2cf8f43bee5a32bdc0844200c) Prepare the signed 4.2.1 release.

## 4.2.0 — 2026-10-18

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.2.0) · [Compare v4.1.0...v4.2.0](https://github.com/cs1302uga/cs1302-tracer/compare/v4.1.0...v4.2.0)

Implementation: [bbfe4be](https://github.com/cs1302uga/cs1302-tracer/commit/bbfe4be5dbf5bd314b7c13e53bf65a483d8d3b27) (#29)
— Consistent lambda signature type presentation across both serializers, preserving bodies.

Implementation: [caeaf76](https://github.com/cs1302uga/cs1302-tracer/commit/caeaf7650201fa8354d217d49e7caa77ae27cfae)
— Maven configuration, dependency updates, and portable launcher distributions.

Implementation: [68d81e2](https://github.com/cs1302uga/cs1302-tracer/commit/68d81e2a2959100d3cb2b8c0a845861f2fa02a4a)
— Signed release workflow, CLI environment checks and version reports, embedded
build provenance, test logging, and managed documentation builds described below.

Implementation: [43c8970](https://github.com/cs1302uga/cs1302-tracer/commit/43c8970e7448206607ecce30f5f112a514dc23d8)
— Historical Javadoc caching, documentation stage timing, and one dependency
installation per documentation CI build.

Implementation: [05b6c82](https://github.com/cs1302uga/cs1302-tracer/commit/05b6c823de21ccda099d0212abf4e6587f0809d1)
— Verified release Javadoc artifacts, provenance and checksum checks, preserved
publication retries, and documentation reuse of the original API bytes.

Implementation: [7f023e9](https://github.com/cs1302uga/cs1302-tracer/commit/7f023e932fb9c36b2d6ce04fbcf3c0693a0bba37)
— Bounded guide compilation, independently verified historical applications,
complete version navigation, and a staged archive publication and backfill workflow.

Implementation: [e6b1d44](https://github.com/cs1302uga/cs1302-tracer/commit/e6b1d44ba9e8112af0fe1c99d99e6d7a1ba05038)
— Managed Python command guidance and version-specific historical tooling notices.

Implementation: [a99e810](https://github.com/cs1302uga/cs1302-tracer/commit/a99e810c99fd6e4f26ab852f6f5e687ff6046386)
— Reviewed initial archive catalog, independently verified against published bytes.

Implementation: [0c8c7d7](https://github.com/cs1302uga/cs1302-tracer/commit/0c8c7d75fc88444c13f9b2a8294332010e3b9bdb)
— Active guide deployment with verified historical archives and retained version routes.

Implementation: [47e7d43](https://github.com/cs1302uga/cs1302-tracer/commit/47e7d43a54a08241df1718e66d5d847bf1ad4e9a) (#23)
— Download-first documentation, verified offline API guidance, and focused
maintainer guides with preserved section links.

Implementation: [47e7d43](https://github.com/cs1302uga/cs1302-tracer/commit/47e7d43a54a08241df1718e66d5d847bf1ad4e9a) (#23)
— Verified CLI lessons, standalone tracing recipes, result-contract guidance,
and grouped troubleshooting.

Implementation: [47e7d43](https://github.com/cs1302uga/cs1302-tracer/commit/47e7d43a54a08241df1718e66d5d847bf1ad4e9a) (#23)
— Generated project license and dependency references with compact, accessible
tables and fresh metadata checks.

Implementation: [47e7d43](https://github.com/cs1302uga/cs1302-tracer/commit/47e7d43a54a08241df1718e66d5d847bf1ad4e9a) (#23)
— Verified JDK selection and first-run recovery documentation.

### Breaking changes

- **CLI environment:** every command, including help, version, and licenses, now
  requires executable Java/compiler tools with matching complete stable release
  numbers of 21 or later. A nonempty `JAVA_HOME` is authoritative; otherwise both
  tools must be on `PATH`. Direct JAR execution must use the environment-selected
  JDK. Correct `JAVA_HOME`/`PATH` when upgrading; preflight failures return status 1
  on stderr, with five-second tool-probe deadlines. Supported tracing API calls and
  JSON/protocol formats are unchanged.

- **CLI:** `--version` / `-V` now prints application provenance and OS/JVM details
  as five lines instead of a bare version. Consumers should read the second
  whitespace-separated field of the first line for the application version.
  All subcommands now print the same report. Java API and JSON/protocol contracts
  are unchanged.

### Non-breaking changes

- **Lambda type presentation (CLI, Java API, and batch):** apply the selected
  `fqn` or `simple` type style to reconstructed lambda return and parameter types
  in both JSON formats, including generic arguments and arrays. Preserve the
  lambda body's text, including qualified calls, comments, and string literals.
  Output schemas and default fully qualified signatures are unchanged; regenerate
  cached traces to obtain corrected simple-style signatures.

- **Local commits:** run staged whitespace and Java Checkstyle checks without
  rerunning the complete Java suite on each commit. Local commits can precede
  tests; required CI and release preparation retain the full regression and
  100% production line/branch coverage gates. Use `.githooks/pre-commit-coverage`
  for explicit strict validation of staged content. The optional pre-push hook
  remains ordinary working-tree feedback. Java API, CLI, JSON/batch protocol,
  and runtime requirements are unchanged.
  Implementation: [dc8887f](https://github.com/cs1302uga/cs1302-tracer/commit/dc8887fbad0390957500d929ef904cadad7ae00d) (#28).

- **Regression gates:** the Java CI matrix now enforces 100% production line and
  branch coverage with the existing strict profile. A `Regression gates` check
  requires successful Java, documentation, scripts, and Windows job groups;
  release publication and exact-revision evidence require the aggregate as well
  as every original job. The active ruleset requires it alongside Documentation
  for `main`. Java API, CLI, JSON/batch protocol, and runtime requirements are
  unchanged.
  Implementation: [0dd30a3](https://github.com/cs1302uga/cs1302-tracer/commit/0dd30a369409ea49f44e850f8e58c19b2acab061).

- **Build tooling:** pin the Maven distribution SHA-256 checksum with
  `wrapper.maven.sha256sum` in `pom.xml`. `./mvnw wrapper:wrapper` now retains
  checksum verification without `-DdistributionSha256Sum`, and `validate` rejects
  a missing or different checksum in the generated wrapper properties. When
  upgrading Maven, update both POM properties and regenerate the wrapper.
  Java API, CLI, JSON/batch protocol, and runtime requirements are unchanged.
  Implementation: [fe8a93f](https://github.com/cs1302uga/cs1302-tracer/commit/fe8a93f768fab5354e9083be97ba4e5034234ac8) (#26).

- **JDK setup documentation:** add current-session JDK selection and verification
  recipes for Bash, PowerShell, and Command Prompt, with an installation checkpoint
  before the first trace and linked recovery steps for startup failures. Check the
  marked Bash snippets and add native Windows snippet checks on JDK 21 and 25.
  Windows checks account for shell startup changes to `PATH` while still requiring
  the selection recipe to preserve all existing entries after the selected JDK.
  These documentation and tooling changes preserve CLI preflight behavior, Java
  and JSON/protocol contracts, and published snapshots.

- **Dependency documentation:** publish the exact project license and a generated
  inventory of resolved Maven project dependencies, separating runtime and test
  dependencies with their versions, scopes, artifact types, declared licenses,
  and dependency tree. Compact desktop tables and phone entries use artifact IDs
  and group direct dependencies before transitive dependencies, keeping all
  licensing visible while expandable details retain exact upstream names and
  complete metadata. Desktop column headers stay visible while scrolling. The
  site adds controls to expand or collapse all entries and includes their details
  when printing; individual disclosures also work without JavaScript. Documentation
  and release verification freshly check the inventory and reject drift or missing
  licensing; reviewed, source-linked corrections cover missing upstream licensing
  metadata. Java, CLI, JSON/protocol, packaged notices, and published snapshots
  retain their existing behavior.

- **CLI learning materials:** add a loop tutorial and a trace-model explanation,
  annotate the first trace's local values and heap relationships, and supply
  standalone recipes for input, multiple sources, binary dependencies, and partial
  results. Document result shapes, defaults, and exit statuses together, and check
  the runnable lessons against real tracer output. These documentation and checker
  improvements do not change Java, CLI, or JSON/protocol behavior or published guides.

- **Documentation:** lead the README with downloads and a self-contained first
  trace, distinguish software and guide publications and their assets, and explain
  offline API verification and extraction. Split maintainer instructions into
  focused authoring, build, guide archive, Javadoc artifact, and release guides
  while retaining the former runbook's section links. Published snapshots and
  Java, CLI, and JSON/protocol behavior are unchanged by this reorganization.

- **Contributor documentation:** clarify managed Python invocation through the
  repository's uv wrapper, correct the 4.0.0 CLI regeneration command, and label
  3.2.x Python instructions as historical because those checkouts lack the wrapper.

- **Historical guide archives:** add independently rendered, verified guide ZIPs,
  a separate attested documentation publisher, and a reviewed archive catalog.
  Published deployment uses active mode to compile development and the two newest
  stable guides while preserving historical URLs through verified archives.
  The [initial backfill](https://github.com/cs1302uga/cs1302-tracer/releases/tag/docs-e6b1d44ba9e8112af0fe1c99d99e6d7a1ba05038)
  publishes all seven retained stable guides with verified checksums and attestations;
  the catalog pins their source identities and exact remote bytes. Older guides are
  restored from that catalog, and missing or invalid artifacts fail deployment.
  Local Maven builds retain their all-version default; a reviewed deployment switch
  to all-version mode remains the explicit source-rendering recovery option.
  Documentation publications use a distinct `docs-*` prerelease namespace and
  preserve archive bytes on retries; software signing and Java, CLI, and JSON
  contracts are unchanged.

- **Release Javadoc:** attach a standard Javadoc JAR through the opt-in
  `release-javadoc` profile and publish its checksum and verified build-provenance
  attestation. Published documentation prefers that release's verified API output,
  preserving its bytes across later JDK and year changes; legacy releases can use
  tagged-source fallback, and an explicit source mode supports regeneration.
  Publisher retries preserve complete verified Javadoc artifacts and require explicit
  recovery for partial uploads.
  Ordinary packaging, public API routes, Java/CLI contracts, and trace formats are
  unchanged.

- **Documentation build performance:** reuse validated historical Javadoc output
  with explicit use, refresh, and off modes; keep development and untagged pending
  output fresh. Record documentation stages and dependency-installation timing,
  and install npm dependencies once in documentation CI. All selected versions,
  release provenance checks, and complete rendered-link gates remain in place;
  public URLs, Java API, CLI behavior, and trace formats are unchanged.

- **Release tooling:** standardize signed Maven release preparation and explicit
  publication through a checked release branch, preserving commit identities while
  fast-forwarding `main`. Require semantic version classification, complete local
  validation, CI evidence for both version-transition commits, and verified release
  assets and documentation. GitHub Actions remains the publisher; runtime and
  serialized formats are unchanged.
- **CI tooling:** pin all external GitHub Actions to the latest stable releases by
  immutable commit, including setup-node 7.1.0, and validate release branch commits
  before integration without deploying their pending documentation.

- **Test tooling:** select the SLF4J Simple provider for dependency logs on stderr,
  eliminating the missing-provider warning. Align the API and provider at 2.0.20;
  both remain test-only and are excluded from runtime distributions.

- **CLI presentation:** bold the entire first line of all version reports using
  the same Picocli ANSI detection and controls as help; other lines are unstyled. Plain output preserves the existing text and
  five-line layout; no native terminal library is required.

- **Build provenance:** embed the full Git commit and tracked-file dirty state in
  both JARs, and preserve originating metadata in source archives for rebuilds
  without Git. Sources without provenance report an unknown revision.

- **CI diagnostics:** print OS and JDK details before Maven runs in documentation,
  test, Windows packaging, and release jobs to make runner differences easier to diagnose.

- **Documentation build:** add an opt-in Maven `docsite` profile using
  frontend-maven-plugin 2.0.2, Node.js 24.22.0 LTS, and bundled npm 11.19.1.
  Documentation CI and deployment use the same managed toolchain and retain
  Python release selection, executable checks, and versioned Javadoc. Ordinary
  tracer builds do not bootstrap frontend tools.

- **Documentation:** consistently emphasize each program or tool's first prose
  mention per page, including version requirements, across current guides and
  contributor entry points.

- **Documentation:** add a download-compatible first trace, an output walkthrough,
  and runnable Java and batch integration tutorials. Reorganize installation,
  contributor onboarding, navigation, and migration guidance; verify tutorial
  examples against packaged artifacts. Runtime and serialized contracts are unchanged.
  Implementation: [4ca34cd](https://github.com/cs1302uga/cs1302-tracer/commit/4ca34cdaa4447d5edc1ac66fc3a128ebc5a4cbc6).

- **Source distribution:** include Maven wrapper scripts and configuration so the
  Maven wrapper version check also works when building extracted sources.
  CI now packages the extracted source archive.
  Implementation: [d7ef76c](https://github.com/cs1302uga/cs1302-tracer/commit/d7ef76c084f4467e71e36929c50e305635ad0f26).

- **Bash launcher:** ignore shell `CDPATH` during internal path resolution so
  relative launcher paths and symlinks still locate their adjacent JAR.
  Implementation: [d7ef76c](https://github.com/cs1302uga/cs1302-tracer/commit/d7ef76c084f4467e71e36929c50e305635ad0f26).

- **Build configuration:** limit resource filtering to runtime version metadata,
  remove external dependency paths from the self-contained executable JAR's
  manifest, consolidate assembly naming defaults, and publish repository and issue
  metadata. Enforcer now checks production and test dependency upper bounds to
  reject stale version overrides. Artifact names, launchers, Java API, and trace
  formats remain unchanged.
  Implementation: [abde003](https://github.com/cs1302uga/cs1302-tracer/commit/abde003b58259e65ea4711553cb275e5640e273c).

- **Distribution formats:** add `code-tracer-bin.tar.xz` alongside the existing
  tar.gz and ZIP downloads. Both Unix tar formats contain the same launchers,
  executable JAR, license, permissions, and relative Bash symlink. Native Windows
  source builds continue to produce the ZIP.
  Implementation: [23f6949](https://github.com/cs1302uga/cs1302-tracer/commit/23f6949d285c58534727a98aa973f2c447ca38e3).

- **Launcher configuration:** `CODE_TRACER_JAR_DIR` selects the directory containing
  `code-tracer.jar` for Bash, PowerShell, and Command Prompt. Unset or empty values
  preserve the adjacent-JAR default; relative paths use the caller's working
  directory. Invalid explicit overrides fail without falling back.

- **CLI packaging:** add Bash (`code-tracer.sh`, also available as `code-tracer`), PowerShell 7.4+ (`code-tracer.ps1`),
  and standalone Command Prompt (`code-tracer.cmd`) launchers beside the executable
  JAR in `target/`. Both `code-tracer-bin.tar.gz` and `code-tracer-bin.zip` bundle
  all launchers, the JAR, and license. Unix builds produce a relative Bash symlink
  in the tar archive; the ZIP uses a regular copy. Native Windows builds produce
  the ZIP without requiring symlink privileges. Launchers honor `JAVA_HOME`, fall back to Java
  on `PATH`, and preserve the caller's working directory and Java exit code.
  Existing JAR invocation and Maven artifact identities remain supported.
  Windows CI packages and checks both Windows launchers on JDK 21 and 25.

- **Packaging:** provide `target/code-tracer.jar` as a convenience copy of the executable
  assembly. Current commands and tooling use the short filename; the original assembly
  path, Maven main artifact, and attached classifier remain available. Release uploads
  select the short executable and ordinary library JAR without a wildcard rename.

- **Build documentation:** document every POM dependency and plugin declaration and explain dependency roles,
  compilation, resources, documentation, packaging, quality gates, and publishing.
  Remove obsolete commented-out assembly settings without changing build behavior.

- **Build tooling:** select the Maven version with the `wrapper.maven.version`
  property in `pom.xml`. Enforcer accepts that version or later, and `validate`
  fails unless `.mvn/wrapper/maven-wrapper.properties` downloads exactly that
  version and records the managed Maven Wrapper Plugin version. The managed plugin
  regenerates the wrapper from the POM with `./mvnw wrapper:wrapper`. `./mvnw` and
  `mvnw.cmd` continue to select the pinned version, and plugin update reports such
  as `versions:display-plugin-updates` now read the actual minimum Maven version.

- **Build tooling:** manage the Versions Maven Plugin and ignore alpha, beta,
  milestone, release-candidate, preview, early-access, and snapshot versions, plus
  JDK-targeted variants such as `-jdk5`, so
  `./mvnw versions:display-plugin-updates` and `versions:display-dependency-updates`
  suggest only stable upgrades.

- **Dependencies:** upgrade ASM from 9.11 to 9.11.1, which fixes a regression
  introduced in 9.11 and a `LimitExceededException` when computing frames for some
  complex classes. Breakpoint discovery and serialized trace formats are unchanged.

- **Build repositories:** mirror the legacy JVNet releases repository to Maven Central
  in local setup and all Maven CI jobs, avoiding its expired certificate while
  preserving other repository routes and credential settings.

- **Development version:** advance the Maven project to `4.2.0-SNAPSHOT`.
- **Build tooling:** centralize explicitly selected Maven versions in properties,
  consolidate plugin version ownership, and enforce the convention in Scripts quality CI.
- **Tests and dependencies:** replace JSONassert with matching JsonUnit 6.3.0 APIs,
  preserve partial-object/ordered-array assertions, and remove the unused JSON-java
  override. Upgrade JavaParser's transitive Checker Qual annotations to 4.3.1.
  Java API, CLI, and JSON/protocol contracts are unchanged.
- **Release documentation:** record the 4.1.0 publication date and its squash-merged
  commit range.

### Commits

Every commit in `v4.1.0..v4.2.0` is linked below, including the squash merge and
signed stable-version preparation commit. The implementation references above
also identify work integrated through squash merges; the next-development commit
belongs to Unreleased rather than this tagged range.

- [`8ca280d`](https://github.com/cs1302uga/cs1302-tracer/commit/8ca280dce0bfab6113fdfe2e7953d09452bb0108) [maven-release-plugin] prepare release v4.2.0
- [`bbfe4be`](https://github.com/cs1302uga/cs1302-tracer/commit/bbfe4be5dbf5bd314b7c13e53bf65a483d8d3b27) Fix lambda signature type names and prepare tracer 4.2.0 (#29)
- [`dc8887f`](https://github.com/cs1302uga/cs1302-tracer/commit/dc8887fbad0390957500d929ef904cadad7ae00d) Keep local commits fast with staged whitespace and style checks (#28)
- [`0dd30a3`](https://github.com/cs1302uga/cs1302-tracer/commit/0dd30a369409ea49f44e850f8e58c19b2acab061) Require strict regression gates before merging (#27)
- [`fe8a93f`](https://github.com/cs1302uga/cs1302-tracer/commit/fe8a93f768fab5354e9083be97ba4e5034234ac8) Pin the Maven wrapper checksum in the POM (#26)
- [`5775c7e`](https://github.com/cs1302uga/cs1302-tracer/commit/5775c7e16d16b60e030077e0118de3a0d3d8c538) Make the POM the single source of the Maven wrapper version (#25)
- [`47e7d43`](https://github.com/cs1302uga/cs1302-tracer/commit/47e7d43a54a08241df1718e66d5d847bf1ad4e9a) Improve onboarding, teaching guides, and dependency documentation (#23)
- [`0c8c7d7`](https://github.com/cs1302uga/cs1302-tracer/commit/0c8c7d75fc88444c13f9b2a8294332010e3b9bdb) Deploy historical guides from verified archives
- [`a99e810`](https://github.com/cs1302uga/cs1302-tracer/commit/a99e810c99fd6e4f26ab852f6f5e687ff6046386) Pin verified guide archives for retained releases
- [`e6b1d44`](https://github.com/cs1302uga/cs1302-tracer/commit/e6b1d44ba9e8112af0fe1c99d99e6d7a1ba05038) Clarify managed Python commands across documentation versions
- [`2e6cf82`](https://github.com/cs1302uga/cs1302-tracer/commit/2e6cf824fec0279cc6d432876517b606142ceaac) Link the historical guide archive implementation in the changelog
- [`7f023e9`](https://github.com/cs1302uga/cs1302-tracer/commit/7f023e932fb9c36b2d6ce04fbcf3c0693a0bba37) Bound documentation builds with verified historical guide archives
- [`05b6c82`](https://github.com/cs1302uga/cs1302-tracer/commit/05b6c823de21ccda099d0212abf4e6587f0809d1) Publish verified release Javadoc and reuse it in documentation builds
- [`43c8970`](https://github.com/cs1302uga/cs1302-tracer/commit/43c8970e7448206607ecce30f5f112a514dc23d8) Cache historical Javadoc and measure documentation builds
- [`68d81e2`](https://github.com/cs1302uga/cs1302-tracer/commit/68d81e2a2959100d3cb2b8c0a845861f2fa02a4a) Standardize signed releases, CLI environment checks, and documentation builds
- [`caf1355`](https://github.com/cs1302uga/cs1302-tracer/commit/caf1355923fcea4e8587a06c7bf1d008935b66e9) Link documentation improvements in the changelog
- [`4ca34cd`](https://github.com/cs1302uga/cs1302-tracer/commit/4ca34cdaa4447d5edc1ac66fc3a128ebc5a4cbc6) Improve documentation journeys and verify packaged tutorials
- [`4b41e86`](https://github.com/cs1302uga/cs1302-tracer/commit/4b41e866ac6c603df17ceec01f9a4f31c70d8659) Link review fixes in the changelog
- [`d7ef76c`](https://github.com/cs1302uga/cs1302-tracer/commit/d7ef76c084f4467e71e36929c50e305635ad0f26) Fix launcher path resolution and source distribution builds
- [`9db377b`](https://github.com/cs1302uga/cs1302-tracer/commit/9db377bafbee75af36914c8c9cabe11095049762) Link the Maven cleanup implementation in the changelog
- [`abde003`](https://github.com/cs1302uga/cs1302-tracer/commit/abde003b58259e65ea4711553cb275e5640e273c) Tighten Maven resource handling and dependency validation
- [`a5cc1f6`](https://github.com/cs1302uga/cs1302-tracer/commit/a5cc1f659db321b51af0068aaed72de2f8ba5b93) Link the XZ distribution implementation in the changelog
- [`23f6949`](https://github.com/cs1302uga/cs1302-tracer/commit/23f6949d285c58534727a98aa973f2c447ca38e3) Add XZ-compressed binary distributions
- [`75d4c35`](https://github.com/cs1302uga/cs1302-tracer/commit/75d4c35ae2d89417d15a5768ba1855deebfcaf6b) Link the unreleased build and launcher implementation in the changelog
- [`caeaf76`](https://github.com/cs1302uga/cs1302-tracer/commit/caeaf7650201fa8354d217d49e7caa77ae27cfae) Standardize Maven configuration and package portable tracer launchers
- [`36dd86a`](https://github.com/cs1302uga/cs1302-tracer/commit/36dd86af48bc419c89808447ce7e266dd8c78f9a) Document the published 4.1.0 release (#19)

### Development history

The published `v4.1.0..v4.2.0` range contains the squash merges listed above.
The following original pull-request commits are retained as development
provenance for the implementation references; they are not separate commits in
that published range.

- [`3c9c8a7`](https://github.com/cs1302uga/cs1302-tracer/commit/3c9c8a794293cf5e5cb60fceb7060c2a3b70f0cf) Fix lambda signature type-style formatting (squashed into `bbfe4be`, #29).
- [`61ab6bd`](https://github.com/cs1302uga/cs1302-tracer/commit/61ab6bdabbfdf983b1ff70dec8746541214c47ec) Make documentation download-first and split maintainer guides (squashed into `47e7d43`, #23).
- [`58e8f8e`](https://github.com/cs1302uga/cs1302-tracer/commit/58e8f8e5fc753c51505fe252df798be6dcd9e2e8) Teach CLI tracing with verified lessons and standalone recipes (squashed into `47e7d43`, #23).
- [`038d59c`](https://github.com/cs1302uga/cs1302-tracer/commit/038d59cb9126775d9ddec558e1c88c9c8be1f6d3) Document project licensing and resolved Maven dependencies (squashed into `47e7d43`, #23).
- [`0b3a571`](https://github.com/cs1302uga/cs1302-tracer/commit/0b3a571897ea4bf789e18bca7060fbdc06d9455d) Document and verify JDK selection and first-run recovery (squashed into `47e7d43`, #23).
- [`c90b351`](https://github.com/cs1302uga/cs1302-tracer/commit/c90b35182d459a764cca784ef3c9bceac15db650) Keep local commits fast with staged whitespace and style checks (squashed into `dc8887f`, #28).
- [`d30ca14`](https://github.com/cs1302uga/cs1302-tracer/commit/d30ca14a70dccea3f58ec0e9dd26edca774cee87) Pin the Maven wrapper checksum in the POM (squashed into `fe8a93f`, #26).

## 4.1.0 — 2026-10-17

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.1.0) · [Compare v4.0.0...v4.1.0](https://github.com/cs1302uga/cs1302-tracer/compare/v4.0.0...v4.1.0)

### Breaking changes

- **Guest compilation (Java API, CLI, and batch):** disable annotation processing
  explicitly. Programs that relied on automatically discovered processors must now
  supply generated declarations as source files. Annotation types remain usable.
  Supported existing Java signatures, the `TraceRequest` record shape, trace JSON
  schemas, and result-envelope versions remain unchanged.
- **Source-path discovery:** neighboring source directories are no longer also
  treated as implicit binary dependency roots. Java source discovery still works;
  configure the directory explicitly as a class-path entry when relying on
  precompiled neighboring classes.

### Non-breaking changes

- **CLI:** preserve Windows drive-relative class-path glob roots when a literal
  filename stem precedes the first glob character, including `C:library-*.jar`.
  Keep the drive prefix in the native search root for `*`, `?`, character classes,
  and brace alternatives instead of leaving it in an unmatchable relative glob.
- **Contributor documentation:** define submitted source identity, logical and debug
  source paths, and reachable-heap inspection in the shared glossary.
- **Internal architecture:** retain detached submitted-source identity across
  preparation, rendering, recovery, and breakpoint listing; preserve deferred
  metadata validation and caller-specific path rules. Concentrate snapshot-local
  heap identity and JDI inspection outside captured value records. Supported Java,
  CLI, JSON/protocol, guest reuse, and tracing budget behavior remain unchanged.
- **Java API, CLI, and batch:** add per-job binary directory/JAR dependencies through
  immutable `TraceClassPath` configuration and tracing/discovery overloads, repeatable
  `--class-path`/`-classpath`/`-cp` options, and optional batch request fields. Support
  native path lists, immediate JAR wildcards, recursive globs, deterministic ordering,
  and local manifest dependencies. Optional copying captures the available transitive
  dependency set before compilation while preserving JAR contents and signatures.
  Dependencies are shared by compilation, type analysis, and execution without adding
  library source-line breakpoints or changing serialized output formats.
- **Java API:** add immutable `SourceBundle` with a reusable builder and copy builder
  for ordered, delimited source input. Accept explicitly named text or infer names
  from source declarations, and capture strictly decoded UTF-8 files when added.
  Expose source text, independent UTF-8 input streams, and output that leaves caller
  streams open. Reject duplicate paths and delimiter collisions; preserve source
  text except for a necessary newline before a following file delimiter. This adds
  no tracing overload, compilation guarantee, CLI syntax, or JSON/protocol change.
- **Java API:** add atomic glob-based `SourceBundle.Builder.addFiles` and
  `addInferredFiles` overloads with immediate UTF-8 capture and deterministic
  root-relative ordering. Portable patterns include `demo/**/*.java`, matching
  immediate and nested files. Discovered symbolic links are skipped by default;
  an explicit option follows them, including targets outside the root, and fails
  on encountered broken links or cycles. Aliases remain separate matches, and
  invalid matches or duplicate logical paths reject the entire addition.
- **Release preparation:** set Maven version `4.1.0`. Documentation preview
  accepts matching prepared, untagged snapshots with working Javadoc and an
  unreleased banner. Published documentation still requires exact stable release tags.
- **Contributor style:** require a blank line immediately inside each brace of
  nonempty class and interface bodies, including enums, records, annotation
  interfaces, and nested or local declarations. Empty bodies remain exempt.
- **Documentation:** clarify capture selection, resource accounting, builder and
  snapshot ownership, batch failures, and nullable manually constructed outcomes.
  Correct stale examples and Javadoc, use the managed Python wrapper in contributor
  commands and generated CLI guidance, and document validation of internal Javadoc.
- **Documentation tooling:** preserve authored CLI behavior notes when regenerating
  executable help, while checking the generated prefix for exact agreement.
- **Java API:** add nested builders for `TraceRequest`, `TraceLimits`, `TraceOutcome`,
  and `BatchTracer`, with copy builders for the three value records. Existing
  constructors and record shapes remain available. Request and limit defaults stay
  unchanged; batch construction requires explicit resource settings. Each batch
  build owns a separate closeable processor. Outcome builders preserve supplied JSON
  verbatim and do not synchronize it with manually edited metadata.
- **Internal construction:** add builders for modern `Step`, Python Tutor `TraceStep`,
  and `BatchJobRequest`. Builders detach immediate collections while preserving each
  model's null and ordering semantics; nested values may remain shared. Existing
  constructors, caller-profile interpretation, rendering policy, and wire output
  remain unchanged.
- **Internal values:** add shared `TraceValue.Primitive.Boolean.TRUE` and `FALSE`
  constants and reuse them when capturing JDI booleans. Direct construction and
  serialized boolean values remain unchanged.
- **CLI and JSON/protocol:** add opt-in `--include-primitive-bits` and batch
  `includePrimitiveBits`. Both serializers retain existing literals and add typed,
  fixed-width binary descriptors for primitives in locals, fields, arrays, and
  boxed payloads. Defaults, capture accounting, and envelope version are unchanged;
  enabled output is larger. Floating-point bits describe values received through
  JDI; boolean bits are a logical encoding, not a JVM storage-size claim.
- **Java API:** add `Tracer.trace(TraceRequest, boolean includePrimitiveBits)`.
  The original overload defaults the option to false. Request records, constructors,
  and record patterns remain compatible. See the
  [Java integration guide](docs/reference/java-api.md).
- **Internal architecture:** centralize ordinary, envelope, and batch JSON rendering;
  isolate complete snapshot capture from guest event loops. Preserve supported Java,
  CLI, JSON/protocol, session budgets, and guest reuse behavior. Test rendering through
  final JSON and type prepasses through completed captures.
- **Internal architecture:** give prepared class paths sole ownership of dependency
  files and archive views, share source/dependency file traversal, and centralize
  envelope CLI and Java/NDJSON completion rules. Preserve path identity, capture
  timing, cleanup order, caller-specific failure reporting, and supported Java,
  CLI, and JSON/protocol behavior.
- Add a runnable binary-metadata example and document placement, encodings,
  per-job settings, and serialization costs. Keep published documentation snapshots
  unchanged; development docs and the 4.1.0 snapshot describe the extension.
- **Documentation:** distinguish normative encoding specifications from informative
  explanations in a central primitive-binary reference, linked from guides, examples,
  and Javadoc. Clarify tracer-defined conventions alongside Java SE 21, IEEE 754-2019,
  and Unicode 15.0 references; Java API, CLI, and JSON/protocol behavior is unchanged.
- **Contributor documentation:** correct invalid parameter tags on the internal
  lambda heap-object factory so its Javadoc can be generated directly.

### Commits

- [`9119b20`](https://github.com/cs1302uga/cs1302-tracer/commit/9119b20d592016c60d0ff87467b8100d6f8fa662) — Add primitive binary metadata, dependency class paths, and source bundles (#18).

### Development history

The published `v4.0.0..v4.1.0` range contains only the squash commit `9119b20`.
The following original implementation commits are retained as development
provenance; they are not separate commits in that published range.

- [`95ea40c`](https://github.com/cs1302uga/cs1302-tracer/commit/95ea40cdafe376e36d8e2422c4ea9fb40c54ab08) — Primitive binary metadata, rendering/capture ownership, and release preparation.
- [`db9f770`](https://github.com/cs1302uga/cs1302-tracer/commit/db9f7702eac9d32623f7831cef482f550274c8cb) — Builders, source bundles, binary class-path support, and architecture/documentation updates.

## 4.0.0 — 2026-10-16

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v4.0.0) · [Compare v3.2.5...v4.0.0](https://github.com/cs1302uga/cs1302-tracer/compare/v3.2.5...v4.0.0)

### Breaking changes

- **Build tooling:** require Maven 3.10.0 or later; use the regenerated `mvnw`
  and `mvnw.cmd` wrappers. The Java runtime baseline remains 21.
- **Java API:** support `cs1302.tracer.api` and the stable `cs1302.tracer.App`
  launcher. Move parser/debugger/serializer machinery and wire models under
  `cs1302.tracer.internal`; replace exposed AST/Gson/JDI helpers with source-based
  tracing, detached outcomes, breakpoint discovery, and `BatchTracer`.
  Move budget and presentation types into `api`. See the
  [Java migration guide](docs/reference/java-api.md); no legacy helper aliases remain.
- **Module-path integration:** both JAR variants now declare the stable automatic
  module name `cs1302.tracer`. The bundled JAR excludes dependency module descriptors
  that would otherwise override this name. Consumers using a filename-derived or
  accidentally bundled dependency module name must
  update their `requires` directives or module launch configuration. Classpath
  and `java -jar` usage are unchanged.
- **Contributor tooling:** the scripts project now requires Python 3.15 and
  defaults to managed Python through `scripts/uv` and `scripts/uvx`. Follow
  [scripts setup](scripts/AGENTS.md) to provision it. The documentation build
  wrapper rejects custom output/site/configuration overrides; use its supported
  preview/published modes and standard output directory.

### Non-breaking changes

- Reject encoded links that resolve outside the documentation build instead of
  accepting undeployable assets from neighboring directories.

- **Python tooling:** migrate script tests to `scripts/tests/`, add typed release
  models and clearer invalid-input diagnostics, and enforce Ruff, ty, and 100%
  production line/branch coverage in a dedicated release-blocking CI job.
  Document managed tooling and coverage commands; retain existing Java Git hooks,
  CLI arguments, generated help text, and tracer output formats.
- Run documentation CI and deployment tooling through the managed Python wrapper
  so annotation evaluation and dependencies match the declared scripts runtime.

- **Internal tracing:** resolve Java, CLI, envelope, and NDJSON job policy through a
  shared typed module. Preserve supported Java signatures, CLI diagnostics and
  validation timing, source-discovery policies, and serialized output formats.
  Revalidate compatibility, strict coverage, and the existing CodeQL resolutions;
  see the [refactor review](docs/reviews/trace-job-resolution.md).

- Refresh current documentation for supported Java integration, internal ownership,
  managed tooling, and release workflows; label historical review evidence and
  require documentation accuracy as part of agent completion.

- Make API overview examples conform to Checkstyle and clarify that supported
  library calls return failure outcomes/diagnostics rather than exposing internal
  nesting exceptions. Record the complete repository audit and its revalidated
  CodeQL dispositions.

- Keep lambda-rendering parser state independent across concurrent batch jobs,
  preventing parser assertions and missing lambda metadata without changing output
  representations.

- Trace valid Java NaN and infinity values without snapshot-accounting failures.
  Modern non-finite floats use the existing special-double string convention;
  Python Tutor encodings, finite numbers, and output structures stay unchanged.
- Correct `BatchTracer` constructor documentation to require positive numeric
  settings; rejection of invalid settings is unchanged.

- Correct one-shot `Tracer.trace` source discovery to use only submitted sources,
  as documented, rather than discovering neighboring files in the caller's working
  directory. CLI/batch discovery and serialized output formats are unchanged.

- Update JavaParser's Guava and Javassist support libraries to 33.7.2-jre and
  3.33.0-GA, and align shared Error Prone/JSpecify annotations at 2.50.0/1.0.1.
  Keep the parser, serializers, CLI library, and output contracts unchanged.
- Update test-only JSON-java to 20260814 and Byte Buddy to 1.18.15 through
  dependency management, retaining JSONassert and AssertJ's current versions.
- Regenerate both official Maven Wrapper 3.3.4 scripts for Maven 3.10.0, pin
  the distribution checksum, and use the wrapper in CI and the pre-push hook.
  Enforce Maven/JDK prerequisites and add Windows wrapper compilation checks.
- Upgrade the Checkstyle engine to 14.3.0 and share its version across plugin
  configuration, retaining the existing style rules.
- Upgrade ASM to 9.11 for bytecode reading and validation fixes, preserving
  breakpoint discovery and serialized trace formats.
- Declare API stability with API Guardian: supported types and the launcher are
  `STABLE`, and public implementation types are `INTERNAL`, since 4.0.0. Add API
  Guardian as a transitive compile dependency and permit only its annotation
  metadata in the API exposure guard. Manual regular-JAR consumers must include
  API Guardian when compiling to avoid missing annotation warnings.
- Add a library-consumer Javadoc overview with a runnable tracing quickstart,
  API entry points, outcome and resource-ownership guidance, and integration links.
- Add a Javadoc copyright footer using the Git-history inception year (2025),
  the build-time current year, and a link to the MIT license.
- Enable the version-matched Picocli annotation processor for compile-time command
  checks and packaged CLI native-image metadata, without adding runtime dependencies
  or changing CLI arguments or output formats. Native-image execution is not validated.
- Preserve CLI and JSON contracts while introducing a supported
  Java interface, public Javadoc filtering, external-consumer compilation, and
  a compiled-declaration exposure check.
- Configure JavaParser core and symbol-solver Javadoc links matching the dependency
  version for contributor API builds.
- Document production Java packages with `package-info.java` summaries and links
  to their main types for generated Javadoc.
- Preserve Python Tutor JSON, modern JSON, and batch output contracts through the
  Java API refactors. Example reflow updates source line numbers and corresponding
  fixtures without changing the output schemas.
- Scope output finalization and logical input observation to individual jobs;
  centralize source evidence, lambda selection, snapshot retention, and rendering.
- Host versioned Javadoc through Docusaurus and unify guide/API release selection
  in a validated build manifest. Validate historical tags and reject unsupported
  build overrides before generation.
- Strengthen compiler/Checkstyle rules, regression coverage, and static-analysis
  evidence; pin the release action to a verified commit.
- Add pinned uv/uvx wrappers, inline PEP 723 dependency guidance, and repository
  instructions requiring complete CLI documentation and maintained release notes.
- Bootstrap this changelog from published release and Git history.

### Commits

- [`586522a`](https://github.com/cs1302uga/cs1302-tracer/commit/586522a00e347ca44a333f0470a1e4f127e9a4cc) — Prepare 4.0.0: supported Java API, trace-job ownership, and verified tooling (#17).

### Development history

The published `v3.2.5..v4.0.0` range contains only the squash commit `586522a`.
The following original development commits informed the curated summaries and
are retained as historical evidence; they are not separate commits in that
published range.

- [`0e82ee0`](https://github.com/cs1302uga/cs1302-tracer/commit/0e82ee0f2f95c8a7f62e70c75bbcaf12d2c1155e) Baseline type metadata and job output ownership refactors
- [`923d40d`](https://github.com/cs1302uga/cs1302-tracer/commit/923d40dea4eb033c54c2d7952ae5fae8e527d373) Cover frozen stderr through the public job output interface
- [`125eba9`](https://github.com/cs1302uga/cs1302-tracer/commit/125eba9011707f5f74588f394593c8b0789e4776) Remove unreachable receiver cache invalidation branch
- [`6f17548`](https://github.com/cs1302uga/cs1302-tracer/commit/6f175481d855d180c71b7c3d2e7e3846e049946c) Remove resolver parameters superseded by reified metadata
- [`cd9c794`](https://github.com/cs1302uga/cs1302-tracer/commit/cd9c794937b1c5fceebe0625efa9a200d612a9ad) Resolve intentional long output target comparison alert
- [`a745b17`](https://github.com/cs1302uga/cs1302-tracer/commit/a745b1793ee6bebf778ff92ad0fd29d1f351093c) Resolve worker pool offer alerts with ownership invariant
- [`0cc840d`](https://github.com/cs1302uga/cs1302-tracer/commit/0cc840daf5fd450063928fcb551adba9344b7c4b) Resolve required Java 21 pattern binding alerts
- [`2587bf2`](https://github.com/cs1302uga/cs1302-tracer/commit/2587bf2e9ac39ceb29371bbb1a8e18fba5f991b3) Resolve CLI path alerts against the caller input contract
- [`dea85e9`](https://github.com/cs1302uga/cs1302-tracer/commit/dea85e9d26ca2f306849332e252528a5d86eba23) Resolve JDI argument alert and record final review evidence
- [`abe4a86`](https://github.com/cs1302uga/cs1302-tracer/commit/abe4a863a428a639ae757b1d8900e7cd3fcad301) Own compiled programs and source evidence in source preparation
- [`ec2b0be`](https://github.com/cs1302uga/cs1302-tracer/commit/ec2b0bea75c37f11456792cc9704c292397158c7) Wake pipe readers before asserting finalized job output
- [`cf8fc55`](https://github.com/cs1302uga/cs1302-tracer/commit/cf8fc55c3749930122628a3ca3dca3c906623e15) Centralize snapshot retention accounting and presentation policies
- [`e736d82`](https://github.com/cs1302uga/cs1302-tracer/commit/e736d82246eff25b71f192cb1bf4e84271450e09) Separate trace dispatch from output rendering
- [`bbd69dd`](https://github.com/cs1302uga/cs1302-tracer/commit/bbd69dd586384e2870c824af968167c9140bf077) Own source observations and lambda selection in source analysis
- [`a1bac6e`](https://github.com/cs1302uga/cs1302-tracer/commit/a1bac6ec8bdb76291b9cf0a869445b642a55f99e) Own logical input observation for each guest job
- [`fa543e1`](https://github.com/cs1302uga/cs1302-tracer/commit/fa543e1478b8c0007a16537d490ceca4550386b7) Bump major version to 4.0.0
- [`8a5a30c`](https://github.com/cs1302uga/cs1302-tracer/commit/8a5a30c78a99faed7a4e74e1222239405a9c4746) Host versioned Javadoc with the documentation site
- [`a8f5eca`](https://github.com/cs1302uga/cs1302-tracer/commit/a8f5eca30bf84bf4b09fa655d30cf7a235d209ae) Own documentation release selection and build manifests
- [`53e0a6d`](https://github.com/cs1302uga/cs1302-tracer/commit/53e0a6de7dbb73af5e1987797cc1c054623268d7) Exercise debugger behavior through production seams
- [`2913520`](https://github.com/cs1302uga/cs1302-tracer/commit/29135205b2ca3518b133377c2f7c2f621215f054) Cover missing historical tags in documentation previews
- [`93afcc7`](https://github.com/cs1302uga/cs1302-tracer/commit/93afcc78a5bfa796e29e4d45aa452a7cd6b2d366) Remove unused imports reported by CodeQL
- [`49bd421`](https://github.com/cs1302uga/cs1302-tracer/commit/49bd421fb604e7e28dc9ef0355ff952f1b8f3f68) Document intentional preview interruption handling
- [`1898cd8`](https://github.com/cs1302uga/cs1302-tracer/commit/1898cd831c9c119a478131a1fada4f0c25b50452) Reject documentation output overrides before generation
- [`5d883f5`](https://github.com/cs1302uga/cs1302-tracer/commit/5d883f5f3118185f9098b6609e55b0f77d3bd31d) Pin the release action to its verified v3 commit
- [`5c1bc4d`](https://github.com/cs1302uga/cs1302-tracer/commit/5c1bc4d875b6636c72314b02e8aefc90ec79cbc4) Resolve command-execution audit records and record final validation
- [`c25f156`](https://github.com/cs1302uga/cs1302-tracer/commit/c25f156f5ea05611bef29ac1261a21f19ad46d00) Set up managed Python tooling and pinned uv wrappers for scripts
- [`3ecddf5`](https://github.com/cs1302uga/cs1302-tracer/commit/3ecddf5cac8086cb32c80ee29e9a4be41989db3e) Update scripts to Python 3.15 and document inline dependencies
- [`702e419`](https://github.com/cs1302uga/cs1302-tracer/commit/702e419c95c46a3f27020fb72bda105f4f57af78) Document repository workflows and changelog requirements
- [`d948fc0`](https://github.com/cs1302uga/cs1302-tracer/commit/d948fc0b4016601e35dff60e3d878399e94292bb) Establish supported Java API and library documentation
- [`9edd36a`](https://github.com/cs1302uga/cs1302-tracer/commit/9edd36a332b65dde03035096cd979e8430d9a199) Upgrade Maven toolchain and validated dependencies
- [`97eee09`](https://github.com/cs1302uga/cs1302-tracer/commit/97eee0931d5bbe9a2002b93b7bd2ed61ad72b173) Link completed API and dependency upgrades in changelog
- [`8dfd93f`](https://github.com/cs1302uga/cs1302-tracer/commit/8dfd93f67f22eb657c2e456e1b59a8949f44c7f1) Make API overview examples conform to Checkstyle
- [`b7dfad2`](https://github.com/cs1302uga/cs1302-tracer/commit/b7dfad251a2d5c6415e33bd7d9d08ceec0bf0169) Keep one-shot tracing limited to submitted sources
- [`b5edc57`](https://github.com/cs1302uga/cs1302-tracer/commit/b5edc57910731626e145614bab729c3cd289d91d) Document positive BatchTracer settings and test API validation
- [`2e47b1a`](https://github.com/cs1302uga/cs1302-tracer/commit/2e47b1a826362309c505ba9fe71f9ea65f0d0c6b) Trace non-finite floating-point values without invalid JSON
- [`830555d`](https://github.com/cs1302uga/cs1302-tracer/commit/830555da6fc84b11f327d02348f523d2ec7f40a9) Isolate lambda parsers across concurrent batch jobs
- [`7975458`](https://github.com/cs1302uga/cs1302-tracer/commit/7975458ca503af5e76b59ff983ff7ccef3fc105e) Clarify API failure contracts and record completed repository audit
- [`3d43db0`](https://github.com/cs1302uga/cs1302-tracer/commit/3d43db02c4e69a7484f77f87b7f4c3ebb3ee32f8) Refresh current documentation and project developer metadata
- [`fc0b82c`](https://github.com/cs1302uga/cs1302-tracer/commit/fc0b82c6e52f239e00a719c603265a10ce4e234a) Resolve trace job policy across Java and command callers
- [`5ed0d82`](https://github.com/cs1302uga/cs1302-tracer/commit/5ed0d8248ac9921a960d7c5aacee38211005e033) Record trace job resolution review and scan dispositions
- [`c8d3c21`](https://github.com/cs1302uga/cs1302-tracer/commit/c8d3c218a8c0170e761643ae4c6610ccdf1e24af) Enforce typed Python tooling and complete behavioral coverage
- [`5f317eb`](https://github.com/cs1302uga/cs1302-tracer/commit/5f317eb7639f4203950bdb86169737f1c99bd1e8) Use managed Python throughout documentation CI
- [`1d7408f`](https://github.com/cs1302uga/cs1302-tracer/commit/1d7408f0a08fa698e113dbfc534bad8ba9505181) Reject rendered links escaping the documentation build

## 3.2.5 — 2026-10-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.2.5) · [Compare v3.2.4…v3.2.5](https://github.com/cs1302uga/cs1302-tracer/compare/v3.2.4...v3.2.5)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Stabilize stream-drainer tests, remove unused private type-resolution parameters, and prepare the
release; no intended production behavior or output-format change.

### Commits

- [`d559faa`](https://github.com/cs1302uga/cs1302-tracer/commit/d559faaeda3e28f1a33e46140b2727d57f2dc844) Stabilize stream-drainer tests and prepare 3.2.5 (#16)

## 3.2.4 — 2026-10-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.2.4) · [Compare v3.2.3…v3.2.4](https://github.com/cs1302uga/cs1302-tracer/compare/v3.2.3...v3.2.4)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Bound invocation type inference and stabilize the JDK 25 stream-drainer regression test. Keep
serialized trace formats unchanged.

### Commits

- [`9edaf6b`](https://github.com/cs1302uga/cs1302-tracer/commit/9edaf6b4b7567b969058e1abcad6a584c9590e4c) Stabilize flaky JDK 25 stream-drainer test (#14)
- [`ecf851c`](https://github.com/cs1302uga/cs1302-tracer/commit/ecf851ccf9d22892db4aea2b5ad9c7fb2d09445f) Prepare 3.2.4 and bound invocation type inference (#15)

## 3.2.3 — 2026-10-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.2.3) · [Compare v3.2.2…v3.2.3](https://github.com/cs1302uga/cs1302-tracer/compare/v3.2.2...v3.2.3)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Make generic expression inference conservative when evidence is uncertain and fix a bounded-tracing
guest exit-status race.

### Commits

- [`00ce110`](https://github.com/cs1302uga/cs1302-tracer/commit/00ce110ffeb0ae7052338f3a404352e8c90aa55f) Prepare 3.2.3 with conservative generic expression inference (#12)
- [`a2954bb`](https://github.com/cs1302uga/cs1302-tracer/commit/a2954bb21d430f77f97bc3efb3d48f32c338a993) Fix guest exit status race in bounded tracing (#13)

## 3.2.2 — 2026-10-14

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.2.2) · [Compare v3.2.1…v3.2.2](https://github.com/cs1302uga/cs1302-tracer/compare/v3.2.1...v3.2.2)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Recover generic invocation type labels using source symbol resolution, improving labels without
changing the JSON structure.

### Commits

- [`fd2eb80`](https://github.com/cs1302uga/cs1302-tracer/commit/fd2eb80af42909e9ea01a4d53f75da1924be556f) Resolve generic invocation type labels for 3.2.2 (#11)

## 3.2.1 — 2026-10-01

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.2.1) · [Compare v3.1.2…v3.2.1](https://github.com/cs1302uga/cs1302-tracer/compare/v3.1.2...v3.2.1)

### Breaking changes

Input validation: hardened source handling rejects unsafe source paths rather than accepting them.
Supply valid contained source paths. Multithread tracing requires modern JSON; callers opting into
it must use `--format=modern` and handle thread metadata.

### Non-breaking changes

Add opt-in multithread capture and thread limits, preserve exception output in batch jobs, and
introduce versioned Docusaurus documentation and release workflows. Update build/actions
dependencies and documentation licensing. This range includes the unpublished 3.2.0 preparation.

### Commits

- [`63fc098`](https://github.com/cs1302uga/cs1302-tracer/commit/63fc098ac4d7ac2a10c7883173b2d40633803bcf) Fix redundant worker close warning and bump version to 3.1.2 (#5)
- [`4c2ab2b`](https://github.com/cs1302uga/cs1302-tracer/commit/4c2ab2bdf1edb7ce8ec60636b5fbfcadb355436c) Add global code owner
- [`f5d00a6`](https://github.com/cs1302uga/cs1302-tracer/commit/f5d00a679127d2b42c02c581c4e79424c6aab0d7) Add versioned documentation site and release workflows
- [`5b3b0f1`](https://github.com/cs1302uga/cs1302-tracer/commit/5b3b0f13ce753f166cfe337eaaa8fa8f1c0f12d0) Add multithread tracing and harden source handling (3.2.0) (#7)
- [`020907c`](https://github.com/cs1302uga/cs1302-tracer/commit/020907c6da953e64a1a032e26b94b86b8bfdb774) Fix build deprecation warnings and update GitHub Actions (#8)
- [`2526d54`](https://github.com/cs1302uga/cs1302-tracer/commit/2526d5422ede24d9c2d0a902734a09b241133301) Release 3.2.1 with preserved batch exception output (#9)

## 3.1.2 — 2026-09-24

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.1.2) · [Compare v3.1.1…v3.1.2](https://github.com/cs1302uga/cs1302-tracer/compare/v3.1.1...v3.1.2)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Consolidate the source-map/entry-file work in release history and remove a redundant worker-close
warning. The consecutive tagged diff does not add another JSON schema change beyond 3.1.1.

### Commits

- [`dde5e2a`](https://github.com/cs1302uga/cs1302-tracer/commit/dde5e2afab85365b0b98bbabd7bfdb1486895949) Add source maps and entry files to both JSON trace formats (#4)
- [`705a102`](https://github.com/cs1302uga/cs1302-tracer/commit/705a102ed59b4f9d53fb4317d12b8e9a109368ca) Fix redundant worker close warning and bump version to 3.1.2

## 3.1.1 — 2026-09-24

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.1.1) · [Compare v3.1.0…v3.1.1](https://github.com/cs1302uga/cs1302-tracer/compare/v3.1.0...v3.1.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add `sources` and `entryFile` metadata to both JSON formats, preserving `code`. Include submitted
files and source text for multi-file viewers, reject duplicate source paths, and reuse metadata
across Python Tutor breakpoint snapshots. Consumers should tolerate the additive fields.

### Commits

- [`3c1aa3c`](https://github.com/cs1302uga/cs1302-tracer/commit/3c1aa3c2e2329a3ca8b850f97cd524f36286046b) Add source maps, close coverage gaps, and bump to 3.1.1
- [`a2ae4d4`](https://github.com/cs1302uga/cs1302-tracer/commit/a2ae4d43b73dba726e6c143418b7ec5dc5e175bf) Reuse source metadata across PythonTutor breakpoint snapshots

## 3.1.0 — 2026-09-18

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.1.0) · [Compare v3.0.0…v3.1.0](https://github.com/cs1302uga/cs1302-tracer/compare/v3.0.0...v3.1.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add the NDJSON `batch-trace` command with concurrent workers and reusable guest sessions, bounded
admission, per-job results, and worker recycling. Preserve direct tracing and existing trace
formats. Stabilize tag-triggered release checkout and document batch integration.

### Commits

- [`3a598fe`](https://github.com/cs1302uga/cs1302-tracer/commit/3a598fee5cc20018a39d072f448295ac06ca36c8) Stabilize release-job checkout for tag-triggered runs (#2)
- [`9553057`](https://github.com/cs1302uga/cs1302-tracer/commit/9553057c03bf68c6436be5c583bf09a3ebb707f8) docs: update README.md with CLI options and v3 features
- [`3abb17a`](https://github.com/cs1302uga/cs1302-tracer/commit/3abb17ac4ec8d23b7790c99ec00ca0bb44eb472d) feat: high-throughput batch-trace command with persistent guest sessions (#3)

## 3.0.0 — 2026-09-18

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v3.0.0) · [Compare v2.12.2…v3.0.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.12.2...v3.0.0)

### Breaking changes

Java API: `ExecutionSnapshot` record components use `OutputSlice` rather than raw stdout/stderr
arrays. Existing byte-array constructors/accessors provide bridges, but record-pattern/reflection
consumers must use the new component shape. CLI validation now rejects invalid breakpoint
specifications, including file-qualified `-1`; use bare `-1` for main exit.

### Non-breaking changes

Add file-qualified and comma-separated breakpoints, preserve same-line hits across different files,
cache source analysis, and reduce output copying. Keep serialized output representations while
improving snapshot retention and buffer safety.

### Commits

- [`2aafc12`](https://github.com/cs1302uga/cs1302-tracer/commit/2aafc12478a8eeac0b5799a0e91b1be871091434) feat: optimize AST caching and output buffering, add qualified breakpoints (#1)
- [`0f535b7`](https://github.com/cs1302uga/cs1302-tracer/commit/0f535b70b5d4242248fa5bd58547c41d7b96475e) build: bump version to 3.0.0

## 2.12.2 — 2026-09-17

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.12.2) · [Compare v2.12.0…v2.12.2](https://github.com/cs1302uga/cs1302-tracer/compare/v2.12.0...v2.12.2)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Fix test resource warnings and update build dependencies. The intermediate 2.12.1 version bump is
included here because no published release record exists for it.

### Commits

- [`8eccb8b`](https://github.com/cs1302uga/cs1302-tracer/commit/8eccb8b4d3fab2bba06e6ce1cac5438b730f234a) Fix test resource warnings and bump version to 2.12.1
- [`8890078`](https://github.com/cs1302uga/cs1302-tracer/commit/8890078fc00435c7c931c8dcf88d87ffbc3f01c0) chore: update build dependencies and release v2.12.2

## 2.12.0 — 2026-09-17

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.12.0) · [Compare v2.11.5…v2.12.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.5...v2.12.0)

### Breaking changes

CLI defaults: ordinary `trace` runs now have finite budgets, including a 10-second deadline. A limit
stop emits no trace on stdout, reports the reason on stderr, and exits 3. Use `--unlimited` to
restore unbounded defaults, set individual limits explicitly, or opt into `--result-envelope` for
partial results.

### Non-breaking changes

Harden instructor tracing, track logically consumed stdin without counting reader lookahead, and
improve supported Scanner/BufferedReader/JDK 25 IO reader chains. Enforce compiler/lint/coverage
gates and document UTF-16 input offsets.

### Commits

- [`26e3234`](https://github.com/cs1302uga/cs1302-tracer/commit/26e323451e8fee86524fb081001154a5558840bd) feat: harden instructor tracing and enforce lint and coverage gates

## 2.11.5 — 2026-09-16

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.5) · [Compare v2.11.4…v2.11.5](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.4...v2.11.5)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Prevent array types from being incorrectly assigned to class-instance allocations and update GitHub
Actions dependencies.

### Commits

- [`3fda8f6`](https://github.com/cs1302uga/cs1302-tracer/commit/3fda8f695b1a0bd0045144fad3947d64840af926) Updated GitHub Actions versions
- [`3fc51b5`](https://github.com/cs1302uga/cs1302-tracer/commit/3fc51b5f38b81f3298faefe047ca24a8933664b4) fix: prevent array types from misattributing to class instance allocations and release v2.11.5

## 2.11.4 — 2026-09-16

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.4) · [Compare v2.11.3…v2.11.4](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.3...v2.11.4)

### Breaking changes

Inspection behavior: lazy enum hash codes are evaluated by default, which may invoke guest behavior.
Use `--no-eval-enum-hash` to disable this; `--eval-enum-hash` explicitly enables it.

### Non-breaking changes

Expose CLI control over enum hash evaluation to improve enum visualization.

### Commits

- [`e6b54cf`](https://github.com/cs1302uga/cs1302-tracer/commit/e6b54cf0a0d88696571d28d1fdb64a2e72ec553f) feat: evaluate lazy enum hash codes by default with opt-out option

## 2.11.3 — 2026-09-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.3) · [Compare v2.11.2…v2.11.3](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.2...v2.11.3)

### Breaking changes

Display labels: enum heap type labels now include the constant name. Consumers parsing labels as
class names must separate the constant suffix or use structured information instead.

### Non-breaking changes

Identify enum constants directly in heap displays in both formats.

### Commits

- [`8534ee1`](https://github.com/cs1302uga/cs1302-tracer/commit/8534ee182c612dbb1fb4416129ef5bce3b9e6a7d) feat: enrich enum heap object labels with qualified constant names

## 2.11.2 — 2026-09-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.2) · [Compare v2.11.1…v2.11.2](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.1...v2.11.2)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Remove a duplicate chronological snapshot at main-method exit, so the final step is not shown twice.

### Commits

- [`7312864`](https://github.com/cs1302uga/cs1302-tracer/commit/731286433cd7c606d66a1222e3a856816fef92db) fix: deduplicate chronological snapshot on main method exit

## 2.11.1 — 2026-09-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.1) · [Compare v2.11.0…v2.11.1](https://github.com/cs1302uga/cs1302-tracer/compare/v2.11.0...v2.11.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Avoid rerunning tests during release packaging after validation has already completed; no tracer
behavior change.

### Commits

- [`1db84ec`](https://github.com/cs1302uga/cs1302-tracer/commit/1db84ece7edefff30d5997bf09fbe1e3d2597104) ci: skip test re-execution in release workflow and release v2.11.1

## 2.11.0 — 2026-09-15

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.11.0) · [Compare v2.10.1…v2.11.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.10.1...v2.11.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add cumulative `stdinConsumed` and `stdinOffset` metadata for terminal input highlighting. This is
an additive JSON change; consumers should tolerate the new fields.

### Commits

- [`b2eba47`](https://github.com/cs1302uga/cs1302-tracer/commit/b2eba47d60e968e34ad1712301f18d2ed7686dd7) feat: track consumed standard input for terminal simulation

## 2.10.1 — 2026-09-14

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.10.1) · [Compare v2.10.0…v2.10.1](https://github.com/cs1302uga/cs1302-tracer/compare/v2.10.0...v2.10.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Mark the internal ReferenceQueue queued field transient to eliminate a javac serialization warning.

### Commits

- [`158c1e3`](https://github.com/cs1302uga/cs1302-tracer/commit/158c1e3c083b57d96df4f8f65c18b4d341a8b0ae) fix: mark queued field in ReferenceQueue as transient to resolve javac serial warning

## 2.10.0 — 2026-09-14

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.10.0) · [Compare v2.9.1…v2.10.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.9.1...v2.10.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Supply guest input with mutually exclusive `--stdin` and `--stdin-file`, and support tracing Java
preview features with the corresponding JDK. Source input and guest stdin are separate inputs.

### Commits

- [`dd9fb95`](https://github.com/cs1302uga/cs1302-tracer/commit/dd9fb95586a7a9adf428b2e8ea5015d83f43a784) feat: support guest standard input and preview feature tracing

## 2.9.1 — 2026-09-14

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.9.1) · [Compare v2.9.0…v2.9.1](https://github.com/cs1302uga/cs1302-tracer/compare/v2.9.0...v2.9.1)

### Breaking changes

Guest execution environment: AWT runs headless. Programs requiring a graphical display must be
adapted to headless execution; the tracer does not provide an interactive desktop.

### Non-breaking changes

Suppress the leading `Picked up JAVA_TOOL_OPTIONS` JVM banner so captured program output is not
polluted.

### Commits

- [`a3d37eb`](https://github.com/cs1302uga/cs1302-tracer/commit/a3d37ebb1233b9fb521b262200a0251d252052bc) fix: suppress Picked up JAVA_TOOL_OPTIONS banner and enforce headless mode

## 2.9.0 — 2026-09-14

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.9.0) · [Compare v2.8.1…v2.9.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.8.1...v2.9.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Introduce opt-in bounded jobs through `--result-envelope`, explicit resource budgets, partial
results, and field-only inspection. Contain source writes, clean compilation resources, preserve
output before the first snapshot, report abnormal exits, and discover breakpoints without executing
guest code. Add `java.awt.Color` heap support, regression fixtures, and a separate hosted-runner
isolation contract. Existing non-envelope invocations retain their output contract.

### Commits

- [`10b620b`](https://github.com/cs1302uga/cs1302-tracer/commit/10b620b437c70c5bad7a7fdfdbe1411aa1cda65b) docs: record bounded tracing implementation plan
- [`f49cc40`](https://github.com/cs1302uga/cs1302-tracer/commit/f49cc4006fccac423a0880ce55dec43b200dc5b4) fix: contain source writes and clean compilation resources
- [`98c5756`](https://github.com/cs1302uga/cs1302-tracer/commit/98c5756758affbd5eda57866c40471affeda8482) feat: define opt-in trace budgets and result envelope
- [`9a6a096`](https://github.com/cs1302uga/cs1302-tracer/commit/9a6a096519e589e996f0ac1fda4b397e8b07d5e2) feat: bound tracing sessions and return partial job results
- [`e771f24`](https://github.com/cs1302uga/cs1302-tracer/commit/e771f244ea3bdc52f70cdbe2d5240ee2b14525dd) fix: discover breakpoints without executing guest code
- [`42b002a`](https://github.com/cs1302uga/cs1302-tracer/commit/42b002ae39dab88954b1560a3c7c3248bf04ce0f) fix: retain guest output when tracing stops before a snapshot
- [`5562de6`](https://github.com/cs1302uga/cs1302-tracer/commit/5562de6eb75fa5372a8f315e84a6ae97f58fc371) test: lock Python Tutor compatibility against main fixtures
- [`d03f0f3`](https://github.com/cs1302uga/cs1302-tracer/commit/d03f0f3918f92aa53fe05f850ca0e4751294abff) test: track reviewed regression expectations
- [`4f29e03`](https://github.com/cs1302uga/cs1302-tracer/commit/4f29e03b6b4d312d1dc4dfb124b8aa2a065bf7f4) fix: bound latest-hit retention and report abnormal guest exits
- [`6620f0a`](https://github.com/cs1302uga/cs1302-tracer/commit/6620f0a7b7efa37267cd79cfb3dc5f3f9d96693e) docs: define bounded job behavior and Linux runner contract
- [`ae63298`](https://github.com/cs1302uga/cs1302-tracer/commit/ae63298fe05d3e856db85cabf8f3c1ec8093e99f) docs: record completed milestone and cross-JDK validation
- [`16e0480`](https://github.com/cs1302uga/cs1302-tracer/commit/16e04809fe04c0b58a20991a68891ec82da38e87) feat: support java.awt.Color objects on the heap

## 2.8.1 — 2026-09-12

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.8.1) · [Compare v2.8.0…v2.8.1](https://github.com/cs1302uga/cs1302-tracer/compare/v2.8.0...v2.8.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add reference examples for numeric and non-numeric wrapper classes; no production behavior change.

### Commits

- [`bd7626f`](https://github.com/cs1302uga/cs1302-tracer/commit/bd7626fa22a28fb7a8a88da37907f525eec1a705) feat: add reference examples for numeric and non-numeric wrapper classes

## 2.8.0 — 2026-09-12

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.8.0) · [Compare v2.7.0…v2.8.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.7.0...v2.8.0)

### Breaking changes

Python Tutor JSON: boxed primitives on the heap become `INSTANCE` objects with a `value` field;
their type attributes describe that primitive field. Update consumers that expected a scalar heap
entry or a scalar wrapper type attribute.

### Non-breaking changes

Improve boxed-value visualization and add empty-string/empty-array reference examples.

### Commits

- [`32bbb4a`](https://github.com/cs1302uga/cs1302-tracer/commit/32bbb4a433312baf87780c92b6bc0997eb514811) feat(examples): add reference example 28 for empty string and array instances
- [`27208e0`](https://github.com/cs1302uga/cs1302-tracer/commit/27208e040e3c5e46b1edf3889bd89abc4080ad76) docs: update example28 documentation for length label format
- [`8b0145f`](https://github.com/cs1302uga/cs1302-tracer/commit/8b0145f7e5d35428212da910f40b4ebb23474bf9) feat: serialize boxed primitives on heap as INSTANCE with primitive field types

## 2.7.0 — 2026-09-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.7.0) · [Compare v2.6.3…v2.7.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.6.3...v2.7.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Improve static analysis and specification references, and add a multi-level inheritance example.

### Commits

- [`03e34f3`](https://github.com/cs1302uga/cs1302-tracer/commit/03e34f3f6cfedaa9da09f82eb917ab733b7be748) feat: modernize static analysis, normative specifications, and add example27 multi-level inheritance

## 2.6.3 — 2026-09-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.6.3) · [Compare v2.6.2…v2.6.3](https://github.com/cs1302uga/cs1302-tracer/compare/v2.6.2...v2.6.3)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Use concrete runtime classes in heap labels and resolve generic arguments inherited through
subclasses and interfaces. Preserve the older four-argument `ClassGenericInfo` constructor.

### Commits

- [`d422941`](https://github.com/cs1302uga/cs1302-tracer/commit/d42294194c38e8d1854f592c316bffe3985f9e15) feat: reify concrete runtime classes on heap objects and resolve generic subclasses

## 2.6.2 — 2026-09-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.6.2) · [Compare v2.6.1…v2.6.2](https://github.com/cs1302uga/cs1302-tracer/compare/v2.6.1...v2.6.2)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add a banking example for the teaching/reference collection; no production behavior change.

### Commits

- [`3daf6f7`](https://github.com/cs1302uga/cs1302-tracer/commit/3daf6f7496a466d7b58b08a05d653ffb927a3567) feat: add example25 (banking) and bump version to 2.6.2

## 2.6.1 — 2026-09-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.6.1) · [Compare v2.6.0…v2.6.1](https://github.com/cs1302uga/cs1302-tracer/compare/v2.6.0...v2.6.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Prevent a JDI cleanup deadlock when the target process terminates, allowing tracing jobs to finish
reliably.

### Commits

- [`ec5060a`](https://github.com/cs1302uga/cs1302-tracer/commit/ec5060a17734360986c4cf788d6269a3a1f5d065) fix: prevent JDI VM cleanup deadlock on target process termination

## 2.6.0 — 2026-09-11

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.6.0) · [Compare v2.5.0…v2.6.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.5.0...v2.6.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Avoid duplicate generic arguments in type labels and add an example covering the regression.

### Commits

- [`5d74838`](https://github.com/cs1302uga/cs1302-tracer/commit/5d74838b91f1be2e30d5d0e08dd332dd2e0e0544) chore: ignore .agents directory in .gitignore
- [`3f91416`](https://github.com/cs1302uga/cs1302-tracer/commit/3f914166b587d5b98df9898287025501a163ea44) feat: fix duplicate generic type arguments and add example24

## 2.5.0 — 2026-09-02

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.5.0) · [Compare v2.4.0…v2.5.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.4.0...v2.5.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Retain uncaught-exception stderr in traces and add an exception example so viewers can show the
failure output.

### Commits

- [`124a5b9`](https://github.com/cs1302uga/cs1302-tracer/commit/124a5b9c597a7422fbd5928785df860dec2094d7) feat: capture uncaught exception stderr in traces and add example23

## 2.4.0 — 2026-09-02

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.4.0) · [Compare v2.3.0…v2.4.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.3.0...v2.4.0)

### Breaking changes

CLI output formatting: trace JSON becomes compact by default. Add `--pretty` (or `-p`) to retain
indented output in scripts or saved examples; parsed JSON consumers keep the same structure.

### Non-breaking changes

Capture stdout/stderr at each trace step and expose explicit pretty-printing control.

### Commits

- [`a5c63fa`](https://github.com/cs1302uga/cs1302-tracer/commit/a5c63fa97d3d130d7f4b0851f001a62e5e95b869) feat: capture stdout/stderr at each step and add --pretty JSON option

## 2.3.0 — 2026-08-28

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.3.0) · [Compare v2.1.0…v2.3.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.1.0...v2.3.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Render reified generic arguments in object labels and add `--type-style=fqn|simple` (default `fqn`).
Existing three-argument serializer constructors remain available. Label text becomes more
informative without changing the enclosing JSON schema.

### Commits

- [`3dbec17`](https://github.com/cs1302uga/cs1302-tracer/commit/3dbec17483317c0a536f59c85f0647313547b902) feat: support reified generic types in object labels and add --type-style CLI option
- [`590e35e`](https://github.com/cs1302uga/cs1302-tracer/commit/590e35ea325efe7f867f2e98a848a95468977aff) build: bump version to 2.3.0

## 2.1.0 — 2026-08-28

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.1.0) · [Compare v2.0.0…v2.1.0](https://github.com/cs1302uga/cs1302-tracer/compare/v2.0.0...v2.1.0)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Improve AST-based generic type extraction and frame/field type recovery. Add the Maven wrapper and
align source formatting and Checkstyle rules.

### Commits

- [`5e71ea6`](https://github.com/cs1302uga/cs1302-tracer/commit/5e71ea6e9a2e1adc2f34d11baa4ce0be2c91c605) build: bump version to 2.0.1 and add maven wrapper
- [`c6a2632`](https://github.com/cs1302uga/cs1302-tracer/commit/c6a2632b50fbdf1fd881b11f310f0747666d3f26) feat: add AST generic type extraction and resolve Checkstyle closing brace rules
- [`f6c6bb9`](https://github.com/cs1302uga/cs1302-tracer/commit/f6c6bb9d6f2734b08d7a1559649bc2d7e01ffa92) build: bump version to 2.1.0

## 2.0.0 — 2026-08-27

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v2.0.0) · [Compare v1.0.8…v2.0.0](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.8...v2.0.0)

### Breaking changes

Java API: compilation, snapshot, and serialization models are reorganized, including dedicated
`model.pytutor` and `model.modern` packages and typed serializer results. Recompile integrations and
migrate model imports and serializer calls using the tagged source. Consumers choosing
`--format=modern` must implement its separate object-graph schema; it is not interchangeable with
Python Tutor JSON.

### Non-breaking changes

Add modern JSON, multi-file/package discovery, delimited source streams, chronological
`--all-breakpoints` tracing, source-path metadata, generic type recovery, lambda reconstruction, and
finality metadata. Include a documented example curriculum, distribution archives, and stronger
automated validation.

### Commits

- [`ca164ef`](https://github.com/cs1302uga/cs1302-tracer/commit/ca164ef674238cdeb8be07a8f5bec51c89759718) Use `google-java-format` to format files
- [`c287fd1`](https://github.com/cs1302uga/cs1302-tracer/commit/c287fd1cfb7ed99f4ffc040df525bcd90dcdb3da) Add final information into serialized trace
- [`fd47729`](https://github.com/cs1302uga/cs1302-tracer/commit/fd47729eb5cecaa3c3cb4149a06be0a8ead10d99) Add support for lambda reconstruction for statics and method variables
- [`2ee271f`](https://github.com/cs1302uga/cs1302-tracer/commit/2ee271fc94cc7bd5ff9b36cc5fd91686148654bc) Make tab width 2 spaces in editorconfig
- [`1b75fde`](https://github.com/cs1302uga/cs1302-tracer/commit/1b75fded9de72ca0057c6a2e315f657479ee2b28) Add some basic black-box testing for cs1302-tracer commands
- [`622ff9d`](https://github.com/cs1302uga/cs1302-tracer/commit/622ff9d7aece658ecc5fa863ca09282d9b3b99c6) Update some documentation
- [`91776da`](https://github.com/cs1302uga/cs1302-tracer/commit/91776da6883b3095998f33bfbbde6e8fc1e48063) Add some basic, helpful git hooks for others to use
- [`7661f30`](https://github.com/cs1302uga/cs1302-tracer/commit/7661f30f7ffb845e719e4d732608ae0f0cd2f2af) Clarify lambda limitations
- [`5ffe067`](https://github.com/cs1302uga/cs1302-tracer/commit/5ffe067820126ebc43034fdbcf7024227f1b6636) Delete program files after test instead of waiting for JVM exit
- [`1542fb2`](https://github.com/cs1302uga/cs1302-tracer/commit/1542fb2357d2f9d9a412df93d2ac152ec4fd946e) Improve some documentation/comments
- [`40f34d1`](https://github.com/cs1302uga/cs1302-tracer/commit/40f34d15ae42c811a8b37d3221ea9c6b1c71cd15) feat: modernize tracer with modern format, multi-file packages, reified generics, and textbook examples

## 1.0.8 — 2025-11-09

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.8) · [Compare v1.0.7…v1.0.8](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.7...v1.0.8)

### Breaking changes

JSON: replace `ordered_globals_types`, `ordered_varnames_types`, and `heap_types` lookups with
`globals_attrs`, `locals_attrs`, and `heap_attrs`. Java API: field records now carry finality, and
tracing requires parsed source and returns lists of snapshots per breakpoint. Supply a
`CompilationUnit`, handle each list of hits, and update direct field-record construction.

### Non-breaking changes

Add `--accumulate-breakpoints` to retain every hit and detect declarations marked `final`.

### Commits

- [`249149f`](https://github.com/cs1302uga/cs1302-tracer/commit/249149f8aeffc2141ebcb7b14da57028a7092eb5) Add option to save a trace each time a breakpoint is hit
- [`2b2d37a`](https://github.com/cs1302uga/cs1302-tracer/commit/2b2d37a9d9d78ee4612bb23b887718999bc812fd) Add ability to detect when fields are declared final
- [`9b4d028`](https://github.com/cs1302uga/cs1302-tracer/commit/9b4d028d2c0d5e1f213886a3c195eb6533426bc9) Place type information under new location in serialization
- [`a73348d`](https://github.com/cs1302uga/cs1302-tracer/commit/a73348d90389a2e69b3a33aafb68e4c735d3c636) bumped version

## 1.0.7 — 2025-10-17

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.7) · [Compare v1.0.6…v1.0.7](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.6...v1.0.7)

### Breaking changes

CLI: tracing is now the explicit `trace` subcommand. Insert `trace` before trace options in existing
commands, for example `java -jar tracer.jar trace -i Main.java`.

### Non-breaking changes

Improve command help wording and separate common command input handling.

### Commits

- [`a56359b`](https://github.com/cs1302uga/cs1302-tracer/commit/a56359ba7e73c45c9dffbb63eb41dc856d363d55) Move trace into its own subcommand
- [`c61f049`](https://github.com/cs1302uga/cs1302-tracer/commit/c61f0499f115b824848e5ee000015b0af75f73f3) Rewrite command help messages in sentence case
- [`a92f3f4`](https://github.com/cs1302uga/cs1302-tracer/commit/a92f3f43448522346ac00afd301c613f01cb8bab) Bump version for release

## 1.0.6 — 2025-10-10

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.6) · [Compare v1.0.5…v1.0.6](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.5...v1.0.6)

### Breaking changes

CLI: Picocli replaces the earlier option parser. Replace `--breakpoint` with `--breakpoints`,
breakpoint-listing flags with `list-breakpoints` (and `--json`), and `--show-licenses` with
`show-licenses`. The former `--output` option is absent; redirect stdout to save a trace. Review
subcommand help when migrating scripts.

### Non-breaking changes

Add list type information to traces, contextual CLI help, version/verbose options, and editor
configuration.

### Commits

- [`ea22772`](https://github.com/cs1302uga/cs1302-tracer/commit/ea227721c8c0d9ed2659de159582a3aa9059529d) Add list types to traces
- [`d46f10c`](https://github.com/cs1302uga/cs1302-tracer/commit/d46f10c1787eedf76fabc0a692043b4bd72a172d) Move to new picocli-based command line
- [`55cff37`](https://github.com/cs1302uga/cs1302-tracer/commit/55cff374a3c0e0db400a3b2aae4dbec73426592f) Add simple editorconfig
- [`049a250`](https://github.com/cs1302uga/cs1302-tracer/commit/049a25057b3bfee76b132eb569324fe8404cfbde) Update pom.xml for new version

## 1.0.5 — 2025-10-04

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.5) · [Compare v1.0.4…v1.0.5](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.4...v1.0.5)

### Breaking changes

Java API: serialization moves from the static `PyTutorSerializer.serialize(source, snapshot,
flags...)` call to a configured serializer instance. Construct `PyTutorSerializer(removeMainArgs,
inlineStrings, removeMethodThis)` and call its instance method; snapshot/field records also gain
type and output information.

### Non-breaking changes

Capture stdout/stderr and instance-method `this`; expose field type metadata, correct stack ordering
and serializer option ordering, remove breakpoint-listing debug output, and use the special string
label `___NO_LABEL!___`. Consumers should tolerate the added trace metadata.

### Commits

- [`3e4d155`](https://github.com/cs1302uga/cs1302-tracer/commit/3e4d155ad0b6155de430bb2b864586cc89f2d8a2) Code cleanup: add Javadoc comments, bring in line with check1302
- [`fe55896`](https://github.com/cs1302uga/cs1302-tracer/commit/fe558966aa2f2fe4aad1fa4d357604c9559051d9) Keep track of field types for future use
- [`a6ca349`](https://github.com/cs1302uga/cs1302-tracer/commit/a6ca3496c5b9677508ddd7daddee7c530c0c818f) Fix incorrect ordering of stack frames in snapshot
- [`d03c2bf`](https://github.com/cs1302uga/cs1302-tracer/commit/d03c2bf3bcb8a3daa2d6a7a1feb9ac9773085962) Add `this` to traced frame variables when in non-static/native methods
- [`7b8080a`](https://github.com/cs1302uga/cs1302-tracer/commit/7b8080abdf1eb8a150e3d8c2f6a4ff0259745389) Refactor how options are passed to serializer, add `this` toggle
- [`945dfb0`](https://github.com/cs1302uga/cs1302-tracer/commit/945dfb0f18555939399bdc28a352a0f08cf8735c) Add stdout/stderr collection to trace snapshots
- [`e2ef00d`](https://github.com/cs1302uga/cs1302-tracer/commit/e2ef00db8ed8a1eb45d433e25bf3713e948a2086) Add special `___NO_LABEL!___` label to string instances when serializing
- [`dd08e83`](https://github.com/cs1302uga/cs1302-tracer/commit/dd08e83cd7529640b1ca15ba0f2cdb93b0876f34) Expose type information in PythonTutor serialization
- [`bf8a392`](https://github.com/cs1302uga/cs1302-tracer/commit/bf8a392f0c5c380de910a9adcba95cd744c69424) Track type information with method `this` and put it with other locals
- [`c014844`](https://github.com/cs1302uga/cs1302-tracer/commit/c0148442c078bb2eab0982fe272590180efaa0ba) Fix incorrect option order in PyTutorSerializer constructor call
- [`110bad7`](https://github.com/cs1302uga/cs1302-tracer/commit/110bad713b317ee8907fc9e905168302fc099ee3) Update DebugTraceHelper.java
- [`1d0c090`](https://github.com/cs1302uga/cs1302-tracer/commit/1d0c090c5a0740fa5c58f0e4dfa149df6fb7679d) Update pom.xml

## 1.0.4 — 2025-08-18

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.4) · [Compare v1.0.3…v1.0.4](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.3...v1.0.4)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Add machine-readable breakpoint listing through `--list-available-breakpoints-json`, alongside the
existing console listing.

### Commits

- [`b06d5a5`](https://github.com/cs1302uga/cs1302-tracer/commit/b06d5a51e541d637270650c3e4bb6e19c9f65ff8) can now list breakpoints using JSON
- [`13b8749`](https://github.com/cs1302uga/cs1302-tracer/commit/13b87493006d83228964f29b19f89bde29675c26) bumped patch version
- [`f18cf76`](https://github.com/cs1302uga/cs1302-tracer/commit/f18cf76e0f8973416aef84550a0383d31c75ec0a) bumped patch version

## 1.0.3 — 2025-08-16

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.3) · [Compare v1.0.2…v1.0.3](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.2...v1.0.3)

### Breaking changes

JSON: finite floating-point values now use `NUMBER-LITERAL` strings instead of ordinary JSON
numbers; special double values retain their tagged handling. Update custom numeric decoders to
support these representations.

### Non-breaking changes

Improve float/double fidelity and reorganize source reading and serialization.

### Commits

- [`01366b6`](https://github.com/cs1302uga/cs1302-tracer/commit/01366b662014c9025a89ac5b6bc5333b6df5249f) fixed float and double values; refactored other places

## 1.0.2 — 2025-08-08

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.2) · [Compare v1.0.1…v1.0.2](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.1...v1.0.2)

### Breaking changes

JSON: characters now use Python Tutor `CHAR-LITERAL` values. Consumers that treated characters as
ordinary primitives must decode this tagged representation.

### Non-breaking changes

Correct Java character rendering in Python Tutor output.

### Commits

- [`c5f940e`](https://github.com/cs1302uga/cs1302-tracer/commit/c5f940e9d1cafb6431fb22bc5ea92946c0423833) Serialize chars as CHAR-LITERAL for OPT
- [`c043f0e`](https://github.com/cs1302uga/cs1302-tracer/commit/c043f0e44cc47fa0c647db1e06bd9d609e348162) bump patch version after char literal fix

## 1.0.1 — 2025-08-07

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.1) · [Compare v1.0.0…v1.0.1](https://github.com/cs1302uga/cs1302-tracer/compare/v1.0.0...v1.0.1)

### Breaking changes

No breaking changes identified.

### Non-breaking changes

Preserve null elements in traced arrays instead of dropping them, so array positions remain
accurate.

### Commits

- [`383c2e4`](https://github.com/cs1302uga/cs1302-tracer/commit/383c2e43cac8da9773209d2907d2c50b4371e6ee) Update TraceValue.java
- [`e8c22ef`](https://github.com/cs1302uga/cs1302-tracer/commit/e8c22efc651a3f758b133ada3d9d1048b1a61c88) bumped minor version

## 1.0.0 — 2025-08-01

[Release](https://github.com/cs1302uga/cs1302-tracer/releases/tag/v1.0.0) · [Initial history through v1.0.0](https://github.com/cs1302uga/cs1302-tracer/commits/v1.0.0)

### Breaking changes

Initial release; there is no earlier published compatibility baseline.

### Non-breaking changes

Initial release: compile Java source, discover breakpoints, capture stack/static/heap state, and
emit Python Tutor JSON. Supports selected breakpoints, optional inline strings and main arguments,
dependency license display, and JSON-library serialization.

### Commits

- [`cdfb6f2`](https://github.com/cs1302uga/cs1302-tracer/commit/cdfb6f29aceae5002914f7db8a1ec9c43ef6491f) Initial commit for new trace generator
- [`ab503e2`](https://github.com/cs1302uga/cs1302-tracer/commit/ab503e256321892b2f908dfa4065cc4e923d29af) Refactor compilation code into its own helper class
- [`db91ef9`](https://github.com/cs1302uga/cs1302-tracer/commit/db91ef9f4df39c7b869068afe15a6fddbe5c3584) Add basic tracer
- [`f5f5d8f`](https://github.com/cs1302uga/cs1302-tracer/commit/f5f5d8f4e781c7166a2abbd77dc44c50bf618fd1) Add breakpoint option to CLI arguments
- [`88fb909`](https://github.com/cs1302uga/cs1302-tracer/commit/88fb9093b44158f7221ed6df8ab623a83d2d2b4b) Add basic compilation and running instructions to README
- [`4c26a9a`](https://github.com/cs1302uga/cs1302-tracer/commit/4c26a9a2c4511734d482602b9d9cfdb88f7974b7) Take a snapshot at main exit if no snapshots were made before then
- [`2168649`](https://github.com/cs1302uga/cs1302-tracer/commit/2168649b912169026b57477706005cdf272dba19) Add option to list available breakpoints
- [`5eb9d40`](https://github.com/cs1302uga/cs1302-tracer/commit/5eb9d40a671d720bd029e7fca35ff379124916a9) First pass at terminal composite types
- [`de1eca0`](https://github.com/cs1302uga/cs1302-tracer/commit/de1eca08825dadb8227c64cf7e5f6aa0f65c91c5) Major refactor of trace value parsing
- [`1801715`](https://github.com/cs1302uga/cs1302-tracer/commit/18017150e2c803cfbedcc7813705265b5209e52e) Initial pass at OPT trace serialization
- [`7e6599d`](https://github.com/cs1302uga/cs1302-tracer/commit/7e6599db66f756e66fb9bcc91c6a50175664f3f5) Add option for inlining Strings
- [`960742d`](https://github.com/cs1302uga/cs1302-tracer/commit/960742d6fc753629b552bc170ebbfa8023ec3033) Use a proper JSON library instead of hand-making JSON strings
- [`4ef4c11`](https://github.com/cs1302uga/cs1302-tracer/commit/4ef4c11364197b8f8dcf30ea703e503a3e1f4506) Only highlight top-level stack frames
- [`e5c4354`](https://github.com/cs1302uga/cs1302-tracer/commit/e5c4354dfd3652079ed03a4dbf4dd6d44a49774a) Flatten code-tracer to project root
- [`0c86d6a`](https://github.com/cs1302uga/cs1302-tracer/commit/0c86d6ab46665e6b82bc082f2ee1334b0610582d) Add GitHub build action
- [`b543ed4`](https://github.com/cs1302uga/cs1302-tracer/commit/b543ed41481bfeb4a71e37846d231a3678439396) Add option to display dependency licenses
- [`841ed29`](https://github.com/cs1302uga/cs1302-tracer/commit/841ed296c38147cc8fb0eeec6f25c15bf30ffb57) Add GitHub link and initial version info to pom
- [`db3b7e1`](https://github.com/cs1302uga/cs1302-tracer/commit/db3b7e1e1be4b60c5a6c9b25f4d8b73fd8d4ed1a) Add support for outputting multiple breakpoint snapshots
- [`97935e9`](https://github.com/cs1302uga/cs1302-tracer/commit/97935e960479b3ef250929f9230eeb83a3ba7f91) Fix crash when encountering a null value in an array reference
- [`30da2d2`](https://github.com/cs1302uga/cs1302-tracer/commit/30da2d2eb858b0da7d2cf33af590724e2991babe) Use an instance with a single unnamed field when rendering strings on the heap
- [`a7e3670`](https://github.com/cs1302uga/cs1302-tracer/commit/a7e3670a29a04b97f6b08c9c72bd0e47040a178a) Don't serialize main's args argument
- [`93712b8`](https://github.com/cs1302uga/cs1302-tracer/commit/93712b84f451b0b0033f80af37931e314ae514e9) Don't embed non-primitives directly into statics
- [`a620564`](https://github.com/cs1302uga/cs1302-tracer/commit/a620564bf01d8bcf8756ba43e562f083b4a91d27) Improve project documentation
- [`29c7172`](https://github.com/cs1302uga/cs1302-tracer/commit/29c71725b4fee472e3097ffa009cbce82c6e9785) Stub out the fields of Java builtin types
- [`7631a69`](https://github.com/cs1302uga/cs1302-tracer/commit/7631a695bd47df27651db2bc004f0e6d9544deb1) Check parameters for String's FQN when identifying main
- [`9185836`](https://github.com/cs1302uga/cs1302-tracer/commit/91858367095e2d43da4f34e0d289781616d9f60c) Add toggle for removing main's args parameter
