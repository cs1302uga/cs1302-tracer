package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.internal.trace.AstTypeResolver;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourcePreparationTest {
    @Test
    void preparedSourcesOwnCompilationUntilClosed() throws Exception {
        Path classes;
        try (var prepared = SourcePreparation.prepare(
                "public class Main { public static void main(String[] args) {} }", Optional.empty(),
                SourcePreparation.Discovery.SUBMITTED_ONLY)) {
            classes = prepared.compilation().classPath();
            assertThat(classes.resolve("Main.class")).exists();
            assertThat(prepared.compilation().mainClass()).isEqualTo("Main");
            assertThat(prepared.units()).hasSize(1);
            assertThat(prepared.units().getFirst().getType(0).getNameAsString()).isEqualTo("Main");
        }
        assertThat(classes).doesNotExist();
    }

    @Test
    void neighborDiscoverySharesOneTypeSolverAndSkipsUnusedSources(@TempDir Path root) throws Exception {
        Path pkg = Files.createDirectories(root.resolve("sample"));
        String source = "package sample; public class Main { public static void main(String[] args) { Used.ping(); } }";
        Path input = Files.writeString(pkg.resolve("Main.java"), source);
        Files.writeString(pkg.resolve("Used.java"), "package sample; class Used { static void ping() {} }");
        Files.writeString(pkg.resolve("Unused.java"), "package sample; class Unused {}");
        Files.write(pkg.resolve("Invalid.java"), new byte[] {(byte) 0xff});
        Files.writeString(pkg.resolve("notes.txt"), "not java");
        Files.createDirectories(pkg.resolve("dir.java"));
        try (var prepared = SourcePreparation.prepare(source, Optional.of(input),
                SourcePreparation.Discovery.NEIGHBORS)) {
            assertThat(prepared.units()).extracting(unit -> unit.getType(0).getNameAsString())
                    .containsExactlyInAnyOrder("Main", "Used");
            assertThat(prepared.compilation().classPath().resolve("sample/Unused.class")).doesNotExist();
            var sharedSolver = prepared.units().getFirst().getData(AstTypeResolver.TYPE_SOLVER);
            var sharedBinaries = prepared.units().getFirst().getData(AstTypeResolver.BINARY_TYPES);
            assertThat(prepared.units()).allSatisfy(unit -> {
                assertThat(unit.getData(AstTypeResolver.TYPE_SOLVER)).isSameAs(sharedSolver);
                assertThat(unit.getData(AstTypeResolver.BINARY_TYPES)).isSameAs(sharedBinaries);
            });
        }
        var parsed = CompilationHelper.parseSources(source, Optional.of(input));
        var walked = SourcePreparation.discoverAllCompilationUnits(parsed.files(), List.of(root), List.of(root));
        assertThat(walked).extracting(unit -> unit.getType(0).getNameAsString())
                .containsExactlyInAnyOrder("Main", "Used", "Unused");
        var walkedSolver = walked.getFirst().getData(AstTypeResolver.TYPE_SOLVER);
        assertThat(walked).allSatisfy(unit -> assertThat(unit.getData(AstTypeResolver.TYPE_SOLVER))
                .isSameAs(walkedSolver));
        String standalone = "package sample; public class Standalone { public static void main(String[] args) {} }";
        Path standaloneInput = Files.writeString(pkg.resolve("Standalone.java"), standalone);
        try (var prepared = SourcePreparation.prepare(standalone, Optional.of(standaloneInput),
                SourcePreparation.Discovery.SUBMITTED_ONLY)) {
            assertThat(prepared.units()).hasSize(1);
        }
    }

    @Test
    void compiledSourceFallbackResolvesOtherSubmittedFiles() throws Exception {
        String source = "// --- Main.java ---\n"
                + "public class Main extends Parent { public static void main(String[] args) {} }\n"
                + "// --- Parent.java ---\nclass Parent {}\n";
        try (var prepared = SourcePreparation.prepare(source, Optional.empty(),
                SourcePreparation.Discovery.NEIGHBORS_OR_COMPILED)) {
            assertThat(prepared.units().getFirst().getType(0).asClassOrInterfaceDeclaration()
                    .getExtendedTypes().get(0).resolve().describe()).isEqualTo("Parent");
        }
    }

    @Test
    void defaultPackageFileParsesOnlyCompiledSiblingsWithoutWalkingFolder(@TempDir Path flat) throws Exception {
        String driver = "public class Main { public static void main(String[] args) { Helper.ping(); } }";
        Path driverFile = Files.writeString(flat.resolve("Main.java"), driver);
        Files.writeString(flat.resolve("Helper.java"), "public class Helper { public static void ping() {} }");
        Files.writeString(flat.resolve("Unused.java"), "public class Unused {}");
        Files.writeString(flat.resolve("DuplicateMain.java"), "public class Main {}");
        Files.writeString(flat.resolve("Scratch.java"), "public class Scratch { int broken = ; }");
        Path nested = Files.createDirectories(flat.resolve("nested"));
        Files.writeString(nested.resolve("Deep.java"), "package nested; public class Deep {}");

        try (var prepared = SourcePreparation.prepare(driver, Optional.of(driverFile),
                SourcePreparation.Discovery.NEIGHBORS)) {
            assertThat(prepared.compilation().compiledClassNames()).contains("Main", "Helper");
            assertThat(prepared.compilation().sourceRoots()).containsExactly(flat.toAbsolutePath().normalize());
            assertThat(prepared.units()).extracting(unit -> unit.getType(0).getNameAsString())
                    .containsExactlyInAnyOrder("Main", "Helper");
        }

        // Delimited bundle in the same folder does not infer the folder as a default-package root.
        String bundle = "// --- Main.java ---\n" + driver + "\n";
        Path bundleFile = Files.writeString(flat.resolve("bundle.txt"), bundle);
        assertThatThrownBy(() -> SourcePreparation.prepare(bundle, Optional.of(bundleFile),
                SourcePreparation.Discovery.NEIGHBORS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Helper");
    }

    @Test
    void explicitSourceRootsOverrideInferenceAndSupportMultipleRoots(@TempDir Path root) throws Exception {
        Path src = Files.createDirectories(root.resolve("src"));
        Path appDir = Files.createDirectories(src.resolve("cs1302/app"));
        Path utilDir = Files.createDirectories(src.resolve("cs1302/util"));
        String mismatchedDriver = """
                package app;
                import cs1302.util.Helper;
                public class Driver {
                    public static void main(String[] args) {
                        System.out.println(Helper.msg());
                    }
                }
                """;
        Path driverFile = Files.writeString(appDir.resolve("Driver.java"), mismatchedDriver);
        Files.writeString(utilDir.resolve("Helper.java"), """
                package cs1302.util;
                public class Helper {
                    public static String msg() {
                        return "util";
                    }
                }
                """);

        try (var prepared = SourcePreparation.prepare(mismatchedDriver, Optional.of(driverFile),
                SourcePreparation.Discovery.NEIGHBORS, TraceClassPath.empty(), List.of(src, src))) {
            assertThat(prepared.compilation().compiledClassNames()).contains("app.Driver", "cs1302.util.Helper");
            assertThat(prepared.compilation().sourceRoots()).containsExactly(src.toAbsolutePath().normalize());
            assertThat(prepared.units()).extracting(unit -> unit.getType(0).getNameAsString())
                    .containsExactlyInAnyOrder("Driver", "Helper");
        }

        // Two-root Maven layout: src/test/java uses src/main/java.
        Path mainRoot = Files.createDirectories(root.resolve("mvn/src/main/java"));
        Path testRoot = Files.createDirectories(root.resolve("mvn/src/test/java"));
        Files.createDirectories(mainRoot.resolve("cs1302/util"));
        Files.createDirectories(testRoot.resolve("cs1302/app"));
        Files.writeString(mainRoot.resolve("cs1302/util/Helper.java"), """
                package cs1302.util;
                public class Helper {
                    public static String msg() {
                        return "from-main";
                    }
                }
                """);
        String testDriver = """
                package cs1302.app;
                import cs1302.util.Helper;
                public class Driver extends Helper {
                    public static void main(String[] args) {
                        System.out.println(msg());
                    }
                }
                """;
        Path testDriverFile = Files.writeString(testRoot.resolve("cs1302/app/Driver.java"), testDriver);

        try (var prepared = SourcePreparation.prepare(testDriver, Optional.of(testDriverFile),
                SourcePreparation.Discovery.NEIGHBORS, TraceClassPath.empty(), List.of(mainRoot, testRoot))) {
            assertThat(prepared.compilation().compiledClassNames()).contains("cs1302.app.Driver", "cs1302.util.Helper");
            assertThat(prepared.compilation().sourceRoots()).containsExactly(
                    mainRoot.toAbsolutePath().normalize(), testRoot.toAbsolutePath().normalize());
            assertThat(prepared.units().getFirst().getType(0).asClassOrInterfaceDeclaration()
                    .getExtendedTypes().get(0).resolve().describe()).isEqualTo("cs1302.util.Helper");
        }
    }

    @Test
    void explicitSourceRootsValidateExistenceDirectoryAndDiscoveryPolicy(@TempDir Path root) throws Exception {
        String source = "public class Main { public static void main(String[] args) {} }";
        Path file = Files.writeString(root.resolve("Main.java"), source);
        Path missing = root.resolve("missing");

        assertThatThrownBy(() -> SourcePreparation.prepare(source, Optional.of(file),
                SourcePreparation.Discovery.NEIGHBORS, TraceClassPath.empty(), List.of(missing)))
                .isInstanceOf(NoSuchFileException.class)
                .hasMessageContaining("missing");

        assertThatThrownBy(() -> SourcePreparation.prepare(source, Optional.of(file),
                SourcePreparation.Discovery.NEIGHBORS, TraceClassPath.empty(), List.of(file)))
                .isInstanceOf(NotDirectoryException.class)
                .hasMessageContaining("Main.java");

        assertThatThrownBy(() -> SourcePreparation.prepare(source, Optional.of(file),
                SourcePreparation.Discovery.SUBMITTED_ONLY, TraceClassPath.empty(), List.of(root)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("neighboring-source discovery");

        var parsed = CompilationHelper.parseSources(source, Optional.of(file));
        assertThatThrownBy(() -> SourcePreparation.prepareParsed(parsed, Optional.of(file),
                SourcePreparation.Discovery.NEIGHBORS, TraceClassPath.empty(), List.of(missing)))
                .isInstanceOf(NoSuchFileException.class);
    }
}
