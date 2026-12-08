package cs1302.tracer.internal.trace;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.logic.FunctionalInterfaceLogic;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedArrayType;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.resolution.types.ResolvedWildcard;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reconstructs static-field method-reference initializers as pass-through SAM method declarations matching the format
 * produced for lambda initializers.
 */
final class MethodReferenceReconstruction {

    private static final ResolvedReferenceTypeDeclaration OBJECT_DECL =
            new ReflectionTypeSolver(true).solveType("java.lang.Object");
    private static final ResolvedReferenceType OBJECT_TYPE = new ReferenceTypeImpl(OBJECT_DECL);

    /** Prevents utility construction. */
    private MethodReferenceReconstruction() {} // MethodReferenceReconstruction

    /**
     * Converts a static field's method-reference initializer into a valid SAM method implementation.
     *
     * @param ref Method-reference expression.
     * @param declarator Static field declarator providing the target functional interface type.
     * @return Formatted method declaration, or empty if the target SAM or reference kind cannot be resolved.
     */
    static Optional<String> tryImplementSam(MethodReferenceExpr ref, VariableDeclarator declarator) {
        ResolvedType targetType = declarator.getType().resolve();
        Optional<MethodUsage> maybeSam = FunctionalInterfaceLogic.getFunctionalMethod(targetType);
        if (maybeSam.isEmpty()) {
            return Optional.empty();
        } // if
        MethodUsage sam = maybeSam.get();
        ResolvedReferenceType targetRef = targetType.asReferenceType();
        ResolvedReferenceType ownerRef = samOwnerType(targetRef, sam.declaringType());
        boolean rawTarget = targetRef.isRawType();
        String returnType = substitute(sam.returnType(), ownerRef, rawTarget).describe();
        int paramCount = sam.getNoParams();
        List<ResolvedType> paramTypes = new ArrayList<>(paramCount);
        for (int i = 0; i < paramCount; i++) {
            paramTypes.add(substitute(sam.getParamType(i), ownerRef, rawTarget));
        } // for
        List<String> paramNames = chooseParamNames(sam, ref.getScope(), paramCount);
        List<String> paramDecls = new ArrayList<>(paramCount);
        for (int i = 0; i < paramCount; i++) {
            paramDecls.add(paramTypes.get(i).describe() + " " + paramNames.get(i));
        } // for

        Optional<String> callExpr = buildCallExpression(ref, paramTypes, paramNames);
        if (callExpr.isEmpty()) {
            return Optional.empty();
        } // if

        StringBuilder sb = new StringBuilder();
        sb.append(returnType).append(' ').append(sam.getName());
        sb.append(paramDecls.stream().collect(Collectors.joining(", ", "(", ")")));
        sb.append(" {\n");
        if (!returnType.equals("void")) {
            sb.append("return ");
        } // if
        sb.append(callExpr.get()).append(";\n}");

        JavaParser parser = new JavaParser(new ParserConfiguration().setLanguageLevel(LanguageLevel.CURRENT));
        return parser.parseMethodDeclaration(sb.toString()).getResult().map(Object::toString);
    } // tryImplementSam

    /**
     * Resolves the parameterized ancestor of {@code targetRef} that declares the functional method.
     *
     * @param targetRef Target functional interface type.
     * @param owner Declaration owning the SAM.
     * @return Parameterized reference type for {@code owner}.
     */
    private static ResolvedReferenceType samOwnerType(ResolvedReferenceType targetRef,
            ResolvedReferenceTypeDeclaration owner) {
        String ownerName = owner.getQualifiedName();
        if (targetRef.getQualifiedName().equals(ownerName)) {
            return targetRef;
        } // if
        return targetRef.getAllAncestors().stream()
                .filter(ancestor -> ancestor.getQualifiedName().equals(ownerName))
                .findFirst().orElseThrow();
    } // samOwnerType

