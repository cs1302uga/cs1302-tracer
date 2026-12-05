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
