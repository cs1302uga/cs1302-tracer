package cs1302.tracer.internal.serialize;

import org.apiguardian.api.API;

import cs1302.tracer.internal.SubmittedSources;
import java.util.function.Supplier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import cs1302.tracer.internal.model.SourceMetadata;
import cs1302.tracer.api.TypeStyle;
import cs1302.tracer.internal.model.pytutor.PyTutorTrace;
import cs1302.tracer.internal.model.pytutor.RenderStackFrame;
import cs1302.tracer.internal.model.pytutor.TraceStep;
import cs1302.tracer.internal.trace.ExecutionSnapshot;
import cs1302.tracer.internal.trace.ExecutionSnapshot.Field;
import cs1302.tracer.internal.trace.ExecutionSnapshot.StackSnapshot;
import cs1302.tracer.internal.trace.ExecutionSnapshot.StackSnapshot.ThisObject;
import cs1302.tracer.internal.trace.TraceValue;
import cs1302.tracer.internal.trace.ValueTraversal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Container class for methods that help serialize a trace into the OnlinePythonTutor format using Gson.
 *
 * @param removeMainArgs True if the args parameter to main should be excluded.
 * @param inlineStrings Whether to replace Python Tutor string references with literal strings
 *     and omit their heap entries.
 * @param removeMethodThis True if this references for method calls should be excluded.
 * @param typeStyle The type qualification style (FQN or SIMPLE).
 * @param includePrimitiveBits Whether to include primitive binary metadata.
 */