    /**
     * Substitutes the functional interface's type arguments into a SAM return or parameter type, erasing raw targets
     * and unwrapping top-level wildcards to valid declaration types.
     *
     * @param type SAM return or parameter type.
     * @param ownerRef Parameterized type declaring the SAM.
     * @param rawTarget Whether the static field's target functional interface is raw.
     * @return Resolved type suitable for a method declaration signature and overload matching.
     */
    private static ResolvedType substitute(ResolvedType type, ResolvedReferenceType ownerRef, boolean rawTarget) {
        ResolvedType resolved = rawTarget ? type.erasure() : ownerRef.typeParametersMap().replaceAll(type);
        if (resolved.isWildcard()) {
            ResolvedWildcard wildcard = resolved.asWildcard();
            return wildcard.isBounded() ? wildcard.getBoundedType() : OBJECT_TYPE;
        } // if
        return resolved;
    } // substitute

    /**
     * Builds the pass-through invocation or creation expression for a method or constructor reference.
     *
     * @param ref Method-reference expression.
     * @param paramTypes Substituted SAM parameter types.
     * @param paramNames Ordered SAM parameter names.
     * @return Pass-through expression text, or empty if unsupported or ambiguous.
     */
    private static Optional<String> buildCallExpression(MethodReferenceExpr ref, List<ResolvedType> paramTypes,
            List<String> paramNames) {
        String id = ref.getIdentifier();
        String typeArgs = formatTypeArguments(ref.getTypeArguments());
        if ("new".equals(id)) {
            return buildConstructorExpression(ref.getScope(), typeArgs, paramNames);
        } // if
        return buildMethodCallExpression(ref.getScope(), id, typeArgs, paramTypes, paramNames);
    } // buildCallExpression

    /**
     * Builds a constructor or array-creation expression for a {@code ::new} reference.
     *
     * @param scope Scope expression before {@code ::new}.
     * @param typeArgs Formatted explicit constructor type arguments, or empty string.
     * @param paramNames Ordered SAM parameter names.
     * @return Creation expression text, or empty if the target signature does not match array creation.
     */
    private static Optional<String> buildConstructorExpression(Expression scope, String typeArgs,
            List<String> paramNames) {
        Type astType = ((TypeExpr) scope).getType();
        if (astType.isArrayType()) {
            if (paramNames.size() != 1) {
                return Optional.empty();
            } // if
            int dims = 0;
            Type component = astType;
            while (component.isArrayType()) {
                dims++;
                component = component.asArrayType().getComponentType();
            } // while
            return Optional.of("new " + component + "[" + paramNames.getFirst() + "]" + "[]".repeat(dims - 1));
        } // if
        ResolvedReferenceTypeDeclaration decl = astType.resolve().asReferenceType().getTypeDeclaration().orElseThrow();
        ClassOrInterfaceType classType = astType.asClassOrInterfaceType();
        String diamond = classType.getTypeArguments().isEmpty() && !decl.getTypeParameters().isEmpty() ? "<>" : "";
        String args = String.join(", ", paramNames);
        return Optional.of("new " + typeArgs + astType + diamond + "(" + args + ")");
    } // buildConstructorExpression

    /**
     * Builds a static, unbound-instance, or bound-instance method call expression.
     *
     * @param scope Scope expression before {@code ::}.
     * @param id Referenced method name.
     * @param typeArgs Formatted explicit method type arguments, or empty string.
     * @param paramTypes Substituted SAM parameter types.
     * @param paramNames Ordered SAM parameter names.
     * @return Method call expression text, or empty if a type-scoped reference is ambiguous or unmatched.
     */
    private static Optional<String> buildMethodCallExpression(Expression scope, String id, String typeArgs,
            List<ResolvedType> paramTypes, List<String> paramNames) {
        Optional<ResolvedType> scopeType = resolveTypeScope(scope);
        if (scopeType.isEmpty()) {
            return Optional.of(scope + "." + typeArgs + id + "(" + String.join(", ", paramNames) + ")");
        } // if
        ResolvedType resolved = scopeType.get();
        if (resolved.isArray()) {
            if (paramNames.isEmpty()) {
                return Optional.empty();
            } // if
            String args = String.join(", ", paramNames.subList(1, paramNames.size()));
            return Optional.of(paramNames.getFirst() + "." + typeArgs + id + "(" + args + ")");
        } // if
        if (paramNames.isEmpty()) {
            return Optional.of(scope + "." + typeArgs + id + "()");
        } // if
        ResolvedReferenceType scopeRef = resolved.asReferenceType();
        ResolvedReferenceTypeDeclaration scopeDecl = scopeRef.getTypeDeclaration().orElseThrow();
        boolean staticMatch = hasMatchingMethod(scopeDecl, id, true, paramTypes, 0);
        boolean instanceMatch = isReceiverCompatible(paramTypes.getFirst(), scopeRef)
                && hasMatchingInstanceMethod(scopeDecl, id, paramTypes);
        if (staticMatch == instanceMatch) {
            return Optional.empty();
        } // if
        if (instanceMatch) {
            String args = String.join(", ", paramNames.subList(1, paramNames.size()));
            return Optional.of(paramNames.getFirst() + "." + typeArgs + id + "(" + args + ")");
        } // if
        return Optional.of(scope + "." + typeArgs + id + "(" + String.join(", ", paramNames) + ")");
    } // buildMethodCallExpression

