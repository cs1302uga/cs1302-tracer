package cs1302.tracer.internal;

import org.apiguardian.api.API;

import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.internal.classpath.BinaryTypeSolver;
import cs1302.tracer.internal.classpath.PreparedClassPath;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Owns compiled classes, source evidence, prepared dependencies, and archive views for a trace.
 *
 * @param compilation Compiled program owned by this preparation.
 * @param units Source evidence used to interpret runtime values.
 * @param dependencies Prepared dependency files owned by this job.
 * @param submitted Detached submitted text and identities, valid after preparation closes.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public record SourcePreparation(CompilationHelper.CompilationResult compilation, List<CompilationUnit> units,
        PreparedClassPath dependencies, SubmittedSources submitted)
        implements AutoCloseable {

    /** Explicit source discovery policy. */
    @API(status = API.Status.INTERNAL, since = "4.0.0")
    public enum Discovery {

        /** Only submitted sources contribute evidence. */
        SUBMITTED_ONLY,
        /** Only submitted sources contribute evidence, resolved against their compiled source directory. */
        SUBMITTED_OR_COMPILED,
        /** Include neighboring source evidence. */
        NEIGHBORS,
        /** Include neighbors, using compiled source files when no original root exists. */
        NEIGHBORS_OR_COMPILED

    } // Discovery

    /** Creates a preparation with an unmodifiable list copy; mutable compilation units remain shared. */
    public SourcePreparation {
        units = List.copyOf(units);
        Objects.requireNonNull(submitted, "submitted");
    } // SourcePreparation

    /**
     * Constructs a preparation without additional binary resources.
     * @param compilation Owned compiled program.
     * @param units Source evidence.
     * @param submitted Detached submitted-source description.
     */
    public SourcePreparation(CompilationHelper.CompilationResult compilation, List<CompilationUnit> units,
            SubmittedSources submitted) {
        this(compilation, units, null, submitted);
    } // SourcePreparation

    /**
     * Prepares a submitted program and transfers ownership of its temporary files.
     *
     * @param source Submitted source text.
     * @param inputPath Optional original source path.
     * @param discovery Source discovery policy.
     * @return Owned compiled program and source evidence.
     * @throws IOException On compilation I/O failure.
     */
    public static SourcePreparation prepare(String source, Optional<Path> inputPath, Discovery discovery)
            throws IOException {
        return prepare(source, inputPath, discovery, TraceClassPath.empty());
    } // prepare

    /**
     * Prepares sources and binary dependencies for one job.
     * @param source Submitted source text.
     * @param inputPath Original source location, which also names undelimited source in parse failures.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @return Owned preparation.
     * @throws IOException On dependency or compilation I/O failure.
     * @throws IllegalArgumentException If source cannot be parsed or compiled; see
     *     {@link CompilationHelper#parseSources(String, Optional)}.
     */
    public static SourcePreparation prepare(String source, Optional<Path> inputPath, Discovery discovery,
            TraceClassPath classPath) throws IOException {
        return prepare(source, inputPath, discovery, classPath, List.of());
    } // prepare

    /**
     * Prepares sources, explicit source roots, and binary dependencies for one job.
     * @param source Submitted source text.
     * @param inputPath Original source location, which also names undelimited source in parse failures.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @param explicitSourceRoots Explicit source directories overriding automatic inference; empty infers normally.
     * @return Owned preparation.
     * @throws IOException On dependency, source-root, or compilation I/O failure.
     * @throws IllegalArgumentException If source cannot be parsed or compiled, or explicit roots are combined with
     *     submitted-only discovery.
     */
    public static SourcePreparation prepare(String source, Optional<Path> inputPath, Discovery discovery,
            TraceClassPath classPath, List<Path> explicitSourceRoots) throws IOException {
        return prepare(source, inputPath, discovery, classPath, explicitSourceRoots, List.of());
    } // prepare

    /**
     * Prepares sources, explicit source roots, and binary dependencies with optional caller-typed entry labels.
     * @param source Submitted source text.
     * @param inputPath Original source location, which also names undelimited source in parse failures.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @param explicitSourceRoots Explicit source directories overriding automatic inference; empty infers normally.
     * @param classPathLabels Optional caller-supplied entry labels aligned with {@code classPath.entries()}.
     * @return Owned preparation.
     * @throws IOException On dependency, source-root, or compilation I/O failure.
     * @throws IllegalArgumentException If source cannot be parsed or compiled, or explicit roots are combined with
     *     submitted-only discovery.
     */
    public static SourcePreparation prepare(String source, Optional<Path> inputPath, Discovery discovery,
            TraceClassPath classPath, List<Path> explicitSourceRoots, List<String> classPathLabels)
            throws IOException {
        Objects.requireNonNull(explicitSourceRoots, "explicitSourceRoots");
        PreparedClassPath dependencies = PreparedClassPath.prepare(classPath, classPathLabels);
        try {
            return prepareSource(CompilationHelper.parseSources(source, inputPath), inputPath, discovery,
                    dependencies, explicitSourceRoots);
        } catch (IOException | RuntimeException | Error failure) {
            closeAfterFailure(dependencies, failure);
            throw failure;
        } // try
    } // prepare

    /**
     * Prepares sources already parsed by a caller whose source errors precede dependency preparation.
     * @param sources Correlated parse result, without debug-path ambiguity validation.
     * @param inputPath Original source location.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @return Owned compilation and detached submitted-source description.
     * @throws IOException On dependency or compilation I/O failure.
     */
    public static SourcePreparation prepareParsed(CompilationHelper.ParsedSources sources, Optional<Path> inputPath,
            Discovery discovery, TraceClassPath classPath) throws IOException {
        return prepareParsed(sources, inputPath, discovery, classPath, List.of());
    } // prepareParsed

    /**
     * Prepares sources already parsed by a caller, with optional explicit source directories.
     * @param sources Correlated parse result, without debug-path ambiguity validation.
     * @param inputPath Original source location.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @param explicitSourceRoots Explicit source directories overriding automatic inference; empty infers normally.
     * @return Owned compilation and detached submitted-source description.
     * @throws IOException On dependency, source-root, or compilation I/O failure.
     */
    public static SourcePreparation prepareParsed(CompilationHelper.ParsedSources sources, Optional<Path> inputPath,
            Discovery discovery, TraceClassPath classPath, List<Path> explicitSourceRoots) throws IOException {
        return prepareParsed(sources, inputPath, discovery, classPath, explicitSourceRoots, List.of());
    } // prepareParsed

    /**
     * Prepares sources already parsed by a caller, with optional explicit source directories and entry labels.
     * @param sources Correlated parse result, without debug-path ambiguity validation.
     * @param inputPath Original source location.
     * @param discovery Permitted source evidence.
     * @param classPath Deferred dependency configuration.
     * @param explicitSourceRoots Explicit source directories overriding inference, or empty.
     * @param classPathLabels Optional caller-supplied entry labels aligned with {@code classPath.entries()}.
     * @return Owned compilation and detached submitted-source description.
     * @throws IOException On dependency, source-root, or compilation I/O failure.
     */
    public static SourcePreparation prepareParsed(CompilationHelper.ParsedSources sources, Optional<Path> inputPath,
            Discovery discovery, TraceClassPath classPath, List<Path> explicitSourceRoots,
            List<String> classPathLabels) throws IOException {
        Objects.requireNonNull(explicitSourceRoots, "explicitSourceRoots");
        PreparedClassPath dependencies = PreparedClassPath.prepare(classPath, classPathLabels);
        try {
            return prepareSource(sources, inputPath, discovery, dependencies, explicitSourceRoots);
        } catch (IOException | RuntimeException | Error failure) {
            closeAfterFailure(dependencies, failure);
            throw failure;
        } // try
    } // prepareParsed

    /**
     * Compiles and analyzes after dependency preparation has succeeded.
     * @param parsed Correlated parsed submitted files and detached identities.
     * @param inputPath Original source location.
     * @param discovery Source discovery policy.
     * @param dependencies Resolved dependency ownership.
     * @param explicitSourceRoots Explicit source directories overriding inference, or empty.
     * @return Complete preparation.
     * @throws IOException On source-root validation or compilation failure.
     */
    private static SourcePreparation prepareSource(CompilationHelper.ParsedSources parsed, Optional<Path> inputPath,
            Discovery discovery, PreparedClassPath dependencies, List<Path> explicitSourceRoots) throws IOException {
        List<CompilationHelper.SourceFile> sources = parsed.files();
        boolean allowsNeighbors = discovery == Discovery.NEIGHBORS || discovery == Discovery.NEIGHBORS_OR_COMPILED;
        List<Path> roots;
        boolean defaultPackageFallback = false;
        if (!explicitSourceRoots.isEmpty()) {
            if (!allowsNeighbors) {
                throw new IllegalArgumentException("Explicit source roots require neighboring-source discovery");
            } // if
            roots = validateExplicitSourceRoots(explicitSourceRoots);
        } else if (allowsNeighbors) {
            CompilationUnit entryAst = CompilationHelper.findEntryPoint(sources).ast();
            boolean defaultPackage = entryAst.getPackageDeclaration().isEmpty();
            if (defaultPackage && parsed.isDelimited()) {
                roots = List.of();
            } else {
                roots = CompilationHelper.findSourceRoot(entryAst, inputPath).map(List::of).orElse(List.of());
                defaultPackageFallback = defaultPackage;
            } // if
        } else {
            roots = List.of();
        } // if
        boolean compiledOnly = defaultPackageFallback;
        Set<Path> compiledSources = new LinkedHashSet<>();
        return CompilationHelper.compile(sources, roots, dependencies, compiledSources, compiled -> {
            List<Path> analysisRoots = new ArrayList<>();
            if (!dependencies.entries().isEmpty() || compiledOnly) {
                analysisRoots.add(compiled.classPath());
                analysisRoots.addAll(dependencies.binaryRoots());
            } // if
            List<Path> parserRoots = compiledOnly
                    ? List.of(compiled.classPath())
                    : (discovery == Discovery.SUBMITTED_OR_COMPILED
                            || discovery == Discovery.NEIGHBORS_OR_COMPILED) && roots.isEmpty()
                            ? List.of(compiled.classPath()) : roots;
            return new SourcePreparation(compiled,
                    discoverAllCompilationUnits(sources, roots, parserRoots, analysisRoots, compiledSources),
                    dependencies, parsed.submitted());
        });
    } // prepareSource

    /**
     * Validates that every explicit source-path entry exists and is a directory, deduplicating in encounter order.
     * @param explicitSourceRoots Caller-supplied source directories.
     * @return Normalized, deduplicated source directories.
     * @throws IOException If an entry does not exist or is not a directory.
     */
    private static List<Path> validateExplicitSourceRoots(List<Path> explicitSourceRoots) throws IOException {
        Set<Path> normalized = new LinkedHashSet<>();
        for (Path root : explicitSourceRoots) {
            Path abs = Objects.requireNonNull(root, "sourceRoot").toAbsolutePath().normalize();
            if (!Files.exists(abs)) {
                throw new NoSuchFileException(root.toString(), null, "Source path directory does not exist");
            } // if
            if (!Files.isDirectory(abs)) {
                throw new NotDirectoryException(root + ": Source path entry is not a directory");
            } // if
            normalized.add(abs);
        } // for
        return List.copyOf(normalized);
    } // validateExplicitSourceRoots

    /**
     * Releases an incompletely prepared resource while retaining the primary failure.
     * @param resource Resource to release.
     * @param failure Original failure.
     */
    static void closeAfterFailure(AutoCloseable resource, Throwable failure) {
        try {
            resource.close();
        } catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
        } // try
    } // closeAfterFailure

    /** Shared type-resolution context reused across all compilation units discovered for one job. */
    private record ParserContext(com.github.javaparser.JavaParser parser, CombinedTypeSolver combinedTypeSolver,
            BinaryTypeSolver binaryTypes) {

        /**
         * Creates a reusable parser and symbol solver for the given source and binary roots.
         * @param sourceRoots Ordered source evidence roots.
         * @param binaryRoots Ordered binary directories.
         * @return Reusable parser context.
         */
        private static ParserContext create(List<Path> sourceRoots, List<Path> binaryRoots) {
            CombinedTypeSolver combinedTypeSolver = new CombinedTypeSolver();
            combinedTypeSolver.add(new ReflectionTypeSolver());
            BinaryTypeSolver binaryTypes = new BinaryTypeSolver(binaryRoots);
            if (!binaryRoots.isEmpty()) {
                combinedTypeSolver.add(binaryTypes);
            } // if
            for (Path sr : sourceRoots) {
                combinedTypeSolver.add(new JavaParserTypeSolver(sr));
            } // for
            JavaSymbolSolver symbolSolver = new JavaSymbolSolver(combinedTypeSolver);
            ParserConfiguration config = new ParserConfiguration().setSymbolResolver(symbolSolver)
                    .setLanguageLevel(LanguageLevel.CURRENT);
            return new ParserContext(new com.github.javaparser.JavaParser(config), combinedTypeSolver, binaryTypes);
        } // create

        /**
         * Parses one source unit and attaches the shared type solvers.
         * @param source Java source text.
         * @return Parsed compilation unit.
         * @throws IllegalArgumentException If JavaParser reports syntax problems.
         */
        private CompilationUnit parse(String source) {
            ParseResult<CompilationUnit> result = this.parser.parse(source);
            if (!result.isSuccessful()) {
                throw new IllegalArgumentException("Failed to parse Java source with symbol solver");
            } // if
            CompilationUnit unit = result.getResult().get();
            unit.setData(cs1302.tracer.internal.trace.AstTypeResolver.TYPE_SOLVER, this.combinedTypeSolver);
            unit.setData(cs1302.tracer.internal.trace.AstTypeResolver.BINARY_TYPES, this.binaryTypes);
            return unit;
        } // parse

    } // ParserContext

    /**
     * Parse the given Java source code string with ordered source roots for type resolution.
     *
     * @param source The Java source code to parse.
     * @param sourceRoots Ordered root directories where source files for the program are located.
     * @return The parsed Java source code.
     * @throws IllegalArgumentException If parsing failed.
     */
    public static CompilationUnit parseSource(String source, List<Path> sourceRoots) {
        return ParserContext.create(sourceRoots, List.of()).parse(source);
    } // parseSource

    /**
     * Discovers and parses all compilation units in the source files and source roots.
     *
     * @param sourceFiles Input source files.
     * @param sourceRoots Ordered source root paths.
     * @param parserSourceRoots Ordered parser type resolution paths.
     * @return List of parsed CompilationUnits.
     */
    public static List<CompilationUnit> discoverAllCompilationUnits(List<CompilationHelper.SourceFile> sourceFiles,
            List<Path> sourceRoots, List<Path> parserSourceRoots) {
        return discoverAllCompilationUnits(sourceFiles, sourceRoots, parserSourceRoots, List.of(), null);
    } // discoverAllCompilationUnits

    /**
     * Discovers source evidence against the prepared binary directories.
     * @param sourceFiles Submitted sources.
     * @param sourceRoots Ordered neighboring-source roots.
     * @param parserSourceRoots Ordered source resolution roots.
     * @param binaryRoots Version-selected binary directories.
     * @param compiledSources When non-null, parse only these javac-compiled files instead of walking
     *     {@code sourceRoots}.
     * @return Source evidence.
     */
    private static List<CompilationUnit> discoverAllCompilationUnits(List<CompilationHelper.SourceFile> sourceFiles,
            List<Path> sourceRoots, List<Path> parserSourceRoots, List<Path> binaryRoots, Set<Path> compiledSources) {
        ParserContext context = ParserContext.create(parserSourceRoots, binaryRoots);
        List<CompilationUnit> allCus = new ArrayList<>();
        Set<String> parsedPaths = new HashSet<>();
        for (CompilationHelper.SourceFile sf : sourceFiles) {
            allCus.add(context.parse(sf.content()));
            parsedPaths.add(sf.relativePath().replace('\\', '/'));
        } // for
        List<Path> discovered = new ArrayList<>();
        if (compiledSources != null) {
            discovered.addAll(compiledSources);
        } else {
            for (Path sourceRoot : sourceRoots) {
                try (Stream<Path> stream = Files.walk(sourceRoot)) {
                    for (Path p : stream.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p))
                            .toList()) {
                        String rel = sourceRoot.relativize(p).toString().replace('\\', '/');
                        if (!parsedPaths.contains(rel)) {
                            discovered.add(p);
                            parsedPaths.add(rel);
                        } // if
                    } // for
                } catch (Exception ignored) {
                    // ignore file discovery errors
                } // try
            } // for
        } // if
        for (Path p : discovered) {
            try {
                allCus.add(context.parse(Files.readString(p)));
            } catch (Exception ignored) {
                // ignore parse errors on unreferenced files
            } // try
        } // for
        return allCus;
    } // discoverAllCompilationUnits

    /** Releases the compiled files after tracing has finished. */
    @Override
    public void close() {
        try (this.dependencies) {
            this.compilation.close();
        } catch (IOException failure) {
            throw new UncheckedIOException("Unable to clean binary dependencies", failure);
        } // try
    } // close

} // SourcePreparation
