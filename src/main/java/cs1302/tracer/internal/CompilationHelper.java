package cs1302.tracer.internal;

import org.apiguardian.api.API;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.internal.classpath.PreparedClassPath;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.JavaFileObject.Kind;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * A collection of methods that are used to compile a Java program.
 *
 * <p>Normative References: <ul> <li>JSR-199: The Java Compiler API (package {@code javax.tools}). <li>The Java Language
 * Specification (Java SE 21 Edition), &sect;7 (Packages and Compilation Units). </ul>
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public class CompilationHelper {

    /**
     * Private constructor to prevent direct instantiation of utility class.
     */
    private CompilationHelper() {} // CompilationHelper

    /**
     * Compatibility matcher for source delimiters, with nonbacktracking whitespace and markers.
     *
     * @deprecated Use {@link SourceDelimiters#scan(CharSequence)} for delimiter offsets and paths.
     */
    @Deprecated(since = "3.2.0")
    public static final java.util.regex.Pattern DELIMITER_PATTERN = java.util.regex.Pattern.compile(
            "^//[ \t]*+[-=]{3,}+[ \t]*+(.*?\\.java)[ \t]*+[-=]{3,}+[ \t]*+$", java.util.regex.Pattern.MULTILINE);

    /** Message prefix for source that javac rejects, followed by javac's diagnostics, one per line. */
    static final String COMPILATION_FAILED = "Compilation of provided Java source code failed with the following"
            + " messages:\n";

    /**
     * Represents an individual source file from a single-file or multi-file input stream.
     *
     * @param relativePath Relative path of the source file.
     * @param content Source code content.
     * @param ast Parsed CompilationUnit AST.
     */
    @API(status = API.Status.INTERNAL, since = "4.0.0")
    public record SourceFile(String relativePath, String content, CompilationUnit ast) {} // SourceFile

    /** Compiler-owned parsed files correlated with their detached submitted-source description. */
    @API(status = API.Status.INTERNAL, since = "4.1.0")
    public static final class ParsedSources {

        private final List<SourceFile> files;
        private final SubmittedSources submitted;
        private final boolean delimited;

        /**
         * Constructs one correlated result without exposing a separately supplied description.
         * @param code Original complete source input.
         * @param files Files parsed from that input.
         * @param delimited True if the input used file delimiters rather than a single raw source file.
         */
        private ParsedSources(String code, List<SourceFile> files, boolean delimited) {
            this.files = List.copyOf(files);
            this.submitted = new SubmittedSources(code, this.files);
            this.delimited = delimited;
        } // ParsedSources

        /**
         * Returns compiler-owned ASTs, which callers must not mutate while preparation uses them.
         * @return Ordered parsed submitted files.
         */
        public List<SourceFile> files() {
            return this.files;
        } // files

        /**
         * Returns the detached immutable text and source identities from this parse.
         * @return Submitted-source interpretation, safe after compilation resources close.
         */
        public SubmittedSources submitted() {
            return this.submitted;
        } // submitted

        /**
         * Returns whether the parsed input was a delimited source bundle.
         * @return True if the input contained source delimiters.
         */
        boolean isDelimited() {
            return this.delimited;
        } // isDelimited

    } // ParsedSources

    /**
     * Parses once and retains correlated compiler input and detached source identity.
     * Debug-path ambiguity remains deferred until rendering requests metadata.
     * Equivalent to {@link #parseSources(String, Optional)} without an input path.
     * @param rawInput Original single-file or delimited source input.
     * @return Parsed submitted files and their resource-independent description.
     * @throws IllegalArgumentException If a submitted file cannot be parsed or named.
     */
    public static ParsedSources parseSources(String rawInput) {
        return parseSources(rawInput, Optional.empty());
    } // parseSources

    /**
     * Parses once, naming undelimited input by the path it was read from in parse failures.
     * @param rawInput Original single-file or delimited source input.
     * @param inputPath Path as the caller supplied it, reported for undelimited input that cannot be parsed;
     *     delimited files are reported by their delimiter paths.
     * @return Parsed submitted files and their resource-independent description.
     * @throws IllegalArgumentException If a submitted file cannot be parsed or named. When source analysis cannot
     *     parse a file, javac parses every submitted file and the message carries javac's syntax errors in the
     *     form of a compilation failure; if javac's parser accepts them, the message lists each source-analysis
     *     problem as {@code path:line:column: error: message}.
     */
    public static ParsedSources parseSources(String rawInput, Optional<Path> inputPath) {
        if (rawInput == null) {
            throw new IllegalArgumentException("Input source cannot be null");
        } // if
        List<Integer> delimiterStarts = new ArrayList<>();
        List<Integer> delimiterEnds = new ArrayList<>();
        List<String> filePaths = new ArrayList<>();

        for (SourceDelimiters.Delimiter delimiter : SourceDelimiters.scan(rawInput)) {
            delimiterStarts.add(delimiter.start());
            delimiterEnds.add(delimiter.end());
            filePaths.add(delimiter.path());
        } // for

        JavaParser parser = new JavaParser(new ParserConfiguration().setLanguageLevel(LanguageLevel.CURRENT));

        if (filePaths.isEmpty()) {
            ParseResult<CompilationUnit> parseResult = parser.parse(rawInput);
            if (!parseResult.isSuccessful()) {
                String name = inputPath.map(Path::toString).orElseGet(() -> SyntaxDiagnostics.unnamed(parseResult));
                throw SyntaxDiagnostics.rejection(List.of(new SyntaxDiagnostics.Part(name, rawInput, parseResult)));
            } // if
            CompilationUnit cu = parseResult.getResult().get();
            String relPath = SourceNames.requirePublicBinaryName(cu).replace('.', File.separatorChar) + ".java";
            return new ParsedSources(rawInput, List.of(new SourceFile(relPath, rawInput, cu)), false);
        } // if

        return new ParsedSources(rawInput,
                parseMultiFileParts(rawInput, delimiterStarts, delimiterEnds, filePaths, parser), true);
    } // parseSources

    /**
     * Parse a single-file or multi-file Java stream demarcated by comment delimiters.
     * Parse failures are reported as by {@link #parseSources(String, Optional)} without an input path.
     *
     * @param rawInput The raw input string from stdin or file.
     * @return A list of {@link SourceFile} objects parsed from the input stream.
     * @throws IllegalArgumentException If the input is null or a submitted file cannot be parsed or named.
     */
    public static List<SourceFile> parseMultiFileStream(String rawInput) {
        return parseSources(rawInput, Optional.empty()).files();
    } // parseMultiFileStream

    /**
     * Parses the individual parts of a multi-file stream, reporting every unparsed part together.
     *
     * @param rawInput Raw input string.
     * @param starts Delimiter start positions.
     * @param ends Delimiter end positions.
     * @param filePaths List of file paths.
     * @param parser Configured JavaParser.
     * @return List of parsed SourceFiles.
     */
    private static List<SourceFile> parseMultiFileParts(String rawInput, List<Integer> starts, List<Integer> ends,
            List<String> filePaths, JavaParser parser) {
        List<SyntaxDiagnostics.Part> parts = new ArrayList<>();
        for (int i = 0; i < filePaths.size(); i++) {
            int contentStart = ends.get(i);
            int contentEnd = (i + 1 < starts.size()) ? starts.get(i + 1) : rawInput.length();
            String content = rawInput.substring(contentStart, contentEnd);
            if (content.startsWith("\r\n")) {
                content = content.substring(2);
            } else if (content.startsWith("\n")) {
                content = content.substring(1);
            } // if

            parts.add(new SyntaxDiagnostics.Part(filePaths.get(i), content, parser.parse(content)));
        } // for
        if (parts.stream().anyMatch(part -> !part.result().isSuccessful())) {
            throw SyntaxDiagnostics.rejection(parts);
        } // if
        List<SourceFile> result = new ArrayList<>();
        for (SyntaxDiagnostics.Part part : parts) {
            CompilationUnit cu = part.result().getResult().get();
            String rawPath = part.name().replace('\\', '/');
            result.add(new SourceFile(normalizePath(rawPath, cu), part.content(), cu));
        } // for
        return result;
    } // parseMultiFileParts

    /**
     * Normalizes a relative file path based on package declaration.
     *
     * @param rawPath Raw path string.
     * @param cu CompilationUnit.
     * @return Normalized relative path.
     */
    private static String normalizePath(String rawPath, CompilationUnit cu) {
        if (rawPath.contains("/")) {
            return rawPath.replace('/', File.separatorChar);
        } // if
        Optional<String> pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString());
        if (pkg.isPresent()) {
            return pkg.get().replace('.', File.separatorChar) + File.separatorChar + rawPath;
        } // if
        return rawPath;
    } // normalizePath

    /**
     * Finds the first source file containing a main-method candidate, falling back to the first file.
     *
     * @param sourceFiles The list of source files to search.
     * @return The first file matching {@link #isMainMethod(MethodDeclaration)}, or the first supplied file.
     * @throws IllegalArgumentException If the source list is null or empty.
     */
    public static SourceFile findEntryPoint(List<SourceFile> sourceFiles) {
        if (sourceFiles == null || sourceFiles.isEmpty()) {
            throw new IllegalArgumentException("No source files provided");
        } // if
        for (SourceFile sf : sourceFiles) {
            if (!sf.ast().findAll(MethodDeclaration.class, CompilationHelper::isMainMethod).isEmpty()) {
                return sf;
            } // if
        } // for
        return sourceFiles.getFirst();
    } // findEntryPoint

    /**
     * Combine all compilation units from a multi-file stream into a single compilation unit.
     *
     * @param sourceFiles The list of source files.
     * @return A single combined {@link CompilationUnit}.
     */
    public static CompilationUnit combineCompilationUnits(List<SourceFile> sourceFiles) {
        if (sourceFiles == null || sourceFiles.isEmpty()) {
            throw new IllegalArgumentException("No source files provided");
        } // if
        if (sourceFiles.size() == 1) {
            return sourceFiles.getFirst().ast();
        } // if
        CompilationUnit combined = new CompilationUnit();
        SourceFile entry = findEntryPoint(sourceFiles);
        entry.ast().getPackageDeclaration().ifPresent(combined::setPackageDeclaration);
        Set<String> importNames = new HashSet<>();
        for (SourceFile sf : sourceFiles) {
            for (ImportDeclaration imp : sf.ast().getImports()) {
                if (importNames.add(imp.getNameAsString())) {
                    combined.addImport(imp);
                } // if
            } // for
            for (TypeDeclaration<?> type : sf.ast().getTypes()) {
                combined.addType(type.clone());
            } // for
        } // for
        return combined;
    } // combineCompilationUnits

    /**
     * Automatically infer the source root directory for a given compilation unit and path.
     * For a packaged entry file, walks up matching package segments from an input file or searches
     * {@code .}, {@code src/main/java}, and {@code src} for stdin. For a default-package entry read
     * from a file, returns the file's existing parent directory; stdin without a package has no root.
     *
     * @param cu The parsed compilation unit.
     * @param inputPath The optional path to the input source file.
     * @return An Optional containing the inferred source root directory, if discovered.
     */
    public static Optional<Path> findSourceRoot(CompilationUnit cu, Optional<Path> inputPath) {
        Optional<String> pkgName = cu.getPackageDeclaration().map(p -> p.getNameAsString());
        if (pkgName.isEmpty()) {
            if (inputPath.isEmpty()) {
                return Optional.empty();
            } // if
            Path parent = inputPath.get().toAbsolutePath().normalize().getParent();
            return parent != null && Files.isDirectory(parent) ? Optional.of(parent) : Optional.empty();
        } // if

        String pkgPathStr = pkgName.get().replace('.', File.separatorChar);

        if (inputPath.isPresent()) {
            Path absInput = inputPath.get().toAbsolutePath().normalize();
            Path parent = absInput.getParent();
            if (parent == null) {
                return Optional.empty();
            } // if
            String[] parts = pkgName.get().split("\\.");
            Path curr = parent;
            for (int i = parts.length - 1; i >= 0; i--) {
                if (curr.getFileName() != null && curr.getFileName().toString().equals(parts[i])) {
                    curr = curr.getParent();
                } else {
                    return Optional.empty();
                } // if
            } // for
            if (Files.isDirectory(curr.resolve(pkgPathStr))) {
                return Optional.of(curr);
            } // if
            return Optional.empty();
        } else {
            List<Path> candidates = List.of(Path.of("."), Path.of("src/main/java"), Path.of("src"));
            for (Path candidate : candidates) {
                Path pkgDir = candidate.resolve(pkgPathStr);
                if (Files.isDirectory(pkgDir)) {
                    return Optional.of(candidate.toAbsolutePath().normalize());
                } // if
            } // for
            return Optional.empty();
        } // if
    } // findSourceRoot

    /**
     * Compile a Java program.
     *
     * @param javaSource The Java program to compile.
     * @return The CompilationResult for this compilation.
     * @throws IOException If an I/O error occurs.
     * @throws IllegalArgumentException If the Java program failed to compile.
     */
    public static CompilationResult compile(String javaSource) throws IOException {
        return compile(javaSource, List.of());
    } // compile

    /**
     * Compile a Java program with ordered roots for discovering additional Java sources.
     * These roots do not implicitly add precompiled binary dependencies.
     *
     * @param javaSource The Java program to compile.
     * @param sourceRoots Ordered directories containing package-relative Java sources.
     * @return The CompilationResult for this compilation.
     * @throws IOException If an I/O error occurs.
     * @throws IllegalArgumentException If the Java program failed to compile.
     */
    public static CompilationResult compile(String javaSource, List<Path> sourceRoots) throws IOException {
        return compile(parseMultiFileStream(javaSource), sourceRoots, Function.identity());
    } // compile

    /**
     * Compile sources and transfer ownership only after preparation succeeds.
     *
     * @param <T> Prepared result type.
     * @param sourceFiles Parsed submitted sources.
     * @param sourceRoots Additional Java source search roots.
     * @param finish Preparation that receives the compiled files.
     * @return The prepared result.
     * @throws IOException On compilation I/O failure.
     */
    static <T> T compile(List<SourceFile> sourceFiles, List<Path> sourceRoots,
            Function<CompilationResult, T> finish) throws IOException {
        try (PreparedClassPath dependencies = PreparedClassPath.prepare(TraceClassPath.empty())) {
            return compile(sourceFiles, sourceRoots, dependencies, new LinkedHashSet<>(), finish);
        } // try
    } // compile

    /**
     * Compiles against prepared binary views without resolving manifests again.
     * @param <T> Prepared result type.
     * @param sourceFiles Submitted sources.
     * @param sourceRoots Ordered source-discovery roots.
     * @param dependencies Correlated guest paths and host views, borrowed for compilation.
     * @param compiledSources Collector for extra source files compiled from {@code sourceRoots}.
     * @param finish Ownership transfer after successful compilation.
     * @return Prepared result.
     * @throws IOException On compilation I/O failure.
     */
    static <T> T compile(List<SourceFile> sourceFiles, List<Path> sourceRoots, PreparedClassPath dependencies,
            Set<Path> compiledSources, Function<CompilationResult, T> finish) throws IOException {
        boolean previewEnabled = detectPreviewUsage(sourceFiles.stream().map(SourceFile::ast).toList());
        Path workingDir = Files.createTempDirectory("code-tracer");
        try {
            Set<String> skippedModuleInfos = new LinkedHashSet<>();
            List<File> files = writeSourceFiles(workingDir, sourceFiles, skippedModuleInfos);
            Set<String> classes = files.isEmpty() ? Set.of() : compileFiles(workingDir, files, sourceRoots,
                    previewEnabled, dependencies.binaryRoots(), skippedModuleInfos, compiledSources);
            SourceFile entryPoint = findEntryPoint(sourceFiles);
            MethodDeclaration mainMethod = findMain(entryPoint.ast());
            String mainClass = getMainBinaryName(entryPoint.ast(), mainMethod, classes);
            List<String> compilationDiagnostics = skippedModuleInfos.stream()
                    .map(skipped -> "Skipped " + skipped + " during compilation because the tracer compiles and runs "
                            + "programs on the class path.")
                    .toList();
            return finish.apply(new CompilationResult(workingDir, classes, mainClass,
                    sourceRoots.isEmpty() ? List.of(workingDir) : sourceRoots, previewEnabled,
                    dependencies.entries(), compilationDiagnostics));
        } catch (IOException | RuntimeException | Error failure) {
            cleanupAfterFailure(workingDir, failure);
            throw failure;
        } // try
    } // compile

    /**
     * Cleans compilation output while preserving the original failure.
     *
     * @param workingDir Owned output directory.
     * @param failure Original compilation failure.
     */
    static void cleanupAfterFailure(Path workingDir, Throwable failure) {
        try {
            deleteWorkingDirectory(workingDir);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        } // try
    } // cleanupAfterFailure

    /**
     * Compiles source files while owning the compiler's file manager.
     *
     * @param workingDir Output directory.
     * @param files Source files.
     * @param sourceRoots Ordered Java source search roots.
     * @param previewEnabled Whether preview features are enabled.
     * @param binaryRoots Prepared dependency directories.
     * @param skippedModuleInfos Collector for any {@code module-info.java} skipped on the source path.
     * @param compiledSources Collector for extra source files compiled from {@code sourceRoots}.
     * @return Compiled binary names.
     * @throws IOException On file manager failure.
     */
    private static Set<String> compileFiles(Path workingDir, List<File> files, List<Path> sourceRoots,
            boolean previewEnabled, List<Path> binaryRoots, Set<String> skippedModuleInfos,
            Set<Path> compiledSources) throws IOException {
        Set<String> classes = new HashSet<>();
        JavaCompiler compiler = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(),
                "Could not get Java compiler");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager standard = compiler.getStandardFileManager(diagnostics, null, null)) {
            List<Path> classPath = new ArrayList<>();
            classPath.add(workingDir);
            classPath.addAll(binaryRoots);
            standard.setLocationFromPaths(StandardLocation.CLASS_PATH, classPath);
            standard.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of());
            JavaFileManager forwarding = classPathFileManager(standard, workingDir, classes, skippedModuleInfos,
                    compiledSources);
            boolean success = compiler.getTask(null, forwarding, diagnostics,
                    buildCompilerOptions(workingDir, sourceRoots, previewEnabled), null,
                    standard.getJavaFileObjectsFromFiles(files)).call();
            if (!success) {
                throw new IllegalArgumentException(COMPILATION_FAILED + diagnostics.getDiagnostics().stream()
                        .map(Object::toString).collect(Collectors.joining("\n")));
            } // if
        } // try
        return classes;
    } // compileFiles

    /**
     * Wraps a file manager to record compiled output classes, capture extra source files compiled from the source
     * path, and skip {@code module-info.java} on the source path, since the tracer compiles and runs programs on
     * the class path.
     *
     * @param standard Underlying standard file manager.
     * @param workingDir Temporary directory holding submitted source files and class output.
     * @param classes Collector for compiled output class binary names.
     * @param skippedModuleInfos Collector for skipped {@code module-info.java} paths.
     * @param compiledSources Collector for extra source files compiled outside {@code workingDir}.
     * @return Forwarding file manager.
     */
    static JavaFileManager classPathFileManager(StandardJavaFileManager standard, Path workingDir, Set<String> classes,
            Set<String> skippedModuleInfos, Set<Path> compiledSources) {
        Path normalizedWorkingDir = workingDir.toAbsolutePath().normalize();
        return new ForwardingJavaFileManager<>(standard) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String className, Kind kind,
                    FileObject sibling) throws IOException {
                classes.add(className);
                if (sibling != null) {
                    Path source = Path.of(sibling.toUri()).toAbsolutePath().normalize();
                    if (!source.startsWith(normalizedWorkingDir)) {
                        compiledSources.add(source);
                    } // if
                } // if
                return super.getJavaFileForOutput(location, className, kind, sibling);
            } // getJavaFileForOutput

            @Override
            public JavaFileObject getJavaFileForInput(Location location, String className, Kind kind)
                    throws IOException {
                if (location == StandardLocation.SOURCE_PATH && "module-info".equals(className)) {
                    JavaFileObject found = super.getJavaFileForInput(location, className, kind);
                    if (found != null) {
                        skippedModuleInfos.add(found.getName());
                    } // if
                    return null;
                } // if
                return super.getJavaFileForInput(location, className, kind);
            } // getJavaFileForInput
        };
    } // classPathFileManager

    /**
     * Writes compilable source files to a destination directory, validating every path and skipping submitted
     * {@code module-info.java} files because the tracer compiles and runs programs on the class path.
     *
     * @param workingDir Target directory.
     * @param sourceFiles List of source files.
     * @param skippedModuleInfos Collector for skipped {@code module-info.java} paths.
     * @return List of created File objects to compile.
     * @throws IOException On write error.
     */
    private static List<File> writeSourceFiles(Path workingDir, List<SourceFile> sourceFiles,
            Set<String> skippedModuleInfos) throws IOException {
        List<File> compilableFiles = new ArrayList<>();
        List<String> compilableContents = new ArrayList<>();
        Set<Path> destinations = new HashSet<>();
        // Validate the complete input before any write into this private directory.
        for (SourceFile sf : sourceFiles) {
            String path = sf.relativePath().replace('\\', '/');
            Path relative = Path.of(path).normalize();
            Path target = workingDir.resolve(relative).normalize();
            if (relative.isAbsolute() || path.contains(":") || !target.startsWith(workingDir)
                    || !relative.toString().endsWith(".java") || !destinations.add(target)) {
                throw new IllegalArgumentException("Invalid or duplicate source path: " + path);
            } // if
            if ("module-info.java".equals(relative.getFileName().toString())) {
                skippedModuleInfos.add(path);
            } else {
                compilableFiles.add(target.toFile());
                compilableContents.add(sf.content());
            } // if
        } // for
        for (int i = 0; i < compilableFiles.size(); i++) {
            Path target = compilableFiles.get(i).toPath();
            Files.createDirectories(target.getParent());
            Files.writeString(target, compilableContents.get(i), java.nio.file.StandardOpenOption.CREATE_NEW);
        } // for
        return compilableFiles;
    } // writeSourceFiles

    /**
     * Builds javac compiler command-line options.
     *
     * @param workingDir Temporary compilation directory.
     * @param sourceRoots Ordered source roots.
     * @param previewEnabled Whether preview features are enabled.
     * @return List of option strings.
     */
    private static List<String> buildCompilerOptions(Path workingDir, List<Path> sourceRoots,
            boolean previewEnabled) {
        List<String> compilerOptions = new ArrayList<>();
        compilerOptions.add("-g");
        compilerOptions.add("-proc:none");
        compilerOptions.add("-Xprefer:source");
        if (previewEnabled) {
            compilerOptions.add("--enable-preview");
            compilerOptions.add("-source");
            compilerOptions.add(String.valueOf(Runtime.version().feature()));
        } // if
        compilerOptions.add("-d");
        compilerOptions.add(workingDir.toAbsolutePath().toString());
        compilerOptions.add("-sourcepath");
        List<String> sourcePathEntries = new ArrayList<>();
        sourcePathEntries.add(workingDir.toAbsolutePath().toString());
        for (Path sourceRoot : sourceRoots) {
            if (Files.isDirectory(sourceRoot)) {
                sourcePathEntries.add(sourceRoot.toAbsolutePath().toString());
            } // if
        } // for
        compilerOptions.add(String.join(File.pathSeparator, sourcePathEntries));
        return compilerOptions;
    } // buildCompilerOptions

    /**
     * Checks whether any compilation unit matches the source heuristic for enabling preview flags.
     * See {@link #detectPreviewUsage(CompilationUnit)} for the recognized patterns.
     *
     * @param compilationUnits List of compilation units to inspect.
     * @return True if a source pattern requests preview flags, or false for null or unmatched input.
     */
    public static boolean detectPreviewUsage(List<CompilationUnit> compilationUnits) {
        if (compilationUnits == null) {
            return false;
        } // if
        for (CompilationUnit cu : compilationUnits) {
            if (detectPreviewUsage(cu)) {
                return true;
            } // if
        } // for
        return false;
    } // detectPreviewUsage

    /**
     * Checks source patterns that request compiler and guest preview flags: imports or scoped calls involving
     * {@code java.lang.IO}, {@code java.io.IO}, or {@code IO}, and non-public or non-static methods named
     * {@code main}. This syntactic heuristic does not resolve symbols or establish whether the running JDK
     * still treats a matching feature as preview.
     *
     * @param cu The compilation unit to inspect.
     * @return True if a recognized source pattern is present, or false for null or unmatched input.
     */
    public static boolean detectPreviewUsage(CompilationUnit cu) {
        if (cu == null) {
            return false;
        } // if
        for (ImportDeclaration imp : cu.getImports()) {
            String name = imp.getNameAsString();
            if (name.equals("java.lang.IO") || name.equals("java.io.IO") || name.startsWith("java.lang.IO.")
                    || name.startsWith("java.io.IO.")) {
                return true;
            } // if
        } // for
        List<MethodCallExpr> calls = cu.findAll(MethodCallExpr.class);
        for (MethodCallExpr call : calls) {
            if (call.getScope().isPresent()) {
                String scope = call.getScope().get().toString();
                if (scope.equals("IO") || scope.equals("java.lang.IO") || scope.equals("java.io.IO")) {
                    return true;
                } // if
            } // if
        } // for
        List<MethodDeclaration> methods = cu.findAll(MethodDeclaration.class);
        for (MethodDeclaration m : methods) {
            if (m.getNameAsString().equals("main") && (!m.isStatic() || !m.isPublic())) {
                return true;
            } // if
        } // for
        return false;
    } // detectPreviewUsage

    /**
     * Deletes owned compilation files without hiding cleanup failures.
     *
     * @param directory Private working directory.
     * @throws IOException On cleanup failure.
     */
    private static void deleteWorkingDirectory(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        } // if
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            } // for
        } // try
    } // deleteWorkingDirectory

    /**
     * Gets the binary name (JLS &sect;13.1) of the type that declares the main method, as the launcher and JDI
     * expect it: the package joined with {@code .} and enclosing member types joined with {@code $}, such as
     * {@code pkg.Outer$Inner}. Only a chain of named type declarations up to the compilation unit has a
     * source-derived binary name, so mains in local or anonymous classes are rejected. A compact source file's
     * implicitly declared class is named by the compiler rather than the source, so it is not among the
     * compiled classes and is rejected too.
     *
     * @param compilationUnit The entry file's compilation unit.
     * @param mainMethod The selected main method.
     * @param compiledClassNames Binary names of the classes javac produced.
     * @return The binary name of the main method's declaring type.
     * @throws IllegalArgumentException If the declaring type has no launchable source-derived binary name.
     */
    private static String getMainBinaryName(CompilationUnit compilationUnit, MethodDeclaration mainMethod,
            Set<String> compiledClassNames) {
        List<String> typeNames = new LinkedList<>();
        Node node = mainMethod.getParentNode().orElse(null);
        while (node instanceof TypeDeclaration<?> type) {
            typeNames.addFirst(type.getNameAsString());
            node = type.getParentNode().orElse(null);
        } // while
        int line = mainMethod.getBegin().map(begin -> begin.line).orElse(-1);
        if (!(node instanceof CompilationUnit)) {
            throw new IllegalArgumentException(String.format("The main method on line %d must be declared in a "
                    + "top-level or member type, not in a local or anonymous class.", line));
        } // if
        String nested = String.join("$", typeNames);
        String binaryName = compilationUnit.getPackageDeclaration().map(p -> p.getNameAsString() + "." + nested)
                .orElse(nested);
        if (!compiledClassNames.contains(binaryName)) {
            throw new IllegalArgumentException(String.format("The main method on line %d must be declared in a "
                    + "named class. Compact source files are not supported.", line));
        } // if
        return binaryName;
    } // getMainBinaryName

    /**
     * Checks whether a declaration is a main-method candidate: named {@code main}, returning {@code void},
     * and accepting no parameters, one {@code String[]} parameter, or one {@code String...} parameter.
     * Both {@code String} and {@code java.lang.String} spellings are accepted. Access and {@code static}
     * modifiers are not checked here; this is source selection, not a complete launchability check.
     *
     * @param m The method declaration to check.
     * @return True if the declaration matches a supported candidate shape.
     */
    public static boolean isMainMethod(MethodDeclaration m) {
        boolean isNamedMain = m.getNameAsString().equals("main");
        boolean hasVoidReturn = m.getType().isVoidType();
        boolean hasStringArrArg = m.getParameterByType(String[].class)
                .or(() -> m.getParameterByType("java.lang.String[]")).isPresent();
        boolean hasStringVarargsArg = m.getParameterByType(String.class)
                .or(() -> m.getParameterByType("java.lang.String")).map(p -> p.isVarArgs()).orElse(false);
        boolean hasOneArg = m.getParameters().size() == 1;
        boolean supportedMain = isNamedMain && hasVoidReturn
                && (m.getParameters().isEmpty() || (hasOneArg && (hasStringArrArg ^ hasStringVarargsArg)));
        return supportedMain;
    } // isMainMethod

    /**
     * Locate the main method in the provided compilation unit.
     *
     * @param compilationUnit parsed Java source code
     * @return the declaration node for the main method
     * @throws IllegalArgumentException if main method count != 1
     */
    private static MethodDeclaration findMain(CompilationUnit compilationUnit) {
        List<MethodDeclaration> mainMethods = compilationUnit.findAll(MethodDeclaration.class,
                CompilationHelper::isMainMethod);

        if (mainMethods.size() != 1) {
            String lines = "[" + String.join(", ", mainMethods.stream().filter(m -> m.getBegin().isPresent())
                    .map(m -> m.getBegin().get().line).map(Object::toString).toArray(String[]::new)) + "]";
            throw new IllegalArgumentException(String.format(
                    "Java source code must have exactly one main method. " + "Found %d main methods on lines %s.",
                    mainMethods.size(), lines));
        } // if

        return mainMethods.getFirst();
    } // findMain

    /**
     * A collection of information from the successful compilation of a Java program.
     *
     * @param classPath Root of the class path where compiled classes were output.
     * @param compiledClassNames Binary names of the classes that were compiled.
     * @param mainClass Binary name of the class that contains the main method.
     * @param sourceRoots Ordered source roots used during compilation.
     * @param previewEnabled True if preview features were enabled during compilation.
     * @param dependencies Prepared binary dependencies, owned by the enclosing preparation.
     * @param diagnostics Non-fatal compilation notes, such as skipped {@code module-info.java} files.
     */
    @API(status = API.Status.INTERNAL, since = "4.0.0")
    public record CompilationResult(Path classPath, Set<String> compiledClassNames, String mainClass,
            List<Path> sourceRoots, boolean previewEnabled, List<Path> dependencies, List<String> diagnostics)
            implements AutoCloseable {

        /**
         * Detaches the effective source roots, dependency paths, and diagnostic lists.
         * @param classPath Owned class output directory.
         * @param compiledClassNames Compiled binary names.
         * @param mainClass Main entry class.
         * @param sourceRoots Ordered source roots.
         * @param previewEnabled Preview compilation status.
         * @param dependencies Prepared binary dependency paths.
         * @param diagnostics Non-fatal compilation notes.
         */
        public CompilationResult {
            sourceRoots = List.copyOf(sourceRoots);
            dependencies = List.copyOf(dependencies);
            diagnostics = List.copyOf(diagnostics);
        } // CompilationResult

        /**
         * Constructs a result with no compilation diagnostics.
         * @param classPath Owned class output directory.
         * @param compiledClassNames Compiled binary names.
         * @param mainClass Main entry class.
         * @param sourceRoots Ordered source roots.
         * @param previewEnabled Preview compilation status.
         * @param dependencies Prepared binary dependency paths.
         */
        public CompilationResult(Path classPath, Set<String> compiledClassNames, String mainClass,
                List<Path> sourceRoots, boolean previewEnabled, List<Path> dependencies) {
            this(classPath, compiledClassNames, mainClass, sourceRoots, previewEnabled, dependencies, List.of());
        } // CompilationResult

        /**
         * Constructs a result without binary dependencies.
         * @param classPath Class output path.
         * @param compiledClassNames Compiled binary names.
         * @param mainClass Main class.
         * @param sourceRoots Ordered source roots.
         * @param previewEnabled Preview status.
         */
        public CompilationResult(Path classPath, Set<String> compiledClassNames, String mainClass,
                List<Path> sourceRoots, boolean previewEnabled) {
            this(classPath, compiledClassNames, mainClass, sourceRoots, previewEnabled, List.of());
        } // CompilationResult

        /**
         * Constructs a CompilationResult with explicit source roots.
         *
         * @param classPath Class output path.
         * @param compiledClassNames Set of compiled class names.
         * @param mainClass Main entry class name.
         * @param sourceRoots Ordered source root paths.
         */
        public CompilationResult(Path classPath, Set<String> compiledClassNames, String mainClass,
                List<Path> sourceRoots) {
            this(classPath, compiledClassNames, mainClass, sourceRoots, false);
        } // CompilationResult

        /**
         * Constructs a CompilationResult without explicit source roots.
         *
         * @param classPath Class output path.
         * @param compiledClassNames Set of compiled class names.
         * @param mainClass Main entry class name.
         */
        public CompilationResult(Path classPath, Set<String> compiledClassNames, String mainClass) {
            this(classPath, compiledClassNames, mainClass, List.of());
        } // CompilationResult

        @Override
        public void close() {
            try {
                deleteWorkingDirectory(classPath);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException("Unable to clean compilation files", failure);
            } // try
        } // close

    } // CompilationResult

} // CompilationHelper