    /**
     * Resolves a method-reference scope when it names a reference or array type rather than a value expression.
     *
     * @param scope Scope expression before {@code ::}.
     * @return Resolved scope type, or empty for a bound receiver expression.
     */
    private static Optional<ResolvedType> resolveTypeScope(Expression scope) {
        if (!(scope instanceof TypeExpr typeExpr)) {
            return Optional.empty();
        } // if
        try {
            ResolvedType resolved = typeExpr.getType().resolve();
            return resolved.isReferenceType() || resolved.isArray() ? Optional.of(resolved) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        } // try
    } // resolveTypeScope

    /**
     * Returns true when the first SAM parameter can serve as the unbound receiver of {@code scopeRef}.
     *
     * @param firstParam Substituted type of the first SAM parameter.
     * @param scopeRef Reference type named before {@code ::}.
     * @return True when {@code firstParam} is a reference subtype of {@code scopeRef}.
     */
    private static boolean isReceiverCompatible(ResolvedType firstParam, ResolvedReferenceType scopeRef) {
        return firstParam.isReferenceType() && scopeRef.erasure().isAssignableBy(firstParam.erasure());
    } // isReceiverCompatible

    /**
     * Checks whether {@code scopeDecl} (or {@code java.lang.Object} for interfaces) has an applicable instance method.
     *
     * @param scopeDecl Target reference type declaration.
     * @param id Method name.
     * @param samParams Substituted SAM parameter types (index 0 is the receiver).
     * @return True if an applicable instance method exists.
     */
    private static boolean hasMatchingInstanceMethod(ResolvedReferenceTypeDeclaration scopeDecl, String id,
            List<ResolvedType> samParams) {
        return hasMatchingMethod(scopeDecl, id, false, samParams, 1)
                || (scopeDecl.isInterface() && hasMatchingMethod(OBJECT_DECL, id, false, samParams, 1));
    } // hasMatchingInstanceMethod

    /**
     * Checks whether {@code decl} exposes a static or instance method named {@code id} matching {@code samParams}
     * starting at {@code offset}.
     *
     * @param decl Type declaration to search.
     * @param id Method name.
     * @param isStatic Whether to match static ({@code true}) or instance ({@code false}) methods.
     * @param samParams Substituted SAM parameter types.
     * @param offset Starting index in {@code samParams} ({@code 0} for static, {@code 1} for unbound instance).
     * @return True if at least one applicable method is found.
     */
    private static boolean hasMatchingMethod(ResolvedReferenceTypeDeclaration decl, String id, boolean isStatic,
            List<ResolvedType> samParams, int offset) {
        for (MethodUsage usage : decl.getAllMethods()) {
            ResolvedMethodDeclaration method = usage.getDeclaration();
            if (method.isStatic() == isStatic && method.getName().equals(id)
                    && matchesParams(method, samParams, offset)) {
                return true;
            } // if
        } // for
        return false;
    } // hasMatchingMethod

