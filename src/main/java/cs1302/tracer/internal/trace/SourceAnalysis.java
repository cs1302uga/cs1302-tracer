package cs1302.tracer.internal.trace;

import org.apiguardian.api.API;

import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import cs1302.tracer.internal.execution.TraceSession;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.logic.FunctionalInterfaceLogic;
import com.github.javaparser.resolution.types.ResolvedLambdaConstraintType;
import com.github.javaparser.resolution.types.ResolvedType;
import java.util.Collection;
import java.util.Comparator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Precomputes source-derived indexes and lambda analysis for one tracing job, retaining the prepared binary solver
 * for lazy generic declaration lookup. Compilation units and declaration nodes remain shared with source preparation;
 * callers must not mutate them while the analysis is in use. Static-field lambda text is keyed by the declaring
 * type's binary name, the identity JDI reports for loaded classes. Runtime type evidence belongs to
 * {@link ReifiedTypeMetadata}, not this source index.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public final class SourceAnalysis {

    /**
     * An assignment or declaration of a lambda to a variable with line information.
     *
     * @param variableName Variable name.
     * @param lineNumber Line number.
     * @param lambdaImplementation Lambda method implementation text.
     */
    private record LambdaAssignment(String variableName, int lineNumber,
            String lambdaImplementation) {} // LambdaAssignment

    /**
     * A static field's reconstructed lambda initializer and the source lines of its declarator. javac attributes the
     * initializer's store in the static initializer to the declarator's first line, so these lines identify that
     * store at run time.
     *
     * @param implementation Lambda method implementation text.
     * @param firstLine First source line of the field's declarator.
     * @param lastLine Last source line of the field's declarator.
     */
    record StaticLambda(String implementation, int firstLine, int lastLine) {

        /**
         * Returns true when a source line falls within the declarator.
         *
         * @param line Source line number.
         * @return True for a line from {@code firstLine} through {@code lastLine}.
         */
        boolean declares(int line) {
            return line >= firstLine && line <= lastLine;
        } // declares

    } // StaticLambda

    private final List<CompilationUnit> parsedSources;
    private final AstTypeResolver astTypeResolver;
    private final Map<String, List<LambdaAssignment>> lambdaMethodAssignments;
    private final Map<String, Set<String>> finalMethodVariables;
    private final Map<String, Map<String, StaticLambda>> staticLambdas;

    /**
     * Constructs a SourceAnalysis instance holding precomputed AST indexes.
     *
     * @param parsedSources The parsed compilation units.
     * @param astTypeResolver Precomputed type resolver.
     * @param lambdaMethodAssignments Map of method signatures to lambda assignments.
     * @param finalMethodVariables Map of method signatures to final variable names.
     * @param staticLambdas Static lambda initializers keyed by declaring binary name, then field name.
     */
    private SourceAnalysis(List<CompilationUnit> parsedSources, AstTypeResolver astTypeResolver,
            Map<String, List<LambdaAssignment>> lambdaMethodAssignments,
            Map<String, Set<String>> finalMethodVariables,
            Map<String, Map<String, StaticLambda>> staticLambdas) {
        this.parsedSources = Collections.unmodifiableList(new ArrayList<>(parsedSources));
        this.astTypeResolver = astTypeResolver;
        Map<String, List<LambdaAssignment>> unmodifiableLambdaMap = new HashMap<>();
        lambdaMethodAssignments
                .forEach((k, v) -> unmodifiableLambdaMap.put(k, Collections.unmodifiableList(new ArrayList<>(v))));
        this.lambdaMethodAssignments = Collections.unmodifiableMap(unmodifiableLambdaMap);
        Map<String, Set<String>> unmodifiableFinalMap = new HashMap<>();
        finalMethodVariables
                .forEach((k, v) -> unmodifiableFinalMap.put(k, Collections.unmodifiableSet(new HashSet<>(v))));
        this.finalMethodVariables = Collections.unmodifiableMap(unmodifiableFinalMap);
        Map<String, Map<String, StaticLambda>> unmodifiableStaticLambdas = new HashMap<>();
        staticLambdas.forEach((k, v) -> unmodifiableStaticLambdas.put(k, Map.copyOf(v)));
        this.staticLambdas = Collections.unmodifiableMap(unmodifiableStaticLambdas);
    } // SourceAnalysis

    /** Shared analysis containing no source evidence. */
    private static final SourceAnalysis EMPTY = new SourceAnalysis(List.of(), new AstTypeResolver(List.of()), Map.of(),
            Map.of(), Map.of());

    /**
     * Returns an empty SourceAnalysis instance.
     *
     * @return Empty SourceAnalysis.
     */
    public static SourceAnalysis empty() {
        return EMPTY;
    } // empty

    /** Checks the active tracing session's deadline and cancellation state during source analysis. */
    static void checkDeadline() {
        TraceSession session = TraceSession.current();
        if (session != null) {
            session.check();
        } // if
    } // checkDeadline

    /**
     * Builds and indexes source information from a list of compilation units.
     *
     * @param parsedSources List of parsed CompilationUnits.
     * @return SourceAnalysis instance containing pre-indexed AST metadata.
     */
    public static SourceAnalysis from(List<CompilationUnit> parsedSources) {
        if (parsedSources == null || parsedSources.isEmpty()) {
            return empty();
        } // if

        List<CompilationUnit> nonNull = parsedSources.stream().filter(Objects::nonNull).toList();
        if (nonNull.isEmpty()) {
            return empty();
        } // if

        TraceSession session = TraceSession.current();
        if (session != null) {
            session.enterSourceAnalysis();
        } // if
        try {
            checkDeadline();
            AstTypeResolver resolver = new AstTypeResolver(nonNull);
            Map<String, List<LambdaAssignment>> lambdaMap = new HashMap<>();
            Map<String, Set<String>> finalMap = new HashMap<>();
            buildLambdaAndFinalMaps(nonNull, lambdaMap, finalMap);

            Map<String, Map<String, StaticLambda>> staticLambdas = new HashMap<>();
            for (CompilationUnit cu : nonNull) {
                checkDeadline();
                for (TypeDeclaration<?> decl : cu.findAll(TypeDeclaration.class)) {
                    checkDeadline();
                    binaryName(decl).ifPresent(owner -> indexStaticLambdas(decl, owner, staticLambdas));
                } // for
            } // for

            checkDeadline();
            return new SourceAnalysis(nonNull, resolver, lambdaMap, finalMap, staticLambdas);
        } catch (TraceSession.Stopped stopped) {
            if ("source_analysis_timeout".equals(stopped.getMessage())) {
                session.addDiagnostics(List.of("Tracing deadline expired during source analysis ("
                        + nonNull.size() + " compilation unit(s))."));
            } // if
            throw stopped;
        } finally {
            if (session != null) {
                session.exitSourceAnalysis();
            } // if
        } // try
    } // from

    /**
     * Indexes the reconstructable lambda and method-reference initializers of one type's static fields. Annotation
     * interface fields are implicitly static, but JavaParser reports them as static only through an explicit modifier.
     * A compiled job cannot declare two types with one binary name, so keys never collide. A field that the type also
     * assigns on one of its declarator's lines, in code that may run in its static initializer, is skipped:
     * {@link StaticLambdaOrigins} identifies the initializer's store by line, and another static initializer store on
     * those lines would make it ambiguous.
     *
     * @param decl Type declaring the fields.
     * @param owner Binary name of {@code decl}.
     * @param staticLambdas Index receiving {@code owner}'s entries, keyed by field name.
     */
    private static void indexStaticLambdas(TypeDeclaration<?> decl, String owner,
            Map<String, Map<String, StaticLambda>> staticLambdas) {
        boolean implicitlyStatic = decl instanceof AnnotationDeclaration;
        for (FieldDeclaration fieldDecl : decl.getFields()) {
            if (!implicitlyStatic && !fieldDecl.isStatic()) {
                continue;
            } // if
            for (VariableDeclarator vd : fieldDecl.getVariables()) {
                vd.getInitializer().flatMap(init -> {
                    try {
                        Range lines = vd.getRange().orElseThrow();
                        if (assignedWithin(decl, vd.getNameAsString(), lines)) {
                            return Optional.empty();
                        } // if
                        Optional<String> impl = init.isLambdaExpr()
                                ? tryImplementLambdaSam(init.asLambdaExpr())
                                : init.isMethodReferenceExpr()
                                        ? MethodReferenceReconstruction.tryImplementSam(init.asMethodReferenceExpr(),
                                                vd)
                                        : Optional.empty();
                        return impl.map(text -> new StaticLambda(text, lines.begin.line, lines.end.line));
                    } catch (RuntimeException e) {
                        return Optional.empty();
                    } // try
                }).ifPresent(lambda -> staticLambdas.computeIfAbsent(owner, key -> new HashMap<>())
                        .put(vd.getNameAsString(), lambda));
            } // for
        } // for
    } // indexStaticLambdas

    /**
     * Returns true when the type's source assigns a field of the given name, by simple name or field access, in an
     * expression that shares a line with the given declarator lines and may run in the type's static initializer.
     * The check is lexical and conservative: an assignment to a same-named local or another object's field also
     * counts. Assignments inside lambda bodies, methods, constructors, and nested, local, or anonymous type bodies are
     * ignored, because they run in other methods, whose stores {@link StaticLambdaOrigins} never takes for the
     * initializer's.
     *
     * @param decl Type declaring the field.
     * @param field Field name.
     * @param lines Declarator lines.
     * @return True when such an assignment overlaps {@code lines}.
     */
    private static boolean assignedWithin(TypeDeclaration<?> decl, String field, Range lines) {
        return decl.findAll(AssignExpr.class).stream()
                .filter(assign -> assign.getTarget() instanceof NodeWithSimpleName<?> target
                        && target.getNameAsString().equals(field) && mayRunInStaticInitializer(assign, decl))
                .map(assign -> assign.getRange().orElseThrow())
                .anyMatch(range -> range.begin.line <= lines.end.line && range.end.line >= lines.begin.line);
    } // assignedWithin

    /**
     * Returns true unless a node lies in a lambda body, a method or constructor, or a member of a type other than
     * {@code decl}. Anything else, such as a static field initializer, a static block, or an enum constant's
     * arguments, belongs to one of {@code decl}'s own members; instance initializers are kept, conservatively.
     *
     * @param node Node inside {@code decl}.
     * @param decl Type whose static initializer is considered.
     * @return False when the node cannot run in {@code decl}'s static initializer.
     */
    private static boolean mayRunInStaticInitializer(Node node, TypeDeclaration<?> decl) {
        for (Node current = node.getParentNode().orElseThrow();; current = current.getParentNode().orElseThrow()) {
            if (current instanceof LambdaExpr || current instanceof CallableDeclaration<?>) {
                return false;
            } // if
            if (current instanceof BodyDeclaration<?> member) {
                return member.getParentNode().orElseThrow() == decl;
            } // if
        } // for
    } // mayRunInStaticInitializer

    /**
     * Derives the JVM binary name (JLS 13.1) of a top-level or member type from the source structure, matching
     * {@code ReferenceType.name()}. A member type's name is its owner's binary name, {@code $}, and its simple name.
     * Local and anonymous types, including enum constant bodies, have compiler-numbered binary names that the
     * source does not determine, so they and every type nested inside them have none here.
     *
     * @param decl Type declaration.
     * @return Binary name, or empty for local and anonymous types and the types they enclose.
     */
    static Optional<String> binaryName(TypeDeclaration<?> decl) {
        String name = decl.getNameAsString();
        return switch (decl.getParentNode().orElseThrow()) {
        case CompilationUnit cu -> Optional.of(cu.getPackageDeclaration()
                .map(p -> p.getNameAsString() + "." + name).orElse(name));
        case TypeDeclaration<?> owner -> binaryName(owner).map(o -> o + "$" + name);
        default -> Optional.empty();
        }; // switch
    } // binaryName

    /**
     * Returns the underlying parsed compilation units.
     *
     * @return Unmodifiable list of shared, mutable compilation units.
     */
    public List<CompilationUnit> parsedSources() {
        return parsedSources;
    } // parsedSources

    /**
     * Returns the precomputed AstTypeResolver instance.
     *
     * @return AstTypeResolver instance.
     */
    public AstTypeResolver astTypeResolver() {
        return astTypeResolver;
    } // astTypeResolver

    /**
     * Resolves source observations for a captured method and line. Methods of top-level and member classes,
     * interfaces, enums, and records are indexed by the declaring type's binary name and erased binary parameter
     * names; local types, anonymous classes, enum constant bodies, and types nested inside them are not indexed.
     *
     * @param declaringClass Binary name of the declaring type, as JDI's {@code ReferenceType.name()} reports it.
     * @param methodName Runtime method name.
     * @param argumentTypes Erased binary argument type names, as JDI's {@code Type.name()} reports them.
     * @param line Captured source line.
     * @return Source observations, with empty evidence for unmatched methods.
     */
    public Observations observations(String declaringClass, String methodName, List<String> argumentTypes, int line) {
        String key = String.format("%s.%s(%s)", declaringClass, methodName, String.join(",", argumentTypes));
        return new Observations(this.finalMethodVariables.getOrDefault(key, Set.of()),
                this.lambdaMethodAssignments.getOrDefault(key, List.of()), line);
    } // observations

    /** Source observations selected for one captured method and line. */
    @API(status = API.Status.INTERNAL, since = "4.0.0")
    public static final class Observations {

        private final Set<String> finals;
        private final List<LambdaAssignment> lambdas;
        private final int line;

        /**
         * Selects immutable indexed evidence at a source line.
         *
         * @param finals Final variable names.
         * @param lambdas Ordered lambda assignments.
         * @param line Captured line.
         */
        private Observations(Set<String> finals, List<LambdaAssignment> lambdas, int line) {
            this.finals = finals;
            this.lambdas = lambdas;
            this.line = line;
        } // Observations

        /**
         * Reports whether source evidence marks a variable final.
         *
         * @param variable Variable name.
         * @return Whether the variable is final.
         */
        public boolean isFinal(String variable) {
            return this.finals.contains(variable);
        } // isFinal

        /**
         * Selects lambda text, preserving the first-assignment fallback.
         *
         * @param variable Variable name.
         * @return Reconstructed implementation, if supported by source evidence.
         */
        public Optional<String> lambdaImplementation(String variable) {
            return findLambdaImplementation(this.lambdas, variable, this.line);
        } // lambdaImplementation

    } // Observations

    /**
     * Finds the cached static lambda or pass-through method-reference implementation text for a static field. Fields of
     * top-level and member classes, interfaces, enums, records, and annotation interfaces are indexed; local and
     * anonymous types, enum constant bodies, and types nested inside any of them are not. A field is also not indexed
     * when its declaring type assigns that name on one of the field's declarator lines in code that may run in the
     * type's static initializer, such as a one-line {@code static} block after the declaration; assignments inside
     * lambda bodies, methods, constructors, and other types' bodies do not count. The runtime identity of the
     * initializer's object, which decides whether capture shows this text, belongs to {@code StaticLambdaOrigins}.
     *
     * @param className Binary name of the declaring type, as JDI's {@code ReferenceType.name()} reports it.
     * @param fieldName Field name.
     * @return Optional containing reconstructed implementation text if present.
     */
    public Optional<String> findStaticLambdaImplementation(String className, String fieldName) {
        if (className == null || fieldName == null) {
            return Optional.empty();
        } // if
        return Optional.ofNullable(staticLambdas(className).get(fieldName)).map(StaticLambda::implementation);
    } // findStaticLambdaImplementation

    /**
     * Returns the reconstructed static lambda initializers declared by one type, indexed as described for
     * {@link #findStaticLambdaImplementation(String, String)}.
     *
     * @param className Binary name of the declaring type, as JDI's {@code ReferenceType.name()} reports it.
     * @return Unmodifiable initializers keyed by field name; empty when the type declares none.
     */
    Map<String, StaticLambda> staticLambdas(String className) {
        return staticLambdas.getOrDefault(className, Map.of());
    } // staticLambdas

    /**
     * Convert a lambda expression in the AST into an implementation.
     *
     * @param lambda The lambda expression to convert.
     * @return A string containing a valid method implementation.
     */
    private static Optional<String> tryImplementLambdaSam(LambdaExpr lambda) {
        Optional<MethodUsage> maybeSam = FunctionalInterfaceLogic.getFunctionalMethod(lambda.calculateResolvedType());
        if (maybeSam.isEmpty()) {
            return Optional.empty();
        } // if

        MethodUsage sam = maybeSam.get();
        StringBuilder sb = new StringBuilder();

        String resolvedReturnType = lambda.calculateResolvedType().asReferenceType().getTypeParametersMap().stream()
                .filter(p -> sam.returnType().isTypeVariable())
                .filter(p -> p.a.getName().equals(sam.returnType().asTypeVariable().describe()))
                .map(p -> p.b.describe()).findFirst().orElse(sam.returnType().describe());

        sb.append(resolvedReturnType).append(" ").append(sam.getName());

        sb.append(IntStream.range(0, sam.getDeclaration().getNumberOfParams())
                .mapToObj(i -> formatLambdaParam(lambda, i)).collect(Collectors.joining(", ", "(", ")")));

        if (lambda.getBody() instanceof ExpressionStmt e) {
            sb.append("{\n");
            if (!resolvedReturnType.equals("void")) {
                sb.append("return ");
            } // if
            sb.append(e).append("}");
        } else {
            sb.append(lambda.getBody());
        } // if

        JavaParser parser = new JavaParser(new ParserConfiguration().setLanguageLevel(LanguageLevel.CURRENT));
        return parser.parseMethodDeclaration(sb.toString()).getResult().map(Object::toString);
    } // tryImplementLambdaSam

    /**
     * Formats a lambda parameter with its resolved type and name.
     *
     * @param lambda Lambda expression.
     * @param i Parameter index.
     * @return Formatted parameter string.
     */
    private static String formatLambdaParam(LambdaExpr lambda, int i) {
        String typeDesc = switch (lambda.getParameter(i).resolve().getType()) {
        case ResolvedLambdaConstraintType c -> c.getBound().describe();
        case ResolvedType d -> d.describe();
        }; // switch
        return String.format("%s %s", typeDesc, lambda.getParameter(i).getName());
    } // formatLambdaParam

    /**
     * Builds lambda assignment and final variable maps from parsed compilation units, keyed by the declaring type's
     * binary name and erased binary parameter names to match JDI frame lookups. Local types, anonymous classes, enum
     * constant bodies, and types nested inside them have compiler-assigned binary names and are skipped so they cannot
     * overwrite an enclosing type's method key.
     *
     * @param parsedSources List of compilation units.
     * @param lambdaMap Target map for lambda assignments.
     * @param finalMap Target map for final variable names.
     */
    private static void buildLambdaAndFinalMaps(List<CompilationUnit> parsedSources,
            Map<String, List<LambdaAssignment>> lambdaMap, Map<String, Set<String>> finalMap) {
        for (CompilationUnit cu : parsedSources) {
            checkDeadline();
            for (TypeDeclaration<?> decl : cu.findAll(TypeDeclaration.class)) {
                checkDeadline();
                binaryName(decl).ifPresent(owner -> indexMethodObservations(decl, owner, lambdaMap, finalMap));
            } // for
        } // for
    } // buildLambdaAndFinalMaps

    /**
     * Indexes local lambda assignments and final variables for one type's declared methods.
     *
     * @param decl Declaring type AST node.
     * @param owner Binary name of {@code decl}.
     * @param lambdaMap Target map for lambda assignments.
     * @param finalMap Target map for final variable names.
     */
    private static void indexMethodObservations(TypeDeclaration<?> decl, String owner,
            Map<String, List<LambdaAssignment>> lambdaMap, Map<String, Set<String>> finalMap) {
        for (MethodDeclaration m : decl.getMethods()) {
            checkDeadline();
            String sig = resolveMethodSignature(owner, m);
            lambdaMap.put(sig, extractMethodLambdaAssignments(m));

            Set<String> finals = m.findAll(VariableDeclarationExpr.class).stream()
                    .filter(v -> v.getModifiers().contains(Modifier.finalModifier()))
                    .map(VariableDeclarationExpr::getVariables).flatMap(Collection::stream)
                    .map(VariableDeclarator::getNameAsString).collect(Collectors.toSet());
            finalMap.put(sig, finals);
        } // for
    } // indexMethodObservations

    /**
     * Extracts lambda assignments from a method declaration.
     *
     * @param m MethodDeclaration AST node.
     * @return List of lambda assignments.
     */
    private static List<LambdaAssignment> extractMethodLambdaAssignments(MethodDeclaration m) {
        List<LambdaAssignment> assignments = new ArrayList<>();

        for (VariableDeclarator d : m.findAll(VariableDeclarator.class)) {
            if (d.getInitializer().map(Expression::isLambdaExpr).orElse(false)) {
                try {
                    tryImplementLambdaSam(d.getInitializer().get().asLambdaExpr())
                            .ifPresent(impl -> assignments.add(new LambdaAssignment(d.getNameAsString(),
                                    d.getRange().map(r -> r.begin.line).orElse(0), impl)));
                } catch (RuntimeException e) {
                    // Ignore unresolved local lambdas
                } // try
            } // if
        } // for

        for (AssignExpr a : m.findAll(AssignExpr.class)) {
            if (a.getValue().isLambdaExpr()) {
                String varName = null;
                if (a.getTarget().isNameExpr()) {
                    varName = a.getTarget().asNameExpr().getNameAsString();
                } else {
                    if (a.getTarget().isFieldAccessExpr()) {
                        varName = a.getTarget().asFieldAccessExpr().getNameAsString();
                    } // if
                } // if
                if (varName != null) {
                    final String finalVarName = varName;
                    try {
                        tryImplementLambdaSam(a.getValue().asLambdaExpr())
                                .ifPresent(impl -> assignments.add(new LambdaAssignment(finalVarName,
                                        a.getRange().map(r -> r.begin.line).orElse(0), impl)));
                    } catch (RuntimeException e) {
                        // Ignore unresolved local lambdas
                    } // try
                } // if
            } // if
        } // for

        assignments.sort(Comparator.comparingInt(LambdaAssignment::lineNumber));
        return assignments;
    } // extractMethodLambdaAssignments

    /**
     * Resolves a canonical method key using the declaring type's binary name and erased binary parameter names,
     * matching JDI's {@code declaringType().name()} and {@code argumentTypes().stream().map(Type::name)}.
     *
     * @param owner Declaring type's binary name.
     * @param m MethodDeclaration AST node.
     * @return Canonical method key.
     */
    private static String resolveMethodSignature(String owner, MethodDeclaration m) {
        String params;
        try {
            ResolvedMethodDeclaration resolved = m.resolve();
            params = IntStream.range(0, resolved.getNumberOfParams())
                    .mapToObj(i -> erasedBinaryName(resolved.getParam(i).getType()))
                    .collect(Collectors.joining(","));
        } catch (RuntimeException t) {
            params = m.getParameters().stream()
                    .map(p -> p.getType().asString() + (p.isVarArgs() ? "[]" : ""))
                    .collect(Collectors.joining(","));
        } // try
        return String.format("%s.%s(%s)", owner, m.getNameAsString(), params);
    } // resolveMethodSignature

    /**
     * Formats a resolved parameter type as JDI's {@code Type.name()}: erased, binary for reference types, with
     * trailing {@code []} for array dimensions (including varargs).
     *
     * @param type Resolved parameter type.
     * @return Erased binary type name matching JDI.
     */
    private static String erasedBinaryName(ResolvedType type) {
        ResolvedType erased = type.erasure();
        while (erased.isTypeVariable()) {
            erased = erased.erasure();
        } // while
        if (erased.isArray()) {
            return erasedBinaryName(erased.asArrayType().getComponentType()) + "[]";
        } // if
        if (erased.isReferenceType()) {
            return AstTypeResolver.binaryName(erased.asReferenceType().getTypeDeclaration().orElseThrow());
        } // if
        return erased.describe();
    } // erasedBinaryName

    /**
     * Finds lambda implementation for a variable.
     *
     * @param assignments List of assignments.
     * @param varName Variable name.
     * @param currentLine Current line.
     * @return Optional containing lambda implementation string.
     */
    private static Optional<String> findLambdaImplementation(List<LambdaAssignment> assignments, String varName,
            int currentLine) {
        return assignments.stream().filter(la -> la.variableName().equals(varName) && la.lineNumber() <= currentLine)
                .reduce((first, second) -> second).map(LambdaAssignment::lambdaImplementation)
                .or(() -> assignments.stream().filter(la -> la.variableName().equals(varName)).findFirst()
                        .map(LambdaAssignment::lambdaImplementation));
    } // findLambdaImplementation

} // SourceAnalysis
