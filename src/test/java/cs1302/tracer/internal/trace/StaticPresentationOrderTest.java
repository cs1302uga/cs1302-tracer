package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.DebuggerEventTest.captureCall;
import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.jdi.Field;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.ReferenceType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for the documented presentation order of captured static fields. */
class StaticPresentationOrderTest {

    private static final SourceAnalysis SOURCE = SourceAnalysis
            .from(Arrays.asList((com.github.javaparser.ast.CompilationUnit) null));

    private static Field field(String name) {
        return field(name, true);
    }

    private static Field field(String name, boolean isStatic) {
        return mirror(Field.class, Map.of("isStatic", isStatic, "isFinal", false, "typeName", "int", "name", name));
    }

    private static ReferenceType type(String name, int value, String... fields) {
        return type(name, value, Arrays.stream(fields).map(StaticPresentationOrderTest::field).toList(), List.of());
    }

    /**
     * Mocks a loaded class whose declared fields are {@code declared}; {@code allFields()} also reports
     * {@code inherited}, as JDI does for supertype fields.
     */
    private static ReferenceType type(String name, int value, List<Field> declared, List<Field> inherited) {
        IntegerValue primitive = mirror(IntegerValue.class, Map.of("value", value));
        List<Field> all = new ArrayList<>(declared);
        all.addAll(inherited);
        return mirror(ReferenceType.class,
                Map.of("name", name, "fields", declared, "allFields", all, "getValue", primitive));
    }

    @SuppressWarnings("unchecked")
    private static List<ExecutionSnapshot.Field> statics(List<ReferenceType> loadedClasses) throws Exception {
        return (List<ExecutionSnapshot.Field>) captureCall("collectStatics",
                new Class<?>[] { Iterable.class, SourceAnalysis.class, HeapInspection.class }, loadedClasses, SOURCE,
                new HeapInspection(null, new ReifiedTypeMetadata(null)));
    }

    private static List<String> names(List<ReferenceType> loadedClasses) throws Exception {
        return statics(loadedClasses).stream().map(ExecutionSnapshot.Field::identifier).toList();
    }

    private static void permute(List<ReferenceType> prefix, List<ReferenceType> rest,
            List<List<ReferenceType>> result) {
        if (rest.isEmpty()) {
            result.add(List.copyOf(prefix));
        } // if
        for (int i = 0; i < rest.size(); i++) {
            List<ReferenceType> nextPrefix = new ArrayList<>(prefix);
            nextPrefix.add(rest.get(i));
            List<ReferenceType> nextRest = new ArrayList<>(rest);
            nextRest.remove(i);
            permute(nextPrefix, nextRest, result);
        } // for
    } // permute

    @Test
    void everyPrepareOrderProducesBinaryNameOrder() throws Exception {
        List<ReferenceType> types = List.of(type("Visa", 1, "NETWORK"), type("PaymentProcessor", 2, "FEE_PERCENTAGE"),
                type("PayPal", 3, "LABEL"));
        List<List<ReferenceType>> orders = new ArrayList<>();
        permute(List.of(), types, orders);
        assertThat(orders).hasSize(6);
        for (List<ReferenceType> order : orders) {
            assertThat(names(order)).as("input %s", order.stream().map(ReferenceType::name).toList())
                    .containsExactly("PayPal.LABEL", "PaymentProcessor.FEE_PERCENTAGE", "Visa.NETWORK");
        } // for
    }

    @Test
    void classNamesCompareByUtf16CodeUnitsWithoutLocaleRules() throws Exception {
        List<ReferenceType> types = new ArrayList<>(List.of(type("Main", 1, "a"), type("Main$Alpha", 2, "a"),
                type("Main$10", 3, "a"), type("Main$2", 4, "a"), type("MainB", 5, "a"), type("Zulu", 6, "a"),
                type("apple", 7, "a"), type("cs1302.Foo", 8, "a")));
        Collections.reverse(types);
        Collections.swap(types, 1, 5);
        assertThat(names(types)).containsExactly("Main.a", "Main$10.a", "Main$2.a", "Main$Alpha.a", "MainB.a",
                "Zulu.a", "apple.a", "cs1302.Foo.a");
    }

    @Test
    void fieldsKeepTheirTraversalOrderWithinEachClass() throws Exception {
        assertThat(names(List.of(type("Y", 1, "z", "a"), type("X", 2, "b", "a", "c"))))
                .containsExactly("X.b", "X.a", "X.c", "Y.z", "Y.a");
    }

    @Test
    void supertypeFieldsReportedOnlyByAllFieldsAreNotCaptured() throws Exception {
        Field inherited = field("FEE_PERCENTAGE");
        ReferenceType declaring = type("PaymentProcessor", 2, List.of(inherited), List.of());
        ReferenceType subclass = type("Visa", 1, List.of(field("NETWORK")), List.of(inherited));
        assertThat(names(List.of(subclass, declaring))).containsExactly("PaymentProcessor.FEE_PERCENTAGE",
                "Visa.NETWORK");
        assertThat(names(List.of(type("MyEx", 0, List.of(), List.of(field("serialVersionUID")))))).isEmpty();
    }

    @Test
    void instanceFieldsAreNotCaptured() throws Exception {
        ReferenceType type = type("Point", 1, List.of(field("x", false), field("ORIGIN"), field("y", false)),
                List.of());
        assertThat(names(List.of(type))).containsExactly("Point.ORIGIN");
    }

    @Test
    void sameBinaryNamesKeepTheirInputOrder() throws Exception {
        ReferenceType first = type("Dup", 1, "value");
        ReferenceType second = type("Dup", 2, "value");
        List<ExecutionSnapshot.Field> forward = statics(List.of(second, type("A", 0, "value"), first));
        assertThat(forward).extracting(ExecutionSnapshot.Field::identifier)
                .containsExactly("A.value", "Dup.value", "Dup.value");
        assertThat(forward).extracting(ExecutionSnapshot.Field::value).containsExactly(
                new TraceValue.Primitive.Integer(0), new TraceValue.Primitive.Integer(2),
                new TraceValue.Primitive.Integer(1));
        assertThat(statics(List.of(first, second))).extracting(ExecutionSnapshot.Field::value)
                .containsExactly(new TraceValue.Primitive.Integer(1), new TraceValue.Primitive.Integer(2));
    }

    @Test
    void sortingDoesNotMutateTheLoadedClassCollection() throws Exception {
        List<ReferenceType> loaded = new ArrayList<>(List.of(type("B", 1, "b"), type("A", 2, "a")));
        assertThat(names(loaded)).containsExactly("A.a", "B.b");
        assertThat(loaded).extracting(ReferenceType::name).containsExactly("B", "A");
    }
}