    /**
     * Checks whether {@code samParams[offset..]} are compatible with {@code method}'s formal parameters.
     *
     * @param method Candidate method declaration.
     * @param samParams Substituted SAM parameter types.
     * @param offset Starting argument index.
     * @return True when arity and erased parameter types are compatible.
     */
    private static boolean matchesParams(ResolvedMethodDeclaration method, List<ResolvedType> samParams, int offset) {
        int argCount = samParams.size() - offset;
        int paramCount = method.getNumberOfParams();
        if (!method.hasVariadicParameter()) {
            if (argCount != paramCount) {
                return false;
            } // if
            for (int i = 0; i < argCount; i++) {
                if (!isArgCompatible(samParams.get(offset + i), method.getParam(i).getType())) {
                    return false;
                } // if
            } // for
            return true;
        } // if
        int fixedCount = paramCount - 1;
        if (argCount < fixedCount) {
            return false;
        } // if
        for (int i = 0; i < fixedCount; i++) {
            if (!isArgCompatible(samParams.get(offset + i), method.getParam(i).getType())) {
                return false;
            } // if
        } // for
        ResolvedArrayType varargArray = method.getParam(fixedCount).getType().asArrayType();
        if (argCount == paramCount && isArgCompatible(samParams.get(offset + fixedCount), varargArray)) {
            return true;
        } // if
        ResolvedType component = varargArray.getComponentType();
        for (int i = fixedCount; i < argCount; i++) {
            if (!isArgCompatible(samParams.get(offset + i), component)) {
                return false;
            } // if
        } // for
        return true;
    } // matchesParams

    /**
     * Checks erased type assignability between a SAM argument type and a candidate method parameter type.
     *
     * @param arg Substituted SAM argument type.
     * @param formal Candidate method formal parameter type.
     * @return True if {@code formal}'s erasure is assignable from {@code arg}'s erasure.
     */
    private static boolean isArgCompatible(ResolvedType arg, ResolvedType formal) {
        return formal.erasure().isAssignableBy(arg.erasure());
    } // isArgCompatible

    /**
     * Selects SAM parameter names that do not collide with identifiers in the method-reference scope.
     *
     * @param sam Resolved functional method.
     * @param scope Method-reference scope expression.
     * @param paramCount Number of SAM parameters.
     * @return Ordered, collision-free parameter names.
     */
    private static List<String> chooseParamNames(MethodUsage sam, Expression scope, int paramCount) {
        Set<String> used = new HashSet<>();
        for (NameExpr name : scope.findAll(NameExpr.class)) {
            used.add(name.getNameAsString());
        } // for
        if (scope instanceof TypeExpr typeExpr && typeExpr.getType().isClassOrInterfaceType()) {
            ClassOrInterfaceType top = typeExpr.getType().asClassOrInterfaceType();
            while (top.getScope().isPresent()) {
                top = top.getScope().get();
            } // while
            used.add(top.getNameAsString());
        } // if
        List<String> names = new ArrayList<>(paramCount);
        int fallback = 0;
        for (int i = 0; i < paramCount; i++) {
            String candidate = sam.getDeclaration().getParam(i).getName();
            while (used.contains(candidate)) {
                candidate = "p" + fallback++;
            } // while
            used.add(candidate);
            names.add(candidate);
        } // for
        return names;
    } // chooseParamNames

    /**
     * Formats optional explicit method-reference type arguments.
     *
     * @param typeArgs Optional AST type-argument list.
     * @return Formatted {@code <T, ...>} string, or empty string when absent.
     */
    private static String formatTypeArguments(Optional<NodeList<Type>> typeArgs) {
        return typeArgs.map(MethodReferenceReconstruction::formatTypeList).orElse("");
    } // formatTypeArguments

    /**
     * Formats a non-empty list of AST type arguments.
     *
     * @param types Type arguments.
     * @return Angle-bracketed type argument list.
     */
    private static String formatTypeList(NodeList<Type> types) {
        return types.stream().map(Type::asString).collect(Collectors.joining(", ", "<", ">"));
    } // formatTypeList

} // MethodReferenceReconstruction
