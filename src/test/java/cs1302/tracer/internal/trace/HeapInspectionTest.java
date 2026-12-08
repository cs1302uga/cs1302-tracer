package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.*;
import com.sun.jdi.*;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceSession;
import java.lang.reflect.Proxy;
import java.util.*;
import org.junit.jupiter.api.Test;

class HeapInspectionTest {
    private static ObjectReference node(long id, Map<String, ObjectReference> children, List<Long> observed) {
        var type = (ReferenceType) Proxy.newProxyInstance(ReferenceType.class.getClassLoader(),
                new Class<?>[] { ReferenceType.class }, (self, method, arguments) -> switch (method.getName()) {
                case "name" -> "Node";
                case "allFields" -> {
                    observed.add(id);
                    yield children.keySet().stream().map(name -> mirror(Field.class,
                            Map.of("name", name, "typeName", "Node", "isStatic", false, "isFinal", false))).toList();
                }
                default -> null;
                });
        return (ObjectReference) Proxy.newProxyInstance(ObjectReference.class.getClassLoader(),
                new Class<?>[] { ObjectReference.class }, (self, method, arguments) -> switch (method.getName()) {
                case "uniqueID" -> id;
                case "referenceType", "type" -> type;
                case "getValue" -> throw new AssertionError("Fields must be read in one batch");
                case "getValues" -> {
                    var batch = new HashMap<Field, Value>();
                    for (Object field : (List<?>) arguments[0])
                        batch.put((Field) field, children.get(((Field) field).name()));
                    yield batch;
                }
                default -> null;
                });
    }

    /** Array fake whose elements are their indexes; records every range read and rejects per-element reads. */
    private static ArrayReference indexedArray(int length, List<List<Integer>> reads) {
        var type = mirror(ReferenceType.class, Map.of("name", "int[]"));
        return (ArrayReference) Proxy.newProxyInstance(ArrayReference.class.getClassLoader(),
                new Class<?>[] { ArrayReference.class }, (self, method, arguments) -> switch (method.getName()) {
                case "uniqueID" -> 1L;
                case "referenceType", "type" -> type;
                case "length" -> length;
                case "getValues" -> {
                    int start = (Integer) arguments[0];
                    int count = (Integer) arguments[1];
                    reads.add(List.of(start, count));
                    var values = new ArrayList<Value>();
                    for (int i = start; i < start + count; i++)
                        values.add(mirror(IntegerValue.class, Map.of("value", i)));
                    yield values;
                }
                case "getValue" -> throw new AssertionError("Elements must be read in chunks");
                default -> null;
                });
    }

    @Test
    void objectFieldsAreReadInOneRequestAndFieldlessObjectsIssueNone() {
        var reads = new ArrayList<List<String>>();
        var nextField = mirror(Field.class, Map.of("name", "next", "typeName", "Node", "isStatic", false, "isFinal", false));
        var sizeField = mirror(Field.class, Map.of("name", "size", "typeName", "int", "isStatic", false, "isFinal", false));
        var withFields = mirror(ReferenceType.class, Map.of("name", "Node", "allFields", List.of(nextField, sizeField)));
        var fieldless = mirror(ReferenceType.class, Map.of("name", "Empty", "allFields", List.of()));
        java.util.function.BiFunction<Long, ReferenceType, ObjectReference> object = (id, type) -> (ObjectReference) Proxy
                .newProxyInstance(ObjectReference.class.getClassLoader(), new Class<?>[] { ObjectReference.class },
                        (self, method, arguments) -> switch (method.getName()) {
                        case "uniqueID" -> id;
                        case "referenceType", "type" -> type;
                        case "getValues" -> {
                            var batch = new HashMap<Field, Value>();
                            reads.add(((List<?>) arguments[0]).stream().map(field -> ((Field) field).name()).toList());
                            batch.put(sizeField, mirror(IntegerValue.class, Map.of("value", 7)));
                            yield batch;
                        }
                        case "getValue" -> throw new AssertionError("Fields must be read in one batch");
                        default -> null;
                        });
        var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
        inspection.encounter(object.apply(1L, withFields));
        inspection.encounter(object.apply(2L, fieldless));
        var heap = inspection.finish();
        assertThat(reads).containsExactly(List.of("next", "size"));
        assertThat(((TraceValue.Object) heap.get(1L)).fields()).extracting(ExecutionSnapshot.Field::value)
                .containsExactly(new TraceValue.Null(), new TraceValue.Primitive.Integer(7));
        assertThat(((TraceValue.Object) heap.get(2L)).fields()).isEmpty();
    }

