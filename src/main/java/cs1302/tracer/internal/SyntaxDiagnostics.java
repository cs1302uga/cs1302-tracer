package cs1302.tracer.internal;

import com.github.javaparser.ParseResult;
import com.github.javaparser.Problem;
import com.github.javaparser.ast.CompilationUnit;
import com.sun.source.util.JavacTask;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Explains why submitted source could not be parsed for source analysis.
 *
 * <p>Source analysis parses every submitted file with JavaParser before javac compiles it. When JavaParser rejects
 * a file, javac parses every submitted file, so syntax errors read as javac reports them for any other file: each
 * error with its path, line, source line, and caret. Javac only parses here; it neither resolves types nor writes
 * class files, so neither dependencies nor neighboring sources affect the result.
 *
 * <p>When javac's parser accepts every file, JavaParser rejected something a parse alone does not reject: syntax
 * that source analysis does not support, such as a local enum, or a rule JavaParser checks after parsing, such as
 * a modifier that is not allowed where it appears. Javac reports the latter only during a full compile, which is
 * not run here. Each JavaParser problem is then reported by path, line, and column, without JavaParser's
 * expected-token list or its stack trace.
 */
final class SyntaxDiagnostics {

    /** Message prefix used when javac's parser accepts source that source analysis rejects. */
    static final String ANALYSIS_FAILED = "Source analysis rejects Java source that javac's parser accepts:\n";

    /** Name reported for undelimited source with no input path and no single public top-level type. */
    static final String UNNAMED = "<source>";

    /** A JavaParser syntax error, separating the tokens it found from the tokens it expected. */
    private static final Pattern PARSE_ERROR = Pattern.compile("Parse error\\. Found\\s+(.*?)(?:, expected\\b.*)?",
            Pattern.DOTALL);

    /** Prevents instantiation. */
    private SyntaxDiagnostics() {} // SyntaxDiagnostics

    /**
     * One submitted file and its JavaParser result.
     *
     * @param name Path reported for the file: the input path, the delimiter path, or an inferred path.
     * @param content File text without its delimiter.
     * @param result JavaParser's result, successful or not.
     */
    record Part(String name, String content, ParseResult<CompilationUnit> result) {} // Part

    /**
     * A javac parse that may report an I/O failure.
     */
    @FunctionalInterface
    interface Parse {

        /**
         * Parses the task's files, reporting syntax errors to its diagnostic listener.
         *
         * @throws IOException If javac cannot read the files.
         */
        void run() throws IOException;

    } // Parse

    /**
     * Builds the failure for submitted files that JavaParser could not all parse.
     *
     * @param parts Every submitted file, in submission order, at least one of them unparsed.
     * @return Javac's syntax errors in javac's compilation-failure form, or, when javac parses every file,
     *     each JavaParser problem by path, line, and column.
     */
    static IllegalArgumentException rejection(List<Part> parts) {
        List<String> javac = javacErrors(parts);
        if (!javac.isEmpty()) {
            return new IllegalArgumentException(CompilationHelper.COMPILATION_FAILED + String.join("\n", javac));
        } // if
        return new IllegalArgumentException(ANALYSIS_FAILED + parts.stream()
                .flatMap(part -> part.result().getProblems().stream().map(problem -> describe(part.name(), problem)))
                .collect(Collectors.joining("\n")));
    } // rejection

    /**
     * Names undelimited source that has no input path after its single public top-level type, as preparation
     * would have named it.
     *
     * @param result JavaParser's result, whose partial tree may still declare the type.
     * @return A package-relative path such as {@code app/Two.java}, or {@link #UNNAMED}.
     */
    static String unnamed(ParseResult<CompilationUnit> result) {
        return result.getResult().flatMap(SyntaxDiagnostics::publicTypePath).orElse(UNNAMED);
    } // unnamed

