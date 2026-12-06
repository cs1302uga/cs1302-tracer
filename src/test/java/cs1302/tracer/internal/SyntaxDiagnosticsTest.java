package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Problem;
import com.github.javaparser.ast.CompilationUnit;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SyntaxDiagnosticsTest {

    private static ParseResult<CompilationUnit> parse(String source) {
        return new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.CURRENT))
                .parse(source);
    }

    @Test
    void utilityConstructorIsPrivate() throws Exception {
        var constructor = SyntaxDiagnostics.class.getDeclaredConstructor();
        assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
        constructor.setAccessible(true);
        constructor.newInstance();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`Parse error. Found  \"String\" <IDENTIFIER>, expected one of  \"!=\" \"%\" \"||\"`"
                + "|`Parse error. Found \"String\" <IDENTIFIER>`",
        "`Parse error. Found <EOF>, expected \"}\"`|`Parse error. Found <EOF>`",
        "`Parse error. Found \"{\"`|`Parse error. Found \"{\"`",
        "`'record' is a restricted identifier, expected elsewhere`|`'record' is a restricted identifier, expected"
                + " elsewhere`" })
    void shortensOnlyParseErrorsToTheTokensFound(String message, String expected) {
        assertThat(SyntaxDiagnostics.message(message)).isEqualTo(expected);
    }

    @Test
    void describesLocatedAndUnlocatedProblemsWithoutStackTraces() {
        List<Problem> problems = parse("public class A {\n  void f() { int x = 1 int y; }\n}\n").getProblems();
        assertThat(problems).singleElement().satisfies(problem -> assertThat(problem.toString())
                .contains("Problem stacktrace"));
        assertThat(SyntaxDiagnostics.describe("dir/A.java", problems))
                .isEqualTo("dir/A.java:2:22: error: Parse error. Found \"int\"");
        assertThat(SyntaxDiagnostics.describe("A.java", new Problem("Unsupported construct", null, null)))
                .isEqualTo("A.java: error: Unsupported construct");
        assertThat(SyntaxDiagnostics.describe("A.java", List.of(new Problem("first", null, null),
                new Problem("second", null, null)))).isEqualTo("A.java: error: first\nA.java: error: second");
    }

    @Test
    void namesUnparsedSourceByItsSinglePublicType() {
        assertThat(SyntaxDiagnostics.unnamed(parse("package app; public class Two { void f() { int x = } }")))
                .isEqualTo("app/Two.java");
        assertThat(SyntaxDiagnostics.unnamed(parse("public class Plain { void f() { int x = } }")))
                .isEqualTo("Plain.java");
        assertThat(SyntaxDiagnostics.unnamed(parse("class Hidden { void f() { int x = } }")))
                .isEqualTo(SyntaxDiagnostics.UNNAMED);
        assertThat(SyntaxDiagnostics.unnamed(parse("invalid Java"))).isEqualTo(SyntaxDiagnostics.UNNAMED);
    }

    @Test
    void reportsJavaParserProblemsWhenJavacCannotReadItsInput() {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        diagnostics.report(diagnostic(Diagnostic.Kind.ERROR, "unread"));
        assertThat(SyntaxDiagnostics.errors(() -> {
            throw new IOException("unreadable");
        }, diagnostics)).isEmpty();
    }

    @Test
    void keepsJavacDiagnosticsOnlyWhenOneIsAnError() {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        diagnostics.report(diagnostic(Diagnostic.Kind.WARNING, "warning"));
        assertThat(SyntaxDiagnostics.errors(() -> { }, diagnostics)).isEmpty();
        diagnostics.report(diagnostic(Diagnostic.Kind.ERROR, "error"));
        assertThat(SyntaxDiagnostics.errors(() -> { }, diagnostics)).containsExactly("warning", "error");
    }

    @Test
    void rejectionPrefersJavacSyntaxErrorsAcrossEveryPart() {
        var unparsed = new SyntaxDiagnostics.Part("one/A.java", "public class A { int x = ; }",
                parse("public class A { int x = ; }"));
        var javacOnly = new SyntaxDiagnostics.Part("B.java", "class B { int y = 1 }", parse("class B { int y = 1 }"));
        assertThat(javacOnly.result().isSuccessful()).isFalse();
        var parsed = new SyntaxDiagnostics.Part("C.java", "class C { int z = ; }", parse("class C {}"));
        assertThat(SyntaxDiagnostics.rejection(List.of(unparsed, parsed, javacOnly)))
                .hasMessageStartingWith(CompilationHelper.COMPILATION_FAILED + "one/A.java:1: error: ")
                .hasMessageContaining("\nC.java:1: error: ").hasMessageContaining("\nB.java:1: error: ");
    }

    private static Diagnostic<JavaFileObject> diagnostic(Diagnostic.Kind kind, String text) {
        return new Diagnostic<>() {
            @Override
            public Kind getKind() {
                return kind;
            }

            @Override
            public JavaFileObject getSource() {
                return null;
            }

            @Override
            public long getPosition() {
                return NOPOS;
            }

            @Override
            public long getStartPosition() {
                return NOPOS;
            }

            @Override
            public long getEndPosition() {
                return NOPOS;
            }

            @Override
            public long getLineNumber() {
                return NOPOS;
            }

            @Override
            public long getColumnNumber() {
                return NOPOS;
            }

            @Override
            public String getCode() {
                return null;
            }

            @Override
            public String getMessage(Locale locale) {
                return text;
            }

            @Override
            public String toString() {
                return text;
            }
        };
    }
}