    @Test
    void arraysAreReadInBoundedOrderedChunks() {
        int chunk = HeapInspection.ARRAY_READ_CHUNK;
        var reads = new ArrayList<List<Integer>>();
        var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
        inspection.encounter(indexedArray(2 * chunk + 1, reads));
        var elements = ((TraceValue.List) inspection.finish().get(1L)).value();
        assertThat(reads).containsExactly(List.of(0, chunk), List.of(chunk, chunk), List.of(2 * chunk, 1));
        assertThat(elements).hasSize(2 * chunk + 1);
        for (int i = 0; i < elements.size(); i++)
            assertThat(elements.get(i)).isEqualTo(new TraceValue.Primitive.Integer(i));

        reads.clear();
        var empty = new HeapInspection(null, new ReifiedTypeMetadata(null));
        empty.encounter(indexedArray(0, reads));
        assertThat(((TraceValue.List) empty.finish().get(1L)).value()).isEmpty();
        assertThat(reads).isEmpty();
    }

    @Test
    void overBudgetArrayStopsBeforeAnyElementRead() {
        var reads = new ArrayList<List<Integer>>();
        try (var session = new TraceSession(TraceLimits.unlimited().toBuilder().elements(3).build(),
                InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            assertThatThrownBy(() -> {
                inspection.encounter(indexedArray(4, reads));
                inspection.finish();
            }).isInstanceOf(TraceSession.Stopped.class);
            assertThat(session.stopReason()).isEqualTo("element_limit");
            assertThat(reads).isEmpty();
        }
    }

    @Test
    void rootsAndDescendantsShareIdentityAndFollowFifoInspectionAcrossCycles() {
        var observed = new ArrayList<Long>();
        var firstFields = new LinkedHashMap<String, ObjectReference>();
        var childFields = new LinkedHashMap<String, ObjectReference>();
        var first = node(1, firstFields, observed);
        var child = node(2, childFields, observed);
        var secondRoot = node(3, Map.of(), observed);
        firstFields.put("child", child);
        childFields.put("parent", first);
        var arrayType = mirror(ReferenceType.class, Map.of("name", "Node[]"));
        var array = mirror(ArrayReference.class, Map.of("uniqueID", 4L, "referenceType", arrayType,
                "length", 3, "getValue", child));
        var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
        inspection.encounter(null);
        inspection.encounter(first);
        inspection.encounter(secondRoot);
        inspection.encounter(array);
        inspection.encounter(first);
        var heap = inspection.finish();
        assertThat(observed).containsExactly(1L, 3L, 2L);
        assertThat(heap).containsOnlyKeys(1L, 2L, 3L, 4L);
        assertThat(((TraceValue.List) heap.get(4L)).value())
                .isEqualTo(List.of(new TraceValue.Reference(2L), new TraceValue.Reference(2L), new TraceValue.Reference(2L)));
    }

    @Test
    void cyclicArrayIsCapturedOnceWithoutRecursing() {
        var type = mirror(ReferenceType.class, Map.of("name", "Object[]"));
        var attributes = new HashMap<String, Object>(Map.of("uniqueID", 1L, "referenceType", type, "length", 1));
        var array = mirror(ArrayReference.class, attributes);
        attributes.put("getValue", array);
        var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
        inspection.encounter(array);
        assertThat(inspection.finish()).containsOnlyKeys(1L).extractingByKey(1L)
                .isEqualTo(new TraceValue.List("Object[]", List.of(new TraceValue.Reference(1L))));
    }

    @Test
    void sourceLambdaOverridesQueuedInspectionAndLaterSourceObservationsReplaceEarlierOnes() {
        var reference = mirror(ObjectReference.class,
                Map.of("uniqueID", 1L, "referenceType", new AssertionError("Source lambda must skip JDI inspection")));
        try (var session = new TraceSession(TraceLimits.unlimited().toBuilder().heapObjects(1).build(),
                InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            inspection.encounter(reference);
            inspection.sourceLambda(reference, "first");
            inspection.sourceLambda(reference, "second");
            assertThat(inspection.finish()).containsExactly(Map.entry(1L, new TraceValue.Lambda("second")));
            assertThat(session.stopReason()).isNull();
        }
    }

    @Test
    void exactlyAtObjectBudgetAllowsAliasesAndOneMoreIdentityStopsBeforeInspection() {
        var observed = new ArrayList<Long>();
        var first = node(1, Map.of(), observed);
        var second = node(2, Map.of(), observed);
        try (var session = new TraceSession(TraceLimits.unlimited().toBuilder().heapObjects(1).build(),
                InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            inspection.encounter(first);
            inspection.encounter(first);
            assertThat(inspection.finish()).containsOnlyKeys(1L);
            assertThat(session.stopReason()).isNull();
        }
        observed.clear();
        try (var session = new TraceSession(TraceLimits.unlimited().toBuilder().heapObjects(1).build(),
                InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            inspection.encounter(first);
            assertThatThrownBy(() -> inspection.encounter(second)).isInstanceOf(TraceSession.Stopped.class);
            assertThat(session.stopReason()).isEqualTo("heap_limit");
            assertThat(observed).isEmpty();
            assertThat(session.snapshots()).isEmpty();
        }
    }

    @Test
    void repeatedLambdaTextStillConsumesElementBudgetBeforeReplacingItsValue() {
        var reference = mirror(ObjectReference.class, Map.of("uniqueID", 1L));
        try (var session = new TraceSession(TraceLimits.unlimited().toBuilder().elements(3).build(),
                InspectionPolicy.FIELDS, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            inspection.sourceLambda(reference, "abc");
            assertThatThrownBy(() -> inspection.sourceLambda(reference, "d")).isInstanceOf(TraceSession.Stopped.class);
            assertThat(session.stopReason()).isEqualTo("element_limit");
            assertThat(session.snapshots()).isEmpty();
        }
    }

    /** Class type fake whose superclass chain follows {@code names}, outermost subclass first. */
    private static ClassType classChain(String... names) {
        ClassType type = null;
        for (int i = names.length - 1; i >= 0; i--) {
            var attributes = new HashMap<String, Object>(Map.of("name", names[i], "isEnum", false,
                    "signature", "L" + names[i].replace('.', '/') + ";", "allInterfaces", List.of(),
                    "allFields", new AssertionError("Opaque types must not enumerate fields")));
            if (type != null)
                attributes.put("superclass", type);
            type = mirror(ClassType.class, attributes);
        }
        return type;
    }

    /** Object fake of the given type that rejects field reads. */
    private static ObjectReference opaque(long id, ClassType type) {
        var vm = mirror(VirtualMachine.class, Map.of("classesByName", List.of()));
        return mirror(ObjectReference.class, Map.of("uniqueID", id, "referenceType", type, "type", type,
                "virtualMachine", vm, "getValues", new AssertionError("Opaque objects must not read fields")));
    }

    private static Map<Long, TraceValue> inspect(InspectionPolicy policy, TraceLimits limits,
            List<ObjectReference> objects) {
        try (var session = new TraceSession(limits, policy, true)) {
            session.beginSnapshot();
            var inspection = new HeapInspection(null, new ReifiedTypeMetadata(null));
            objects.forEach(inspection::encounter);
            var heap = inspection.finish();
            assertThat(session.stopReason()).isNull();
            return heap;
        }
    }

    @Test
    void fieldOnlyInspectionKeepsReflectiveRuntimeObjectsOpaque() {
        var objects = List.of(opaque(1, classChain("java.lang.Class", "java.lang.Object")),
                opaque(2, classChain("jdk.internal.loader.ClassLoaders$AppClassLoader",
                        "jdk.internal.loader.BuiltinClassLoader", "java.security.SecureClassLoader",
                        "java.lang.ClassLoader", "java.lang.Object")),
                opaque(3, classChain("Loader", "java.net.URLClassLoader", "java.security.SecureClassLoader",
                        "java.lang.ClassLoader", "java.lang.Object")),
                opaque(4, classChain("java.lang.Module", "java.lang.Object")),
                opaque(5, classChain("java.lang.ModuleLayer", "java.lang.Object")),
                opaque(6, classChain("java.lang.ClassLoader")));
        // One element and exactly six identities: opaque entries charge only their admission, as trusted ones do.
        var heap = inspect(InspectionPolicy.FIELDS,
                TraceLimits.unlimited().toBuilder().elements(1).heapObjects(6).build(), objects);
        assertThat(heap).isEqualTo(Map.of(1L, new TraceValue.Object("java.lang.Class", List.of()),
                2L, new TraceValue.Object("jdk.internal.loader.ClassLoaders$AppClassLoader", List.of()),
                3L, new TraceValue.Object("Loader", List.of()),
                4L, new TraceValue.Object("java.lang.Module", List.of()),
                5L, new TraceValue.Object("java.lang.ModuleLayer", List.of()),
                6L, new TraceValue.Object("java.lang.ClassLoader", List.of())));

        // JDK instances take the same shape that trusted inspection gives JDK platform objects.
        var jdk = objects.stream().filter(object -> object.uniqueID() != 3).toList();
        var trusted = inspect(InspectionPolicy.TRUSTED, TraceLimits.unlimited(), jdk);
        jdk.forEach(object -> assertThat(trusted.get(object.uniqueID())).isEqualTo(heap.get(object.uniqueID())));
    }

    @Test
    void fieldOnlyInspectionStillReadsFieldsOfUnrelatedSubclasses() {
        var size = mirror(Field.class, Map.of("name", "size", "typeName", "int", "isStatic", false, "isFinal", false));
        var type = mirror(ClassType.class, Map.of("name", "Box", "isEnum", false, "allFields", List.of(size),
                "superclass", mirror(ClassType.class, Map.of("name", "java.lang.Object", "isEnum", false))));
        var box = mirror(ObjectReference.class, Map.of("uniqueID", 1L, "referenceType", type, "type", type,
                "getValue", mirror(IntegerValue.class, Map.of("value", 7))));
        var heap = inspect(InspectionPolicy.FIELDS, TraceLimits.unlimited(), List.of(box));
        assertThat(((TraceValue.Object) heap.get(1L)).fields()).extracting(ExecutionSnapshot.Field::value)
                .containsExactly(new TraceValue.Primitive.Integer(7));
    }

    @Test
    void mapEntryArraysAreReadInBoundedChunks() {
        var reads = new ArrayList<List<Integer>>();
        var mapContract = mirror(InterfaceType.class, Map.of());
        var vm = (VirtualMachine) Proxy.newProxyInstance(VirtualMachine.class.getClassLoader(),
                new Class<?>[] { VirtualMachine.class }, (self, method, args) -> method.getName().equals("classesByName")
                        && args[0].equals("java.util.Map") ? List.of(mapContract) : List.of());
        var keyVal = mirror(StringReference.class, Map.of("uniqueID", 10L, "referenceType",
                mirror(ReferenceType.class, Map.of("name", "java.lang.String")), "value", "k"));
        var entryType = mirror(ClassType.class, Map.of("name", "java.util.HashMap$Node",
                "concreteMethodByName", mirror(Method.class, Map.of("name", "getKey", "signature",
                        "()Ljava/lang/Object;", "declaringType", mirror(ReferenceType.class,
                                Map.of("name", "java.util.HashMap$Node"))))));
        var entry = mirror(ObjectReference.class, Map.of("uniqueID", 2L, "referenceType", entryType, "type", entryType,
                "virtualMachine", vm, "invokeMethod", keyVal));
        var entriesArray = (ArrayReference) Proxy.newProxyInstance(ArrayReference.class.getClassLoader(),
                new Class<?>[] { ArrayReference.class }, (self, method, args) -> switch (method.getName()) {
                case "length" -> 2;
                case "getValues" -> {
                    int start = (Integer) args[0];
                    int count = (Integer) args[1];
                    reads.add(List.of(start, count));
                    yield List.of(entry, entry);
                }
                case "getValue" -> throw new AssertionError("Map entry arrays must be read in chunks");
                default -> null;
                });
        var entrySetType = mirror(ClassType.class, Map.of("concreteMethodByName",
                mirror(Method.class, Map.of("name", "toArray", "signature", "()[Ljava/lang/Object;",
                        "declaringType", mirror(ReferenceType.class, Map.of("name", "Set"))))));
        var entrySet = mirror(ObjectReference.class, Map.of("referenceType", entrySetType, "virtualMachine", vm,
                "invokeMethod", entriesArray));
        var mapType = mirror(ClassType.class, Map.of("name", "java.util.HashMap", "signature", "Ljava/util/HashMap;",
                "allInterfaces", List.of(mapContract), "concreteMethodByName",
                mirror(Method.class, Map.of("name", "entrySet", "signature", "()Ljava/util/Set;",
                        "declaringType", mirror(ReferenceType.class, Map.of("name", "java.util.HashMap"))))));
        var mapObject = mirror(ObjectReference.class, Map.of("uniqueID", 1L, "referenceType", mapType, "type", mapType,
                "virtualMachine", vm, "invokeMethod", entrySet));
        var heap = inspect(InspectionPolicy.TRUSTED, TraceLimits.unlimited(), List.of(mapObject));
        assertThat(reads).containsExactly(List.of(0, 2));
        assertThat(heap.get(1L)).isInstanceOf(TraceValue.Map.class);
    }

    @Test
    void independentSnapshotsDoNotRetainEarlierHeapOrTypeEvidence() {
        var firstMetadata = new ReifiedTypeMetadata(null);
        firstMetadata.recordFallback(1L, "Node<String>");
        var first = new HeapInspection(null, firstMetadata);
        first.encounter(node(1, Map.of(), new ArrayList<>()));
        assertThat(((TraceValue.Object) first.finish().get(1L)).classFqn()).isEqualTo("Node<String>");
        var second = new HeapInspection(null, new ReifiedTypeMetadata(null));
        second.encounter(node(1, Map.of(), new ArrayList<>()));
        assertThat(((TraceValue.Object) second.finish().get(1L)).classFqn()).isEqualTo("Node");
    }
}
