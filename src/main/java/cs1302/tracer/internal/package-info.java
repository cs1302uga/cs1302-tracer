/**
 * Command-line entry points and source preparation for Java execution tracing.
 *
 * <p>{@link cs1302.tracer.internal.App} routes tracing, batch processing, breakpoint discovery, and license commands.
 * {@link cs1302.tracer.internal.CliEnvironment} validates the CLI's selected JDK before command dispatch;
 * {@link cs1302.tracer.internal.CliBootstrap} diagnoses unsupported runtimes before loading Java 21 classes.
 * This preflight does not apply to supported tracing API calls. Version options use Picocli color controls
 * and report packaged build provenance and the OS/JVM running the CLI. The {@code trace} command reads its
 * {@code --stdin-file} as strict UTF-8 and keeps a byte-order mark. An unusable file becomes a source-phase job
 * failure in a result envelope, or one stderr line without an envelope, rather than an uncaught exception.
 * {@link cs1302.tracer.internal.SourcePreparation} owns compiled guest classes and the source evidence used to
 * interpret runtime values, plus one prepared class path. Close it when the trace job finishes to release
 * compiled output, then its dependency owner, which closes archive readers before removing owned copies.</p>
 *
 * <p>{@link cs1302.tracer.internal.CompilationHelper.ParsedSources} correlates compiler-owned parsed files with
 * {@link cs1302.tracer.internal.SubmittedSources}, an immutable description of submitted text and logical/debug
 * source identities. The description survives preparation cleanup; its metadata projection preserves deferred
 * rendering validation. Breakpoint listing uses its logical paths and existing debug-line matching rules.
 * Resolver-equipped ASTs and neighboring evidence remain with source preparation and analysis.
 * When JavaParser rejects submitted source, parsing reports javac's syntax errors for every submitted file,
 * or, when javac's parser accepts the files, each JavaParser problem by path, line, and column.
 * Because compilation and execution use the class path rather than a module path, any {@code module-info.java}
 * submitted in a bundle or present under a discovered source root is skipped during compilation and reported as a
 * non-fatal compilation diagnostic. Compilation passes {@code -Xprefer:source} so sources on the source path always
 * take precedence over newer class files on the class path. Explicit {@code --source-path} directories override
 * automatic source-root inference for {@code trace} and {@code list-breakpoints}, and single undelimited
 * default-package {@code --input} files fall back to their parent directory. Across all neighboring-discovery modes,
 * source preparation parses only submitted sources and the extra source files that {@code javac} actually compiled,
 * sharing one symbol solver per job.</p>
 *
 * <p>{@link cs1302.tracer.internal.SourceDelimiters} recognizes the shared source-stream grammar.
 * {@link cs1302.tracer.internal.SourceNames} supplies source-name inference to compilation and the supported
 * source-bundle builder, preserving the stricter public-type requirement for legacy undelimited input.
 * {@link cs1302.tracer.internal.SourceGlob} owns portable path-pattern syntax and matching;
 * {@link cs1302.tracer.internal.FileSelection} shares traversal, link policy, and ordering through named source
 * and dependency operations, preserving each operation's selected path identity.
 * Bulk captures commit atomically through the source-bundle builder after all selected files validate.
 * Bundle framing and captured-file ownership remain with {@link cs1302.tracer.api.SourceBundle}; compilation
 * retains destination validation and temporary-file ownership.</p>
 *
 * <p>Binary dependency preparation lives in {@code cs1302.tracer.internal.classpath}. It shares portable
 * file selection with source collection but owns manifest traversal, copy, and duplicate policies.
 * Binary dependencies do not broaden source discovery or add library source-line breakpoints.</p>
 */
package cs1302.tracer.internal;