    /**
     * Derives a file path from a parsed tree's single public top-level type.
     *
     * @param unit Parsed, possibly partial, compilation unit.
     * @return The package-relative path, or empty unless exactly one public top-level type exists.
     */
    private static Optional<String> publicTypePath(CompilationUnit unit) {
        try {
            return Optional.of(SourceNames.requirePublicBinaryName(unit).replace('.', '/') + ".java");
        } catch (IllegalArgumentException ambiguous) {
            return Optional.empty();
        } // try
    } // publicTypePath

    /**
     * Describes JavaParser problems, one per line.
     *
     * @param name Path or description of the source.
     * @param problems JavaParser problems.
     * @return Lines in the form {@code name:line:column: error: message}.
     */
    static String describe(String name, List<Problem> problems) {
        return problems.stream().map(problem -> describe(name, problem)).collect(Collectors.joining("\n"));
    } // describe

    /**
     * Describes one JavaParser problem without its stack trace or expected-token list.
     *
     * @param name Path or description of the source.
     * @param problem JavaParser problem.
     * @return {@code name:line:column: error: message}, omitting the line and column when JavaParser gives none.
     */
    static String describe(String name, Problem problem) {
        String location = problem.getLocation().flatMap(tokens -> tokens.getBegin().getRange())
                .map(range -> ":" + range.begin.line + ":" + range.begin.column).orElse("");
        return name + location + ": error: " + message(problem.getMessage());
    } // describe

    /**
     * Shortens a JavaParser syntax-error message to the tokens it found.
     *
     * @param message JavaParser problem message.
     * @return The message without its expected-token list; other messages are unchanged.
     */
    static String message(String message) {
        Matcher parseError = PARSE_ERROR.matcher(message);
        return parseError.matches() ? "Parse error. Found " + parseError.group(1) : message;
    } // message

    /**
     * Parses every submitted file with javac, enabling preview language features so that only syntax errors
     * are reported.
     *
     * @param parts Submitted files.
     * @return Javac's diagnostics when it reports an error, otherwise an empty list.
     */
    private static List<String> javacErrors(List<Part> parts) {
        List<JavaFileObject> files = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            files.add(new Source(i, parts.get(i)));
        } // for
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavacTask task = (JavacTask) Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(),
                "Could not get Java compiler").getTask(null, null, diagnostics, List.of("--enable-preview", "-source",
                        String.valueOf(Runtime.version().feature())), null, files);
        return errors(task::parse, diagnostics);
    } // javacErrors

    /**
     * Runs a javac parse and keeps its diagnostics only when one of them is an error.
     *
     * @param parse Parse that reports to {@code diagnostics}.
     * @param diagnostics Listener given to the parsing task.
     * @return Every reported diagnostic when one is an error; otherwise, or if javac cannot read its input, an
     *     empty list, so that JavaParser's problems are reported instead.
     */
    static List<String> errors(Parse parse, DiagnosticCollector<JavaFileObject> diagnostics) {
        try {
            parse.run();
        } catch (IOException unreadable) {
            return List.of();
        } // try
        List<Diagnostic<? extends JavaFileObject>> reported = diagnostics.getDiagnostics();
        if (reported.stream().noneMatch(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)) {
            return List.of();
        } // if
        return reported.stream().map(Object::toString).toList();
    } // errors

    /** In-memory submitted file that javac reports under the submitted name. */
    private static final class Source extends SimpleJavaFileObject {

        /** Reported file name. */
        private final String name;

        /** File text. */
        private final String content;

        /**
         * Wraps one submitted file.
         *
         * @param index Position in the submission, which keeps file identities distinct.
         * @param part Submitted file.
         */
        Source(int index, Part part) {
            super(URI.create("string:///" + index + "/Source.java"), Kind.SOURCE);
            this.name = part.name();
            this.content = part.content();
        } // Source

        @Override
        public String getName() {
            return this.name;
        } // getName

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return this.content;
        } // getCharContent

    } // Source

} // SyntaxDiagnostics
