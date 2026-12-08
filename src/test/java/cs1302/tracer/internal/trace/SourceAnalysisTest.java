package cs1302.tracer.internal.trace;

import static org.assertj.core.api.Assertions.assertThat;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SourceAnalysisTest {

    @Test
    void observationsMatchOverloadsAndSelectLambdaAtCapturedLine() {
        String code = """
                class Example {
                    void run(int value) {
                        final int fixed = 1;
                        Runnable action = () -> System.out.println(1);
                        action = () -> System.out.println(2);
                    }
                    void run(String value) { int fixed = 2; }
                }
                """;
        var config = new ParserConfiguration()
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver()));
        var source = new JavaParser(config).parse(code).getResult().orElseThrow();
        var analysis = SourceAnalysis.from(List.of(source));
        var first = analysis.observations("Example", "run", List.of("int"), 4);
        assertThat(first.isFinal("fixed")).isTrue();
        assertThat(first.lambdaImplementation("action")).contains("void run() {\n    System.out.println(1);\n}");
        assertThat(analysis.observations("Example", "run", List.of("int"), 5)
                .lambdaImplementation("action")).contains("void run() {\n    System.out.println(2);\n}");
        assertThat(analysis.observations("Example", "run", List.of("int"), 1)
                .lambdaImplementation("action")).contains("void run() {\n    System.out.println(1);\n}");
        var overload = analysis.observations("Example", "run", List.of("java.lang.String"), 7);
        assertThat(overload.isFinal("fixed")).isFalse();
        assertThat(overload.lambdaImplementation("action")).isEmpty();
    }

    @Test
    @DisplayName("empty analysis provides default safe instances")
    void testEmptyAnalysis() {
        SourceAnalysis empty = SourceAnalysis.empty();
        assertThat(empty.parsedSources()).isEmpty();
        assertThat(empty.astTypeResolver()).isNotNull();
        assertThat(empty.observations("Foo", "run", List.of(), 1).isFinal("x")).isFalse();
        assertThat(empty.observations("Foo", "run", List.of(), 1).lambdaImplementation("x")).isEmpty();
        assertThat(empty.findStaticLambdaImplementation("Foo", "bar")).isEmpty();
        assertThat(empty.findStaticLambdaImplementation(null, "bar")).isEmpty();
        assertThat(empty.findStaticLambdaImplementation("Foo", null)).isEmpty();

        assertThat(SourceAnalysis.from(null)).isSameAs(empty);
        assertThat(SourceAnalysis.from(List.of())).isSameAs(empty);
        assertThat(SourceAnalysis.from(Arrays.asList((CompilationUnit) null))).isSameAs(empty);
    } // testEmptyAnalysis

    @Test
    @DisplayName("indexes compilation unit declarations and static lambdas")
    void testSourceIndexing() {
        String code = """
                package sample;
                import java.util.function.Function;

                public class Example {
                    static Function<Integer, Integer> doubler = x -> x * 2;
                    Function<Integer, Integer> instanceDoubler = x -> x * 4;

                    public static void main(String[] args) {
                        final int factor = 3;
                        Function<Integer, Integer> tripler = y -> y * factor;
                    }
                }
                """;
        var config = new ParserConfiguration().setLanguageLevel(LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver()));
        CompilationUnit cu = new JavaParser(config).parse(code).getResult().orElseThrow();
        SourceAnalysis analysis = SourceAnalysis.from(List.of(cu));

        assertThat(analysis.parsedSources()).containsExactly(cu);

        assertThat(analysis.findStaticLambdaImplementation("sample.Example", "doubler")).isPresent();
        // Keys are binary names only; a simple name no longer matches a packaged class.
        assertThat(analysis.findStaticLambdaImplementation("Example", "doubler")).isEmpty();
        // Instance lambda fields should not be indexed as static lambdas
        assertThat(analysis.findStaticLambdaImplementation("sample.Example", "instanceDoubler")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Example", "instanceDoubler")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Example", "nonexistent")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation(null, "doubler")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Example", null)).isEmpty();

        assertThat(analysis.astTypeResolver()).isNotNull();
        var observations = analysis.observations("sample.Example", "main", List.of("java.lang.String[]"), 10);
        assertThat(observations.isFinal("factor")).isTrue();
        assertThat(observations.lambdaImplementation("tripler")).isPresent();
    } // testSourceIndexing

    @Test
    @DisplayName("tolerates unresolved lambda symbols without throwing")
    void testIsolatesLambdaResolutionFailures() {
        // Parse without symbol solver so calculateResolvedType throws UnsolvedSymbolException or IllegalStateException
        String unresolvedCode = """
                package sample;
                public class Unresolved {
                    static UnknownSam lambda = x -> x;
                    void test() {
                        UnknownSam localLambda = x -> x;
                        localLambda = x -> x;
                        this.lambda = x -> x;
                    }
                }
                """;
        CompilationUnit cu = new JavaParser().parse(unresolvedCode).getResult().orElseThrow();
        SourceAnalysis analysis = SourceAnalysis.from(List.of(cu));

        assertThat(analysis.findStaticLambdaImplementation("sample.Unresolved", "lambda")).isEmpty();
        assertThat(analysis.observations("sample.Unresolved", "test", List.of(), 6)
                .lambdaImplementation("localLambda")).isEmpty();
    } // testIsolatesLambdaResolutionFailures

    @Test
    @DisplayName("indexes static lambdas by the declaring type's binary name for every member type kind")
    void indexesStaticLambdasByDeclaringBinaryName() {
        String code = """
                package p;
                import java.util.function.IntUnaryOperator;

                public class Main {
                    static IntUnaryOperator TOP = x -> x + 1;
                    static class Inner { static IntUnaryOperator F = x -> x + 2; }
                    interface Iface {
                        IntUnaryOperator G = x -> x + 3;
                        class InIface { static IntUnaryOperator H = x -> x + 4; }
                    }
                    enum E { A; static IntUnaryOperator EF = x -> x + 5; }
                    enum WithBody { B { static IntUnaryOperator EB = x -> x + 6; }; }
                    record R(int v) { static IntUnaryOperator RF = x -> x + 7; }
                    @interface Ann { IntUnaryOperator AF = x -> x + 8; }
                    static class Weird$Name { static IntUnaryOperator W = x -> x + 9; }
                    void m() {
                        class Local {
                            static IntUnaryOperator L = x -> x + 10;
                            static class Deep { static IntUnaryOperator D = x -> x + 13; }
                        }
                        Object anon = new Object() { static IntUnaryOperator AN = x -> x + 11; };
                    }
                }
                interface TopI { IntUnaryOperator T = x -> x + 12; }
                """;
        SourceAnalysis analysis = SourceAnalysis.from(List.of(parse(code)));

        assertThat(analysis.findStaticLambdaImplementation("p.Main", "TOP")).hasValueSatisfying(
                text -> assertThat(text).contains("x + 1"));
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Inner", "F")).hasValueSatisfying(
                text -> assertThat(text).contains("x + 2"));
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Iface", "G")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Iface$InIface", "H")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$E", "EF")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$R", "RF")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Ann", "AF")).hasValueSatisfying(
                text -> assertThat(text).contains("x + 8"));
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Weird$Name", "W")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("p.TopI", "T")).isPresent();

        // Dotted and simple names are not binary names.
        assertThat(analysis.findStaticLambdaImplementation("p.Main.Inner", "F")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Inner", "F")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "TOP")).isEmpty();
        // Local types, anonymous classes, and enum constant bodies have compiler-numbered names.
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Local", "L")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$1Local", "L")).isEmpty();
        // A member type nested in a local type inherits its compiler-numbered prefix.
        assertThat(analysis.findStaticLambdaImplementation("p.Main$1Local$Deep", "D")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$Local$Deep", "D")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$1", "AN")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$WithBody$1", "EB")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("p.Main$WithBody", "EB")).isEmpty();
    } // indexesStaticLambdasByDeclaringBinaryName

    @Test
    @DisplayName("a same-named class in another package or nesting never borrows a static lambda")
    void sameSimpleNameDoesNotBorrowAnotherClassLambda() {
        CompilationUnit packaged = parse("""
                package a;
                import java.util.function.IntUnaryOperator;
                class Util { static IntUnaryOperator F = x -> x; }
                """);
        CompilationUnit plain = parse("""
                import java.util.function.IntUnaryOperator;
                class Util { static IntUnaryOperator F = null; }
                class Main { static class Util { static IntUnaryOperator F = x -> x + 1; } }
                """);
        SourceAnalysis analysis = SourceAnalysis.from(List.of(packaged, plain));

        assertThat(analysis.findStaticLambdaImplementation("Util", "F")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("a.Util", "F")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("Main$Util", "F")).hasValueSatisfying(
                text -> assertThat(text).contains("x + 1"));
    } // sameSimpleNameDoesNotBorrowAnotherClassLambda

    @Test
    @DisplayName("static lambdas record their declarator lines and skip fields also assigned on those lines")
    void staticLambdasRecordDeclaratorLinesAndRejectSameLineStores() {
        String code = """
                import java.util.function.IntUnaryOperator;
                class Main {
                    static int[] slots = new int[1];
                    static { F = x -> x; slots[0] = 1; }
                    static IntUnaryOperator F
                        = x -> x + 1, G = x -> x + 2;
                    static { G = F; }
                    static IntUnaryOperator S = x -> x + 3; static { S = F; }
                    static IntUnaryOperator B = x -> x + 4;
                    static { other.B = null; }
                    static IntUnaryOperator A = x -> x + 5; static { Main.A = F; }
                    static Main other;
                }
                """;
        SourceAnalysis analysis = SourceAnalysis.from(List.of(parse(code)));
        var lambdas = analysis.staticLambdas("Main");

        // Assignments before (line 4) and after (line 7) the declarators, to other names, and to array elements.
        assertThat(lambdas.get("F")).satisfies(f -> {
            assertThat(f.implementation()).contains("x + 1");
            assertThat(f.firstLine()).isEqualTo(5);
            assertThat(f.lastLine()).isEqualTo(6);
        });
        assertThat(lambdas.get("G")).satisfies(g -> {
            assertThat(g.firstLine()).isEqualTo(6);
            assertThat(g.lastLine()).isEqualTo(6);
        });
        assertThat(lambdas.get("B").firstLine()).isEqualTo(9);
        // A simple-name or field-access store on a declarator line makes the initializer's store ambiguous.
        assertThat(lambdas).doesNotContainKeys("S", "A");
        assertThat(analysis.findStaticLambdaImplementation("Main", "S")).isEmpty();
        assertThat(analysis.staticLambdas("Other")).isEmpty();

        var f = lambdas.get("F");
        assertThat(f.declares(4)).isFalse();
        assertThat(f.declares(5)).isTrue();
        assertThat(f.declares(6)).isTrue();
        assertThat(f.declares(7)).isFalse();
    } // staticLambdasRecordDeclaratorLinesAndRejectSameLineStores

    @Test
    @DisplayName("same-line stores outside the static initializer do not hide a static lambda")
    void sameLineStoresOutsideTheStaticInitializerAreIgnored() {
        String code = """
                import java.util.function.IntBinaryOperator;
                import java.util.function.IntUnaryOperator;
                class Main {
                    static IntBinaryOperator M = (a, b) -> {
                        int M = a; if (b > M) M = b; return M; };
                    static Runnable R = () -> { R = null; };
                    static IntUnaryOperator Q = x -> x + 1; void q() { Q = null; }
                    static IntUnaryOperator P = x -> x + 2; Main() { P = null; }
                    static IntUnaryOperator N = x -> x + 3; static class In { static { N = null; } }
                    static IntUnaryOperator O = x -> x + 4; static Object o = new Object() { { O = null; } };
                    static IntUnaryOperator E = x -> x + 5; int e = (E = null) == null ? 0 : 1;
                }
                """;
        var lambdas = SourceAnalysis.from(List.of(parse(code))).staticLambdas("Main");

        // Lambda bodies, a method, a constructor, a member type, and an anonymous class run outside <clinit>.
        assertThat(lambdas.get("M").implementation()).contains("M = b");
        assertThat(lambdas).containsKeys("R", "Q", "P", "N", "O");
        // An instance field initializer of the declaring type still counts, conservatively.
        assertThat(lambdas).doesNotContainKey("E");
    } // sameLineStoresOutsideTheStaticInitializerAreIgnored

    @Test
    @DisplayName("a static lambda declarator without a source range is not indexed")
    void staticLambdaWithoutSourceRangeIsSkipped() {
        CompilationUnit unit = parse("""
                import java.util.function.IntUnaryOperator;
                class Main { static IntUnaryOperator F = x -> x + 1; }
                """);
        unit.findFirst(com.github.javaparser.ast.body.VariableDeclarator.class).orElseThrow().setRange(null);
        assertThat(SourceAnalysis.from(List.of(unit)).staticLambdas("Main")).isEmpty();
    } // staticLambdaWithoutSourceRangeIsSkipped

    @Test
    @DisplayName("static method-reference initializers reconstruct as pass-through SAM methods")
    void staticMethodReferencesReconstructAllSupportedForms() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                class Box<T> {
                    T value;
                    <U> Box(U ignored, T value) { this.value = value; }
                    Box(T value) { this.value = value; }
                    T get() { return value; }
                }
                class Plain {
                    <U> Plain(U value) {}
                }
                class Dual {
                    static String show(int a, int b) { return a + ":" + b; }
                    String show(int b) { return "inst:" + b; }
                    String fmt(String prefix, Object... rest) { return prefix + rest.length; }
                }
                class Outer {
                    static class Nested {
                        Nested() {}
                    }
                    static class GenNested<T> {
                        T val;
                        GenNested(T val) { this.val = val; }
                    }
                }
                interface Host {
                    class Member {
                        Member() {}
                    }
                }
                record Point(int x, int y) {}
                interface StringOp extends UnaryOperator<String> {}
                class Main {
                    @FunctionalInterface interface PairOp { int combine(int a, int b); }
                    @FunctionalInterface interface NamedStr { String run(String a); }
                    static String STR = "hello";
                    static String arg0 = "hi ";
                    static String makeStr() { return "abc"; }
                    static String makeStr(String s) { return s; }
                    static String join(String sep, String... parts) { return sep + String.join(sep, parts); }

                    static IntUnaryOperator ABS = Math::abs;
                    static PairOp SUM = Integer::sum;
                    static Supplier<List<String>> EMPTY = Collections::<String>emptyList;
                    static Comparator<Integer> CMP = Integer::compareTo;
                    static ToIntFunction<String> UNBOUND_LEN = String::length;
                    static BiFunction<String, Integer, String> UNBOUND_OVERLOAD = String::substring;
                    static BiConsumer<List<String>, String> UNBOUND_VOID = List::add;
                    static Function<Box<String>, String> GEN_UNBOUND = Box<String>::get;
                    static IntFunction<String> STATIC_TO_STR = Integer::toString;
                    static BiFunction<Integer, Integer, String> DUAL_STATIC = Dual::show;
                    static BiFunction<Dual, Integer, String> DUAL_INST = Dual::show;
                    static Function<Object, String> OBJ_TO_STR = Object::toString;
                    static Function<List<String>, String> IFACE_OBJ = List::toString;
                    static UnaryOperator<int[]> ARR_CLONE = int[]::clone;
                    static IntSupplier BOUND_LEN = STR::length;
                    static Consumer<String> BOUND_VOID = System.out::println;
                    static UnaryOperator<String> BOUND_LIT = "hi "::concat;
                    static StringOp INHERITED_SAM = "hi "::concat;
                    static IntSupplier BOUND_CALL = makeStr()::length;
                    static UnaryOperator<String> BOUND_COLLIDE = arg0::concat;
                    static NamedStr BOUND_NAME_COLLIDE = makeStr(STR)::concat;
                    static Supplier<List<String>> CTOR_DIAMOND = ArrayList::new;
                    static IntFunction<ArrayList<String>> CTOR_ARG = ArrayList::new;
                    static Supplier<ArrayList<String>> CTOR_EXPLICIT = ArrayList<String>::new;
                    static Supplier<StringBuilder> CTOR_NONGEN = StringBuilder::new;
                    static BiFunction<Integer, Integer, Point> CTOR_RECORD = Point::new;
                    static BiFunction<Integer, String, Box<String>> CTOR_TYPE_ARGS = Box<String>::<Integer>new;
                    static Function<Integer, Plain> CTOR_PLAIN_TYPE_ARGS = Plain::<Integer>new;
                    static Supplier<Outer.Nested> CTOR_STATIC_NESTED = Outer.Nested::new;
                    static Function<String, Outer.GenNested<String>> CTOR_GEN_NESTED = Outer.GenNested::new;
                    static Supplier<Host.Member> CTOR_IFACE_MEMBER = Host.Member::new;
                    static IntFunction<int[]> ARR_1D = int[]::new;
                    static IntFunction<int[][]> ARR_2D = int[][]::new;
                    static BiFunction<String, String, String> VARARGS_ELEM = Main::join;
                    static BiFunction<String, String[], String> VARARGS_ARR = Main::join;
                    static UnaryOperator<String> VARARGS_ZERO = Main::join;
                    static BiFunction<Dual, String, String> VARARGS_INST = Dual::fmt;
                    static Comparator<? super Integer> WILD_SUPER = Integer::compareTo;
                    static Supplier<? extends List<String>> WILD_EXT = ArrayList::new;
                    static Supplier<?> WILD_UNBOUNDED = StringBuilder::new;
                    @SuppressWarnings("rawtypes")
                    static Supplier RAW_SUP = ArrayList::new;
                    static IntUnaryOperator AMBIG = Math::abs; static { AMBIG = null; }
                }
                """;
        var analysis = SourceAnalysis.from(List.of(parse(code)));
        assertThat(analysis.findStaticLambdaImplementation("Main", "ABS")).hasValueSatisfying(
                s -> assertThat(s).contains("int applyAsInt(int ").contains("return Math.abs("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "SUM")).hasValueSatisfying(
                s -> assertThat(s).contains("int combine(int a, int b)").contains("return Integer.sum(a, b);"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "EMPTY")).hasValueSatisfying(
                s -> assertThat(s).contains("java.util.List<java.lang.String> get()")
                        .contains("return Collections.<String>emptyList();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CMP")).hasValueSatisfying(
                s -> assertThat(s).contains("int compare(java.lang.Integer ").contains(".compareTo("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "UNBOUND_LEN")).hasValueSatisfying(
                s -> assertThat(s).contains("int applyAsInt(java.lang.String ").contains(".length();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "UNBOUND_OVERLOAD")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(java.lang.String ").contains(".substring("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "UNBOUND_VOID")).hasValueSatisfying(
                s -> assertThat(s).contains("void accept(java.util.List<java.lang.String> ")
                        .contains(".add(").doesNotContain("return "));
        assertThat(analysis.findStaticLambdaImplementation("Main", "GEN_UNBOUND")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(Box<java.lang.String> ").contains(".get();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "STATIC_TO_STR")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(int ").contains("return Integer.toString("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "DUAL_STATIC")).hasValueSatisfying(
                s -> assertThat(s).contains("return Dual.show("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "DUAL_INST")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(Dual ").contains(".show(")
                        .doesNotContain("Dual.show("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "OBJ_TO_STR")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(java.lang.Object ").contains(".toString();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "IFACE_OBJ")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(java.util.List<java.lang.String> ")
                        .contains(".toString();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "ARR_CLONE")).hasValueSatisfying(
                s -> assertThat(s).contains("int[] apply(int[] ").contains(".clone();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_LEN")).hasValueSatisfying(
                s -> assertThat(s).contains("int getAsInt()").contains("return STR.length();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_VOID")).hasValueSatisfying(
                s -> assertThat(s).contains("void accept(java.lang.String ")
                        .contains("System.out.println(").doesNotContain("return "));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_LIT")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(java.lang.String ")
                        .contains("return \"hi \".concat("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "INHERITED_SAM")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.String apply(java.lang.String ")
                        .contains("return \"hi \".concat("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_CALL")).hasValueSatisfying(
                s -> assertThat(s).contains("return makeStr().length();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_COLLIDE")).hasValueSatisfying(
                s -> assertThat(s).contains("return arg0.concat(p0);").contains("(java.lang.String p0)"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "BOUND_NAME_COLLIDE")).hasValueSatisfying(
                s -> assertThat(s).contains("return makeStr(STR).concat(a);"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_DIAMOND")).hasValueSatisfying(
                s -> assertThat(s).contains("java.util.List<java.lang.String> get()")
                        .contains("return new ArrayList<>();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_ARG")).hasValueSatisfying(
                s -> assertThat(s).contains("return new ArrayList<>(").doesNotContain("new ArrayList<>()"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_EXPLICIT")).hasValueSatisfying(
                s -> assertThat(s).contains("return new ArrayList<String>();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_NONGEN")).hasValueSatisfying(
                s -> assertThat(s).contains("return new StringBuilder();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_RECORD")).hasValueSatisfying(
                s -> assertThat(s).contains("Point apply(java.lang.Integer ").contains("return new Point("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_TYPE_ARGS")).hasValueSatisfying(
                s -> assertThat(s).contains("return new <Integer> Box<String>("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_PLAIN_TYPE_ARGS")).hasValueSatisfying(
                s -> assertThat(s).contains("return new <Integer> Plain("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_STATIC_NESTED")).hasValueSatisfying(
                s -> assertThat(s).contains("return new Outer.Nested();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_GEN_NESTED")).hasValueSatisfying(
                s -> assertThat(s).contains("return new Outer.GenNested<>("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "CTOR_IFACE_MEMBER")).hasValueSatisfying(
                s -> assertThat(s).contains("return new Host.Member();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "ARR_1D")).hasValueSatisfying(
                s -> assertThat(s).contains("int[] apply(int ").contains("return new int["));
        assertThat(analysis.findStaticLambdaImplementation("Main", "ARR_2D")).hasValueSatisfying(
                s -> assertThat(s).contains("int[][] apply(int ").contains("][];"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_ELEM")).hasValueSatisfying(
                s -> assertThat(s).contains("return Main.join("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_ARR")).hasValueSatisfying(
                s -> assertThat(s).contains("return Main.join("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_ZERO")).hasValueSatisfying(
                s -> assertThat(s).contains("return Main.join("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_INST")).hasValueSatisfying(
                s -> assertThat(s).contains(".fmt(").doesNotContain("Dual.fmt("));
        assertThat(analysis.findStaticLambdaImplementation("Main", "WILD_SUPER")).hasValueSatisfying(
                s -> assertThat(s).contains("int compare(java.lang.Integer "));
        assertThat(analysis.findStaticLambdaImplementation("Main", "WILD_EXT")).hasValueSatisfying(
                s -> assertThat(s).contains("java.util.List<java.lang.String> get()"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "WILD_UNBOUNDED")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.Object get()"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "RAW_SUP")).hasValueSatisfying(
                s -> assertThat(s).contains("java.lang.Object get()").contains("return new ArrayList<>();"));
        assertThat(analysis.findStaticLambdaImplementation("Main", "AMBIG")).isEmpty();
    } // staticMethodReferencesReconstructAllSupportedForms

    @Test
    @DisplayName("unsupported or ambiguous static method references are skipped gracefully")
    void unsupportedOrAmbiguousStaticMethodReferencesAreSkipped() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                class Helper {
                    static String needTwo(String a, String b, int... rest) { return a + b; }
                    static String exactTwo(String a, String b) { return a + b; }
                }
                class Main {
                    static Object NOT_SAM = Math::abs;
                    static int PRIM_TARGET = Math::abs;
                    static Supplier<int[]> BAD_ARR_CTOR = int[]::new;
                    static Supplier<int[]> BAD_ARR_METH = int[]::clone;
                    static Function<Integer, String> AMBIG_TO_STR = Integer::toString;
                    static Function<String, String> MISSING_METHOD = String::doesNotExist;
                    static Function<String, String> WRONG_ARITY = Helper::exactTwo;
                    static Function<List<String>, String> MISSING_IFACE_METHOD = List::doesNotExist;
                    static Function<String, String> VARARGS_TOO_FEW = Helper::needTwo;
                    static BiFunction<Integer, String, String> VARARGS_BAD_FIXED = Helper::needTwo;
                    static BiFunction<String, String, String> VARARGS_OK = Helper::needTwo;
                    static Function<String[], String> VARARGS_BAD_ONE = Helper::needTwo;
                    static IntFunction<String> PRIM_SCOPE = int::toString;
                    @FunctionalInterface interface TriStr { String apply(String a, String b, String c); }
                    static TriStr VARARGS_BAD_TAIL = Helper::needTwo;
                }
                """;
        var analysis = SourceAnalysis.from(List.of(parse(code)));
        assertThat(analysis.findStaticLambdaImplementation("Main", "NOT_SAM")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "PRIM_TARGET")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "BAD_ARR_CTOR")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "BAD_ARR_METH")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "AMBIG_TO_STR")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "MISSING_METHOD")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "WRONG_ARITY")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "MISSING_IFACE_METHOD")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_TOO_FEW")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_BAD_FIXED")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_OK")).isPresent();
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_BAD_ONE")).isEmpty();
        assertThat(analysis.findStaticLambdaImplementation("Main", "VARARGS_BAD_TAIL")).isEmpty();
    } // unsupportedOrAmbiguousStaticMethodReferencesAreSkipped

    @Test
    @DisplayName("observations use binary declaring names and erased binary parameter names")
    void observationsUseBinaryDeclaringNamesAndErasedBinaryParameters() {
        String code = """
                package p;
                import java.util.List;
                import java.util.Map;
                import java.util.function.IntUnaryOperator;

                public class Main {
                    static class Inner {
                        void work(List<String> items, Map.Entry<String, Integer> entry) {
                            final int nestedFinal = 1;
                            IntUnaryOperator nestedFn = x -> x + nestedFinal;
                        }
                        static class Deep {
                            void handle(Inner one, Inner[] many, Inner... more) {
                                final int deepFinal = 2;
                                IntUnaryOperator deepFn = x -> x + deepFinal;
                            }
                        }
                    }
                    class Member {
                        <T, U extends Number, V extends U> void generic(T a, U b, V c, T... rest) {
                            final int tvFinal = 3;
                            IntUnaryOperator tvFn = x -> x + tvFinal;
                        }
                    }
                    interface Iface {
                        default void prim(int a, int[] b, int... c) {
                            final int ifaceFinal = 4;
                            IntUnaryOperator ifaceFn = x -> x + ifaceFinal;
                        }
                    }
                    enum Kind {
                        A {
                            void run() {
                                final int bodyOnly = 99;
                            }
                        };
                        void run() {
                            final int enumFinal = 5;
                            IntUnaryOperator enumFn = x -> x + enumFinal;
                        }
                    }
                    record Rec(int v) {
                        void show() {
                            final int recFinal = 6;
                            IntUnaryOperator recFn = x -> x + recFinal;
                        }
                    }
                    static class Weird$Name {
                        void dollar() {
                            final int dollarFinal = 7;
                            IntUnaryOperator dollarFn = x -> x + dollarFinal;
                        }
                    }
                    void run() {
                        final int outerFinal = 8;
                        IntUnaryOperator outerFn = x -> x + outerFinal;
                        Runnable r = new Runnable() {
                            @Override
                            public void run() {
                                final int anonOnly = 9;
                            }
                        };
                        class Local {
                            void run() {
                                final int localOnly = 10;
                            }
                        }
                    }
                }
                """;
        SourceAnalysis analysis = SourceAnalysis.from(List.of(parse(code)));

        var inner = analysis.observations("p.Main$Inner", "work",
                List.of("java.util.List", "java.util.Map$Entry"), 11);
        assertThat(inner.isFinal("nestedFinal")).isTrue();
        assertThat(inner.lambdaImplementation("nestedFn")).hasValueSatisfying(s -> assertThat(s).contains("nestedFinal"));
        // Dotted owner and generic parameter syntax must not match.
        assertThat(analysis.observations("p.Main.Inner", "work",
                List.of("java.util.List", "java.util.Map$Entry"), 11).isFinal("nestedFinal")).isFalse();
        assertThat(analysis.observations("p.Main$Inner", "work",
                List.of("java.util.List<java.lang.String>", "java.util.Map.Entry<java.lang.String,java.lang.Integer>"),
                11).isFinal("nestedFinal")).isFalse();

        var deep = analysis.observations("p.Main$Inner$Deep", "handle",
                List.of("p.Main$Inner", "p.Main$Inner[]", "p.Main$Inner[]"), 16);
        assertThat(deep.isFinal("deepFinal")).isTrue();
        assertThat(deep.lambdaImplementation("deepFn")).hasValueSatisfying(s -> assertThat(s).contains("deepFinal"));

        var member = analysis.observations("p.Main$Member", "generic",
                List.of("java.lang.Object", "java.lang.Number", "java.lang.Number", "java.lang.Object[]"), 23);
        assertThat(member.isFinal("tvFinal")).isTrue();
        assertThat(member.lambdaImplementation("tvFn")).hasValueSatisfying(s -> assertThat(s).contains("tvFinal"));

        var iface = analysis.observations("p.Main$Iface", "prim", List.of("int", "int[]", "int[]"), 29);
        assertThat(iface.isFinal("ifaceFinal")).isTrue();
        assertThat(iface.lambdaImplementation("ifaceFn")).hasValueSatisfying(s -> assertThat(s).contains("ifaceFinal"));

        var enumRun = analysis.observations("p.Main$Kind", "run", List.of(), 40);
        assertThat(enumRun.isFinal("enumFinal")).isTrue();
        assertThat(enumRun.isFinal("bodyOnly")).isFalse();
        assertThat(enumRun.lambdaImplementation("enumFn")).hasValueSatisfying(s -> assertThat(s).contains("enumFinal"));

        var rec = analysis.observations("p.Main$Rec", "show", List.of(), 46);
        assertThat(rec.isFinal("recFinal")).isTrue();
        assertThat(rec.lambdaImplementation("recFn")).hasValueSatisfying(s -> assertThat(s).contains("recFinal"));

        var dollar = analysis.observations("p.Main$Weird$Name", "dollar", List.of(), 52);
        assertThat(dollar.isFinal("dollarFinal")).isTrue();
        assertThat(dollar.lambdaImplementation("dollarFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("dollarFinal"));

        var outerRun = analysis.observations("p.Main", "run", List.of(), 58);
        assertThat(outerRun.isFinal("outerFinal")).isTrue();
        assertThat(outerRun.lambdaImplementation("outerFn"))
                .hasValueSatisfying(s -> assertThat(s).contains("outerFinal"));
        assertThat(analysis.observations("p.Main$1", "run", List.of(), 62).isFinal("anonOnly")).isFalse();
        assertThat(analysis.observations("p.Main$1Local", "run", List.of(), 67).isFinal("localOnly")).isFalse();
    } // observationsUseBinaryDeclaringNamesAndErasedBinaryParameters

    @Test
    @DisplayName("unresolved method fallback preserves binary owner and varargs array suffix")
    void observationsFallbackPreservesOwnerAndVarargsWhenSymbolsAreUnresolved() {
        String code = """
                package p;
                class Main {
                    static class Inner {
                        void f(Unknown a, Unknown... b) {
                            final int marker = 1;
                        }
                    }
                }
                """;
        CompilationUnit cu = new JavaParser().parse(code).getResult().orElseThrow();
        SourceAnalysis analysis = SourceAnalysis.from(List.of(cu));
        assertThat(analysis.observations("p.Main$Inner", "f", List.of("Unknown", "Unknown[]"), 5)
                .isFinal("marker")).isTrue();
        assertThat(analysis.observations("p.Main.Inner", "f", List.of("Unknown", "Unknown[]"), 5)
                .isFinal("marker")).isFalse();
    } // observationsFallbackPreservesOwnerAndVarargsWhenSymbolsAreUnresolved

    /**
     * Parses Java 21 source with reflection-based symbol resolution.
     *
     * @param code Source text.
     * @return Parsed compilation unit.
     */
    private static CompilationUnit parse(String code) {
        var config = new ParserConfiguration().setLanguageLevel(LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(new ReflectionTypeSolver()));
        return new JavaParser(config).parse(code).getResult().orElseThrow();
    } // parse
} // SourceAnalysisTest