@API(status = API.Status.INTERNAL, since = "4.0.0")
public record PyTutorSerializer(boolean removeMainArgs, boolean inlineStrings, boolean removeMethodThis,
        TypeStyle typeStyle, boolean includePrimitiveBits) {

    /**
     * Constructs a serializer without primitive binary metadata.
     * @param removeMainArgs Omit main arguments.
     * @param inlineStrings Whether to render Python Tutor strings as literals instead of heap references.
     * @param removeMethodThis Omit receiver references.
     * @param typeStyle Type-label style.
     */
    public PyTutorSerializer(boolean removeMainArgs, boolean inlineStrings, boolean removeMethodThis,
            TypeStyle typeStyle) {
        this(removeMainArgs, inlineStrings, removeMethodThis, typeStyle, false);
    } // PyTutorSerializer

    /**
     * Constructs a PyTutorSerializer defaulting to fully qualified type names.
     *
     * @param removeMainArgs True if the args parameter to main should be excluded.
     * @param inlineStrings Whether to render Python Tutor strings as literals instead of heap references.
     * @param removeMethodThis True if this references for method calls should be excluded.
     */
    public PyTutorSerializer(boolean removeMainArgs, boolean inlineStrings, boolean removeMethodThis) {
        this(removeMainArgs, inlineStrings, removeMethodThis, TypeStyle.FQN);
    } // PyTutorSerializer

    private static final Gson GSON = new GsonBuilder().registerTypeAdapterFactory(new BinaryMetadataAdapterFactory())
            .serializeNulls().disableHtmlEscaping().create();

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .registerTypeAdapterFactory(new BinaryMetadataAdapterFactory())
            .serializeNulls().disableHtmlEscaping().setPrettyPrinting()
            .create();

    /**
     * Get the configured Gson instance.
     *
     * @return The Gson instance.
     */
    public static Gson getGson() {
        return GSON;
    } // getGson

    /**
     * Get the configured Gson instance with optional pretty-printing.
     *
     * @param pretty True to enable pretty-printing.
     * @return The Gson instance.
     */
    public static Gson getGson(boolean pretty) {
        return pretty ? PRETTY_GSON : GSON;
    } // getGson

    /**
     * Create a {@link PyTutorTrace} model representing the given snapshot.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshot.
     * @param snapshot The snapshot that should be serialized.
     * @return The structured PyTutorTrace model.
     */
    public PyTutorTrace createTrace(String javaSource, ExecutionSnapshot snapshot) {
        return createTrace(javaSource, "", snapshot);
    } // createTrace

    /**
     * Create a {@link PyTutorTrace} model representing the given snapshot and standard input.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshot.
     * @param stdin The standard input string.
     * @param snapshot The snapshot that should be serialized.
     * @return The structured PyTutorTrace model.
     */
    public PyTutorTrace createTrace(String javaSource, String stdin, ExecutionSnapshot snapshot) {
        return createTrace(javaSource, stdin, List.of(), snapshot, SourceMetadata.from(javaSource));
    } // createTrace

    /**
     * Creates a single-snapshot trace from prepared source identity before converting its step.
     * @param source Detached submitted text and identities.
     * @param stdin Standard input.
     * @param args Ordered program arguments.
     * @param snapshot Captured state.
     * @return Python Tutor trace with existing metadata-validation precedence.
     */
    public PyTutorTrace createTrace(SubmittedSources source, String stdin, List<String> args,
            ExecutionSnapshot snapshot) {
        return createTrace(source.code(), stdin, args, snapshot, source.metadata());
    } // createTrace

    /**
     * Create a snapshot trace using source metadata shared by one breakpoint output.
     *
     * @param javaSource The original source code.
     * @param stdin The standard input string.
     * @param args Ordered program arguments.
     * @param snapshot The snapshot that should be serialized.
     * @param metadata The source metadata parsed once for the output.
     * @return The structured PyTutorTrace model.
     */
    public PyTutorTrace createTrace(String javaSource, String stdin, List<String> args, ExecutionSnapshot snapshot,
            SourceMetadata metadata) {
        TraceStep step = createTraceStep(snapshot, true);
        return new PyTutorTrace(javaSource, stdin == null ? "" : stdin, args, List.of(step), "", metadata);
    } // createTrace

    /**
     * Create a {@link PyTutorTrace} model representing a chronological sequence of snapshots.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshots.
     * @param snapshots The list of snapshots in chronological order that should be serialized.
     * @return The structured PyTutorTrace model.
     */
    public PyTutorTrace createTrace(String javaSource, List<ExecutionSnapshot> snapshots) {
        return createTrace(javaSource, "", snapshots);
    } // createTrace

    /**
     * Create a {@link PyTutorTrace} model representing a chronological sequence of snapshots and standard input.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshots.
     * @param stdin The standard input string.
     * @param snapshots The list of snapshots in chronological order that should be serialized.
     * @return The structured PyTutorTrace model.
     */
    public PyTutorTrace createTrace(String javaSource, String stdin, List<ExecutionSnapshot> snapshots) {
        return createTrace(javaSource, stdin, List.of(), snapshots, () -> SourceMetadata.from(javaSource));
    } // createTrace

    /**
     * Creates a chronological trace without reparsing prepared sources.
     * @param source Detached submitted text and identities.
     * @param stdin Standard input.
     * @param args Ordered program arguments.
     * @param snapshots Captured states.
     * @return Python Tutor trace whose metadata is projected after step conversion.
     */
    public PyTutorTrace createTrace(SubmittedSources source, String stdin, List<String> args,
            List<ExecutionSnapshot> snapshots) {
        return createTrace(source.code(), stdin, args, snapshots, source::metadata);
    } // createTrace

    /**
     * Shares sequence conversion while deferring source validation until all steps are converted.
     * @param javaSource Original complete source input.
     * @param stdin Standard input.
     * @param args Ordered program arguments.
     * @param snapshots Captured states.
     * @param metadata Raw or prepared metadata projection, evaluated only at the existing point.
     * @return Python Tutor sequence root.
     */
    private PyTutorTrace createTrace(String javaSource, String stdin, List<String> args,
            List<ExecutionSnapshot> snapshots, Supplier<SourceMetadata> metadata) {
        List<TraceStep> steps = snapshots.stream().map(s -> createTraceStep(s, true)).toList();
        return new PyTutorTrace(javaSource, stdin == null ? "" : stdin, args, steps, "", metadata.get());
    } // createTrace

    /**
     * Create a {@link TraceStep} model representing the given snapshot.
     *
     * @param snapshot The snapshot that should be transformed.
     * @return The structured TraceStep model.
     */
    public TraceStep createTraceStep(ExecutionSnapshot snapshot) {
        return createTraceStep(snapshot, false);
    } // createTraceStep

    /**
     * Create a {@link TraceStep} model representing the given snapshot with multi-file setting.
     *
     * @param snapshot The snapshot that should be transformed.
     * @param isMultiFile Whether to include source file path metadata.
     * @return The structured TraceStep model.
     */
    public TraceStep createTraceStep(ExecutionSnapshot snapshot, boolean isMultiFile) {
        ValueTraversal.validate(snapshot);
        if (snapshot.threads() != null) {
            throw new IllegalArgumentException("Multithread snapshots require modern format");
        } // if
        String currentMethod = snapshot.stack().isEmpty() ? "" : snapshot.stack().getLast().methodName();
        long currentLine = snapshot.stack().isEmpty() ? 0 : snapshot.stack().getLast().methodLine();

        Map<String, Object> serializedStatics = new LinkedHashMap<>();
        List<String> orderedStatics = new ArrayList<>();
        Map<String, Object> globalsAttrs = new LinkedHashMap<>();

        for (Field f : snapshot.statics()) {
            serializedStatics.put(f.identifier(), serializeTraceValue(f.value(), snapshot.heap()));
            orderedStatics.add(f.identifier());
            globalsAttrs.put(f.identifier(), fieldAttributes(f));
        } // for

        Map<Long, String> declaredTypes = collectDeclaredTypes(snapshot);
        Map<String, Object> serializedHeap = serializeHeap(snapshot.heap());
        Map<String, Object> heapAttrs = buildHeapAttrs(snapshot.heap(), declaredTypes);

        List<RenderStackFrame> serializedStack = new ArrayList<>();
        int stackSize = snapshot.stack().size();
        for (int frameId = 0; frameId < stackSize; frameId++) {
            boolean isCurrent = (frameId == stackSize - 1);
            boolean isMain = (frameId == 0);
            StackSnapshot frame = snapshot.stack().get(frameId);
            int resolvedCallId = frame.callId() >= 0 ? frame.callId() : frameId;
            serializedStack.add(serializeStackSnapshot(frame, resolvedCallId, isCurrent, isMain,
                    snapshot.heap(), isMultiFile));
        } // for

        String stdout = decodeOutput(snapshot.stdout());
        String stderr = decodeOutput(snapshot.stderr());
        String stepFile = isMultiFile ? snapshot.sourcePath().orElse(null) : null;

        return TraceStep.builder()
                .stdout(stdout)
                .stderr(stderr)
                .event("step_line")
                .funcName(currentMethod)
                .line(currentLine)
                .stackToRender(serializedStack)
                .globals(serializedStatics)
                .globalsAttrs(globalsAttrs)
                .orderedGlobals(orderedStatics)
                .heap(serializedHeap)
                .heapAttrs(heapAttrs)
                .file(stepFile)
                .stdinConsumed(snapshot.stdinConsumed())
                .stdinOffset(snapshot.stdinOffset())
                .build();
    } // createTraceStep

    /**
     * Collect declared type names from statics, stack frames, and object fields.
     *
     * @param snapshot The execution snapshot.
     * @return Map of object IDs to declared type strings.
     */
    private Map<Long, String> collectDeclaredTypes(ExecutionSnapshot snapshot) {
        Map<Long, String> declaredTypes = new HashMap<>();
        for (Field f : snapshot.statics()) {
            if (f.value() instanceof TraceValue.Reference ref) {
                declaredTypes.put(ref.uniqueId(), f.typeName());
            } // if
        } // for
        for (StackSnapshot frame : snapshot.stack()) {
            for (Field f : frame.visibleVariables()) {
                if (f.value() instanceof TraceValue.Reference ref) {
                    declaredTypes.put(ref.uniqueId(), f.typeName());
                } // if
            } // for
            if (frame.thisObject().isPresent()) {
                ThisObject to = frame.thisObject().get();
                declaredTypes.put(to.value().uniqueId(), to.typeName());
            } // if
        } // for
        for (TraceValue tv : snapshot.heap().values()) {
            if (tv instanceof TraceValue.Object obj) {
                for (Field f : obj.fields()) {
                    if (f.value() instanceof TraceValue.Reference ref) {
                        declaredTypes.put(ref.uniqueId(), f.typeName());
                    } // if
                } // for
            } // if
        } // for
        return declaredTypes;
    } // collectDeclaredTypes

    /**
     * Serializes heap objects into JSON-compatible representations.
     *
     * @param heap The heap mapping.
     * @return Serialized heap map.
     */
    private Map<String, Object> serializeHeap(Map<Long, TraceValue> heap) {
        Map<String, Object> serializedHeap = new LinkedHashMap<>();
        for (Entry<Long, TraceValue> e : heap.entrySet()) {
            if (!(inlineStrings && e.getValue() instanceof TraceValue.String)) {
                if (e.getValue() instanceof TraceValue.Primitive prim) {
                    serializedHeap.put(e.getKey().toString(), serializeHeapPrimitive(prim));
                } else {
                    serializedHeap.put(e.getKey().toString(), serializeTraceValue(e.getValue(), heap));
                } // if
            } // if
        } // for
        return serializedHeap;
    } // serializeHeap

    /**
     * Serializes a boxed primitive value residing on the heap into an INSTANCE object.
     *
     * @param prim The primitive trace value.
     * @return Serialized INSTANCE list representation.
     */
    private Object serializeHeapPrimitive(TraceValue.Primitive prim) {
        String boxedFqn = switch (prim) {
        case TraceValue.Primitive.Integer i -> "java.lang.Integer";
        case TraceValue.Primitive.Double d -> "java.lang.Double";
        case TraceValue.Primitive.Boolean b -> "java.lang.Boolean";
        case TraceValue.Primitive.Long l -> "java.lang.Long";
        case TraceValue.Primitive.Float f -> "java.lang.Float";
        case TraceValue.Primitive.Character c -> "java.lang.Character";
        case TraceValue.Primitive.Byte b -> "java.lang.Byte";
        case TraceValue.Primitive.Short s -> "java.lang.Short";
        }; // switch
        return List.of("INSTANCE", typeStyle.format(boxedFqn), List.of("value", serializePrimitive(prim)));
    } // serializeHeapPrimitive

    /**
     * Constructs the type attributes map for all heap objects.
     *
     * @param heap The heap mapping.
     * @param declaredTypes Declared type mappings for references.
     * @return Map of heap attributes.
     */
    private Map<String, Object> buildHeapAttrs(Map<Long, TraceValue> heap, Map<Long, String> declaredTypes) {
        Map<String, Map<String, Object>> heapAttrs = new LinkedHashMap<>();
        for (Entry<Long, TraceValue> e : heap.entrySet()) {
            String key = e.getKey().toString();
            Long id = e.getKey();
            TraceValue val = e.getValue();
            switch (val) {
            case TraceValue.Object o -> {
                List<String> objectTypes = o.fields().stream().map(Field::typeName).map(typeStyle::format)
                        .collect(Collectors.toList());
                heapAttrs.put(key, Map.of("type", objectTypes));
            } // case
            case TraceValue.List a -> {
                String resolvedType = resolveListType(id, a, declaredTypes, heap);
                heapAttrs.put(key, Map.of("type", typeStyle.format(resolvedType)));
            } // case
            case TraceValue.Map m -> {
                String resolvedType = resolveMapType(id, m, declaredTypes, heap);
                heapAttrs.put(key, Map.of("type", typeStyle.format(resolvedType)));
            } // case
            case TraceValue.Collection c -> {
                String resolvedType = resolveCollectionType(id, c, declaredTypes, heap);
                heapAttrs.put(key, Map.of("type", typeStyle.format(resolvedType)));
            } // case
            case TraceValue.String s -> heapAttrs.put(key, Map.of("type", typeStyle.format("java.lang.String")));
            case TraceValue.Primitive.Integer i -> heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("int"))));
            case TraceValue.Primitive.Double d ->
                heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("double"))));
            case TraceValue.Primitive.Boolean b ->
                heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("boolean"))));
            case TraceValue.Primitive.Long l -> heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("long"))));
            case TraceValue.Primitive.Float f -> heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("float"))));
            case TraceValue.Primitive.Character c ->
                heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("char"))));
            case TraceValue.Primitive.Byte b -> heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("byte"))));
            case TraceValue.Primitive.Short s -> heapAttrs.put(key, Map.of("type", List.of(typeStyle.format("short"))));
            case TraceValue.Lambda l -> heapAttrs.put(key, Map.of("type", "lambda"));
            case TraceValue.Color c -> heapAttrs.put(key, Map.of("type", typeStyle.format(c.classFqn())));
            default -> {
                // do nothing
            } // default
            } // switch
            if (includePrimitiveBits) {
                Map<String, Object> attributes = new LinkedHashMap<>(heapAttrs.getOrDefault(key, Map.of()));
                addHeapBinary(attributes, val);
                heapAttrs.put(key, attributes);
            } // if
        } // for
        return new LinkedHashMap<>(heapAttrs);
    } // buildHeapAttrs

    /**
     * Adds descriptors aligned with the existing heap payload.
     * @param attributes Existing attributes to extend.
     * @param val Captured heap payload.
     */
    private void addHeapBinary(Map<String, Object> attributes, TraceValue val) {
        switch (val) {
        case TraceValue.Primitive primitive -> attributes.put("binary", PrimitiveBits.of(primitive, true));
        case TraceValue.Object object -> attributes.put("fieldBinary", object.fields().stream()
                .map(field -> PrimitiveBits.of(field.value(), true)).toList());
        case TraceValue.List list ->
            attributes.put("elementBinary", PrimitiveBits.elements(list.value(), true));
        case TraceValue.Collection col ->
            attributes.put("elementBinary", PrimitiveBits.elements(col.value(), true));
        default -> {
            // Nonprimitive payloads retain their existing metadata.
        } // default
        } // switch
    } // addHeapBinary

    /**
     * Builds variable attributes without adding absent metadata properties.
     * @param field Captured field or local.
     * @return Type, final flag, and optional binary descriptor.
     */
    private Map<String, Object> fieldAttributes(Field field) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("type", typeStyle.format(field.typeName()));
        attributes.put("final", field.isFinal());
        if (includePrimitiveBits && field.value() instanceof TraceValue.Primitive) {
            attributes.put("binary", PrimitiveBits.of(field.value(), true));
        } // if
        return attributes;
    } // fieldAttributes

    /**
     * Decodes raw bytes to string.
     *
     * @param bytes Raw byte array.
     * @return Decoded string.
     */
    private String decodeOutput(byte[] bytes) {
        try {
            return Charset.defaultCharset().newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException cce) {
            return "";
        } // try
    } // decodeOutput

    /**
     * Serialize an execution snapshot into the OnlinePythonTutor JSON trace string.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshot.
     * @param snapshot The snapshot that should be serialized.
     * @return The serialized execution snapshot as a JSON string.
     */
    public String serialize(String javaSource, ExecutionSnapshot snapshot) {
        return serialize(javaSource, snapshot, false);
    } // serialize

    /**
     * Serialize an execution snapshot into the OnlinePythonTutor JSON trace string.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshot.
     * @param snapshot The snapshot that should be serialized.
     * @param pretty True to enable pretty-printing.
     * @return The serialized execution snapshot as a JSON string.
     */
    public String serialize(String javaSource, ExecutionSnapshot snapshot, boolean pretty) {
        return serialize(javaSource, "", snapshot, pretty);
    } // serialize

    /**
     * Serialize an execution snapshot into the OnlinePythonTutor JSON trace string with stdin.
     *
     * @param javaSource The source code for the program corresponding to the execution snapshot.
     * @param stdin The standard input string.
     * @param snapshot The snapshot that should be serialized.
     * @param pretty True to enable pretty-printing.
     * @return The serialized execution snapshot as a JSON string.
     */
    public String serialize(String javaSource, String stdin, ExecutionSnapshot snapshot, boolean pretty) {
        PyTutorTrace trace = createTrace(javaSource, stdin, snapshot);
        return getGson(pretty).toJson(trace);
    } // serialize

    /**
     * Serialize a stack snapshot into the OnlinePythonTutor stack frame format.
     *
     * @param stackSnapshot The snapshot to serialize.
     * @param uniqueFrameId A unique ID for the frame.
     * @param isCurrentFrame True if this is the executing frame.
     * @param isMainFrame True if this is the bottommost frame (frame 0).
     * @param heap The program's heap.
     * @param isMultiFile Whether to serialize source file metadata.
     * @return The RenderStackFrame model.
     */
    private RenderStackFrame serializeStackSnapshot(StackSnapshot stackSnapshot, int uniqueFrameId,
            boolean isCurrentFrame, boolean isMainFrame, Map<Long, TraceValue> heap, boolean isMultiFile) {

        Map<String, Object> encodedLocals = new LinkedHashMap<>();
        List<String> orderedVarnames = new ArrayList<>();
        Map<String, Object> localsAttrs = new LinkedHashMap<>();

        stackSnapshot.thisObject().ifPresent(t -> {
            if (!removeMethodThis) {
                orderedVarnames.add("this");
                localsAttrs.put("this", Map.of("type", typeStyle.format(t.typeName()), "final", true));
                encodedLocals.put("this", serializeTraceValue(t.value(), heap));
            } // if
        });

        for (Field field : stackSnapshot.visibleVariables()) {
            if (removeMainArgs && isMainFrame && "args".equals(field.identifier())) {
                continue;
            } // if
            orderedVarnames.add(field.identifier());
            localsAttrs.put(field.identifier(), fieldAttributes(field));
            encodedLocals.put(field.identifier(), serializeTraceValue(field.value(), heap));
        } // for

        String funcName = String.format("%s:%d", stackSnapshot.methodName(), stackSnapshot.methodLine());
        String frameFile = isMultiFile ? stackSnapshot.sourcePath().orElse(null) : null;

        return new RenderStackFrame(funcName, encodedLocals, localsAttrs, orderedVarnames, Collections.emptyList(),
                isCurrentFrame, false, false, String.valueOf(uniqueFrameId), uniqueFrameId, frameFile);
    } // serializeStackSnapshot

    /**
     * Serialize a TraceValue into a standard Java object / List / Map representation.
     *
     * @param value The value to serialize.
     * @param heap A mapping of heap IDs to other TraceValues.
     * @return An object, List, Map, or null corresponding to the PyTutor JSON value.
     */
    private Object serializeTraceValue(TraceValue value, Map<Long, TraceValue> heap) {
        Map<TraceValue, Object> converted = new java.util.IdentityHashMap<>();
        ValueTraversal.visit(value, v -> converted.put(v, convertValue(v, heap, converted)));
        return converted.get(value);
    } // serializeTraceValue

    /**
     * Converts a value after its inline children have been converted.
     *
     * @param value Current value.
     * @param heap Heap references.
     * @param converted Completed child values, keyed by identity.
     * @return JSON-compatible value.
     */
    private Object convertValue(TraceValue value, Map<Long, TraceValue> heap, Map<TraceValue, Object> converted) {
        return switch (value) {
        case null -> null;
        case TraceValue.Null nullVal -> null;
        case TraceValue.Primitive prim -> serializePrimitive(prim);
        case TraceValue.Reference referenceValue -> {
            TraceValue target = heap.get(referenceValue.uniqueId());
            if (target instanceof TraceValue.String string && inlineStrings) {
                yield string.value();
            } // if
            yield List.of("REF", referenceValue.uniqueId());
        } // case
        case TraceValue.String stringValue -> {
            if (inlineStrings) {
                yield stringValue.value();
            } // if
            yield List.of("INSTANCE", "String", List.of("___NO_LABEL!___", stringValue.value()));
        } // case
        case TraceValue.Lambda lambdaValue -> List.of("JAVA_LAMBDA",
                LambdaSignatures.format(lambdaValue.implementation(), this.typeStyle));
        case TraceValue.List listValue -> {
            List<Object> list = new ArrayList<>();
            list.add("LIST");
            for (TraceValue elem : listValue.value()) {
                list.add(converted.get(elem));
            } // for
            yield list;
        } // case
        case TraceValue.Collection collectionValue -> {
            List<Object> list = new ArrayList<>();
            list.add("SET");
            for (TraceValue elem : collectionValue.value()) {
                list.add(converted.get(elem));
            } // for
            yield list;
        } // case
        case TraceValue.Map mapValue -> serializeMap(mapValue, converted);
        case TraceValue.Object objectValue -> serializeObject(objectValue, converted);
        case TraceValue.Color colorValue -> List.of("COLOR", typeStyle.format(colorValue.classFqn()), colorValue.hex());
        }; // switch
    } // serializeTraceValue

    /**
     * Serializes a primitive trace value.
     *
     * @param prim The primitive trace value.
     * @return Serialized representation.
     */
    private Object serializePrimitive(TraceValue.Primitive prim) {
        return switch (prim) {
        case TraceValue.Primitive.Float f -> List.of("NUMBER-LITERAL", Float.toString(f.value()));
        case TraceValue.Primitive.Double d -> serializeDouble(d.value());
        case TraceValue.Primitive.Character c -> List.of("CHAR-LITERAL", Character.toString(c.value()));
        default -> prim.toWrapperObject();
        }; // switch
    } // serializePrimitive

    /**
     * Serializes a map trace value.
     *
     * @param mapValue Map trace value.
     * @param converted Completed child values.
     * @return Serialized list representation.
     */
    private Object serializeMap(TraceValue.Map mapValue, Map<TraceValue, Object> converted) {
        List<Object> list = new ArrayList<>();
        list.add("DICT");
        for (Entry<? extends TraceValue, ? extends TraceValue> entry : mapValue.value().entrySet()) {
            list.add(Arrays.asList(converted.get(entry.getKey()), converted.get(entry.getValue())));
        } // for
        return list;
    } // serializeMap

    /**
     * Serializes an object trace value.
     *
     * @param objectValue Object trace value.
     * @param converted Completed child values.
     * @return Serialized list representation.
     */
    private Object serializeObject(TraceValue.Object objectValue, Map<TraceValue, Object> converted) {
        List<Object> list = new ArrayList<>();
        list.add("INSTANCE");
        String typeLabel = typeStyle.format(objectValue.classFqn());
        if (objectValue.enumConstant().isPresent()) {
            typeLabel += "." + objectValue.enumConstant().get();
        } // if
        list.add(typeLabel);
        for (Field field : objectValue.fields()) {
            list.add(Arrays.asList(field.identifier(), converted.get(field.value())));
        } // for
        return list;
    } // serializeObject

    /**
     * Serializes a double primitive value into a JSON representation.
     *
     * @param val The double value.
     * @return The serialized double representation.
     */
    private Object serializeDouble(double val) {
        if (val == Double.POSITIVE_INFINITY) {
            return List.of("SPECIAL_FLOAT", "Infinity");
        } // if
        if (val == Double.NEGATIVE_INFINITY) {
            return List.of("SPECIAL_FLOAT", "-Infinity");
        } // if
        if (Double.isNaN(val)) {
            return List.of("SPECIAL_FLOAT", "NaN");
        } // if
        return List.of("NUMBER-LITERAL", Double.toString(val));
    } // serializeDouble

    /**
     * Extracts generic type arguments enclosed in angle brackets.
     *
     * @param declaredType The declared type string.
     * @return Optional containing the generic type arguments.
     */
    private static Optional<String> extractGenericArguments(String declaredType) {
        if (declaredType == null) {
            return Optional.empty();
        } // if
        int start = declaredType.indexOf('<');
        int end = declaredType.lastIndexOf('>');
        if (start != -1 && end > start) {
            return Optional.of(declaredType.substring(start, end + 1));
        } // if
        return Optional.empty();
    } // extractGenericArguments

    /**
     * Resolves the descriptive type for a List or array.
     *
     * @param id The reference ID.
     * @param list The list trace value.
     * @param declaredTypes Map of declared types.
     * @param heap The heap map.
     * @return The resolved type name.
     */
    private static String resolveListType(Long id, TraceValue.List list, Map<Long, String> declaredTypes,
            Map<Long, TraceValue> heap) {
        String typeName = list.typeName();
        if (typeName.endsWith("[]")) {
            return typeName;
        } // if
        if (typeName.contains("<")) {
            return typeName;
        } // if
        String declared = declaredTypes.get(id);
        Optional<String> genericArgs = extractGenericArguments(declared);
        if (genericArgs.isPresent()) {
            return typeName + genericArgs.get();
        } // if
        if (!list.value().isEmpty()) {
            String elemType = sampleElementType(list.value(), heap);
            if (elemType != null) {
                return typeName + "<" + elemType + ">";
            } // if
        } // if
        return typeName;
    } // resolveListType

    /**
     * Resolves the descriptive type for a Collection / Set.
     *
     * @param id The reference ID.
     * @param col The collection trace value.
     * @param declaredTypes Map of declared types.
     * @param heap The heap map.
     * @return The resolved type name.
     */
    private static String resolveCollectionType(Long id, TraceValue.Collection col, Map<Long, String> declaredTypes,
            Map<Long, TraceValue> heap) {
        String typeName = col.typeName();
        if (typeName.contains("<")) {
            return typeName;
        } // if
        String declared = declaredTypes.get(id);
        Optional<String> genericArgs = extractGenericArguments(declared);
        if (genericArgs.isPresent()) {
            return typeName + genericArgs.get();
        } // if
        if (!col.value().isEmpty()) {
            String elemType = sampleElementType(col.value(), heap);
            if (elemType != null) {
                return typeName + "<" + elemType + ">";
            } // if
        } // if
        return typeName;
    } // resolveCollectionType

    /**
     * Resolves the descriptive type for a Map.
     *
     * @param id The reference ID.
     * @param map The map trace value.
     * @param declaredTypes Map of declared types.
     * @param heap The heap map.
     * @return The resolved type name.
     */
    private static String resolveMapType(Long id, TraceValue.Map map, Map<Long, String> declaredTypes,
            Map<Long, TraceValue> heap) {
        String typeName = map.typeName();
        if (typeName.contains("<")) {
            return typeName;
        } // if
        String declared = declaredTypes.get(id);
        Optional<String> genericArgs = extractGenericArguments(declared);
        if (genericArgs.isPresent()) {
            return typeName + genericArgs.get();
        } // if
        if (!map.value().isEmpty()) {
            String keyType = sampleElementType(map.value().keySet(), heap);
            String valType = sampleElementType(map.value().values(), heap);
            if (keyType != null && valType != null) {
                return typeName + "<" + keyType + ", " + valType + ">";
            } // if
        } // if
        return typeName;
    } // resolveMapType

    /**
     * Samples and infers a consistent element type across a collection of trace values.
     *
     * @param elements The collection of trace values.
     * @param heap The heap map.
     * @return Inferred type name, or null if ambiguous.
     */
    private static String sampleElementType(java.util.Collection<? extends TraceValue> elements,
            Map<Long, TraceValue> heap) {
        String inferred = null;
        for (TraceValue elem : elements) {
            String type = getSimpleTypeName(elem, heap);
            if (type == null) {
                return null;
            } // if
            if (inferred == null) {
                inferred = type;
            } else {
                if (!inferred.equals(type)) {
                    return null;
                } // if
            } // if
        } // for
        return inferred;
    } // sampleElementType

    /**
     * Gets a simple, unqualified type name for a TraceValue.
     *
     * @param value The trace value.
     * @param heap The heap map.
     * @return Simple type name.
     */
    private static String getSimpleTypeName(TraceValue value, Map<Long, TraceValue> heap) {
        java.util.Set<Long> visited = new java.util.HashSet<>();
        while (value instanceof TraceValue.Reference ref) {
            if (!visited.add(ref.uniqueId())) {
                return null;
            } // if
            TraceValue target = heap.get(ref.uniqueId());
            if (target == null) {
                return null;
            } // if
            value = target;
        } // while
        return switch (value) {
        case TraceValue.String s -> "String";
        case TraceValue.Primitive.Integer i -> "Integer";
        case TraceValue.Primitive.Double d -> "Double";
        case TraceValue.Primitive.Boolean b -> "Boolean";
        case TraceValue.Primitive.Long l -> "Long";
        case TraceValue.Primitive.Float f -> "Float";
        case TraceValue.Primitive.Character c -> "Character";
        case TraceValue.Primitive.Byte b -> "Byte";
        case TraceValue.Primitive.Short s -> "Short";
        case TraceValue.Object o -> {
            String fqn = o.classFqn();
            int lastDot = fqn.lastIndexOf('.');
            yield (lastDot != -1) ? fqn.substring(lastDot + 1) : fqn;
        } // case
        case TraceValue.List l -> l.typeName();
        case TraceValue.Map m -> m.typeName();
        case TraceValue.Collection c -> c.typeName();
        default -> null;
        }; // switch
    } // getSimpleTypeName

} // PyTutorSerializer
