package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Field-only inspection keeps class objects, class loaders, modules, and module layers opaque (issue #78). Before, one
 * reachable instance led capture through loader and module fields into the JDK module graph: about 4,900 heap objects
 * and several megabytes per trace for these programs.
 */
class ReflectiveObjectInspectionTest {

    /** First #78 reproduction: a {@code Class} local in submitted code. */
    private static final String CLASS_LOCAL = """
            public class Main {
                public static void main(String[] args) {
                    Class<?> type = Main.class;
                    System.out.println(type.getSimpleName());
                }
            }
            """;

    /** Second #78 reproduction: JDK {@code Class.forName} frames expose {@code caller} and {@code loader} locals. */
    private static final String FOR_NAME = """
            public class Main {
                public static void main(String[] args) throws Exception {
                    Class.forName("Lazy");
                    System.out.println(Lazy.value);
                }
            }
            class Lazy {
                static int value = compute();
                static int compute() { return 3; }
            }
            """;

    /** Every opaque kind, including a class loader subclass declared in submitted code. */
    private static final String ALL_KINDS = """
            public class Main {
                public static void main(String[] args) {
                    Class<?> type = Main.class;
                    ClassLoader loader = new Loader(Main.class.getClassLoader());
                    Module module = Object.class.getModule();
                    ModuleLayer layer = ModuleLayer.boot();
                    System.out.println(type != null && loader != null && module != null && layer != null);
                }
            }
            class Loader extends ClassLoader {
                String label = "submitted";
                Loader(ClassLoader parent) {
                    super(parent);
                }
            }
            """;

    private static final Map<String, String> SOURCES = new java.util.LinkedHashMap<>(
            Map.of("class-local", CLASS_LOCAL, "for-name", FOR_NAME, "all-kinds", ALL_KINDS));

    private static final Set<String> ALL_KIND_TYPES = Set.of("java.lang.Class", "Loader", "java.lang.Module",
            "java.lang.ModuleLayer");

    /** Largest heap TRUSTED produces for these programs is four entries; allow a little slack, not thousands. */
    private static final int SMALL_HEAP = 8;

    /** Each of these traces is a few kilobytes once the module graph is not walked. */
    private static final int SMALL_TRACE = 64 * 1024;

    /**
     * One heap entry reduced to what these checks need, independently of the serializer.
     *
     * @param type Type label.
     * @param fields Field count for an object entry, or -1 for other kinds.
     */
    private record Entry(String type, int fields) {}

    private static String cli(String source, TraceFormat format, String... options) {
        List<String> arguments = new ArrayList<>(List.of("-f", format.name().toLowerCase(), "--result-envelope",
                "--timeout-ms", "20000"));
        arguments.addAll(List.of(options));
        String json = AppTest.executeCommand(App.Trace::new, source, arguments.toArray(String[]::new)).orElseThrow();
        JsonObject result = JsonParser.parseString(json).getAsJsonObject();
        assertThat(result.get("complete").getAsBoolean()).as(json.substring(0, Math.min(json.length(), 2000)))
                .isTrue();
        assertThat(json.length()).as("envelope size").isLessThan(SMALL_TRACE);
        return result.getAsJsonObject("trace").toString();
    }

    private static List<JsonObject> steps(String trace, TraceFormat format) {
        return JsonParser.parseString(trace).getAsJsonObject()
                .getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace").asList().stream()
                .map(JsonElement::getAsJsonObject).toList();
    }

    private static Map<String, Entry> heap(JsonObject step, TraceFormat format) {
        Map<String, Entry> heap = new TreeMap<>();
        for (var entry : step.getAsJsonObject("heap").entrySet()) {
            if (format == TraceFormat.MODERN) {
                JsonObject value = entry.getValue().getAsJsonObject();
                boolean object = value.get("kind").getAsString().equals("object");
                heap.put(entry.getKey(), new Entry(value.get("type").getAsString(),
                        object ? value.getAsJsonArray("fields").size() : -1));
            } else {
                var value = entry.getValue().getAsJsonArray();
                boolean instance = value.get(0).getAsString().equals("INSTANCE");
                heap.put(entry.getKey(), new Entry(instance ? value.get(1).getAsString() : value.get(0).getAsString(),
                        instance ? value.size() - 2 : -1));
            }
        }
        return heap;
    }

    /** Collects every reference in a step, including those in frames, threads, statics, and heap fields. */
    private static void references(JsonElement value, TraceFormat format, List<String> found) {
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            if (format == TraceFormat.MODERN && object.has("ref") && object.get("ref").isJsonPrimitive()) {
                found.add(object.get("ref").getAsString());
            }
            object.entrySet().forEach(member -> references(member.getValue(), format, found));
        } else if (value.isJsonArray()) {
            var array = value.getAsJsonArray();
            if (format == TraceFormat.PYTUTOR && array.size() == 2 && array.get(0).isJsonPrimitive()
                    && array.get(0).getAsString().equals("REF")) {
                found.add(array.get(1).getAsString());
            }
            array.forEach(child -> references(child, format, found));
        }
    }

    /**
     * Checks every step: a small heap, every reference resolving to a heap entry, and reflective runtime objects as
     * fieldless entries named by their runtime type.
     *
     * @return The heap of the largest step.
     */
    private static Map<String, Entry> assertOpaque(String trace, TraceFormat format) {
        assertThat(trace.length()).as("trace size").isLessThan(SMALL_TRACE);
        Map<String, Entry> largest = Map.of();
        for (JsonObject step : steps(trace, format)) {
            Map<String, Entry> heap = heap(step, format);
            assertThat(heap).as("heap at line %s", step.get("line")).hasSizeLessThanOrEqualTo(SMALL_HEAP);
            List<String> found = new ArrayList<>();
            references(step, format, found);
            assertThat(heap.keySet()).as("references resolve").containsAll(found);
            heap.values().stream().filter(entry -> entry.fields() >= 0)
                    .filter(entry -> entry.type().startsWith("java.lang.Class") || entry.type().endsWith("ClassLoader")
                            || entry.type().startsWith("java.lang.Module"))
                    .forEach(entry -> assertThat(entry.fields()).as(entry.type()).isZero());
            if (heap.size() > largest.size()) {
                largest = heap;
            }
        }
        return largest;
    }

    private static List<String> types(Map<String, Entry> heap) {
        return heap.values().stream().map(Entry::type).sorted().toList();
    }

    private static void assertReproductions(TraceFormat format, String classLocal, String forName) {
        assertThat(types(assertOpaque(classLocal, format))).contains("java.lang.Class");
        assertThat(types(assertOpaque(forName, format))).contains("java.lang.Class")
                .anySatisfy(type -> assertThat(type).endsWith("ClassLoader"));
    }

    private static void assertAllKinds(String trace, TraceFormat format) {
        var largest = assertOpaque(trace, format);
        assertThat(largest.values()).filteredOn(entry -> ALL_KIND_TYPES.contains(entry.type()))
                .extracting(Entry::type).containsExactlyInAnyOrderElementsOf(ALL_KIND_TYPES);
        assertThat(largest.values()).filteredOn(entry -> ALL_KIND_TYPES.contains(entry.type()))
                .allSatisfy(entry -> assertThat(entry.fields()).isZero());
    }

    /** The CLI's dedicated guest: field-only heaps now hold the same entries as trusted ones for both programs. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void dedicatedGuestKeepsReflectiveObjectsOpaque(TraceFormat format) {
        for (String source : List.of(CLASS_LOCAL, FOR_NAME)) {
            List<List<String>> trusted = steps(cli(source, format, "-a", "--inspection", "TRUSTED"), format).stream()
                    .map(step -> types(heap(step, format))).toList();
            List<List<String>> fields = steps(cli(source, format, "-a", "--inspection", "FIELDS"), format).stream()
                    .map(step -> types(heap(step, format))).toList();
            assertThat(fields).isEqualTo(trusted);
        }
        assertReproductions(format, cli(CLASS_LOCAL, format, "-a", "--inspection", "FIELDS"),
                cli(FOR_NAME, format, "-a", "--inspection", "FIELDS"));
        assertAllKinds(cli(ALL_KINDS, format, "-a", "--inspection", "FIELDS"), format);
    }

    /** Multithread capture always uses field-only inspection, through a fresh dedicated guest. */
    @Test
    void multithreadCaptureKeepsReflectiveObjectsOpaque() {
        assertThat(types(assertOpaque(cli(CLASS_LOCAL, TraceFormat.MODERN, "--multithread"), TraceFormat.MODERN)))
                .contains("java.lang.Class");
        // Multithread stacks hold application frames only, so the forName frames' loader is not reachable here.
        assertOpaque(cli(FOR_NAME, TraceFormat.MODERN, "--multithread"), TraceFormat.MODERN);
        assertAllKinds(cli(ALL_KINDS, TraceFormat.MODERN, "--multithread"), TraceFormat.MODERN);
    }

    /** Java single-stack tracing runs in the reusable guest harness. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void reusableGuestKeepsReflectiveObjectsOpaque(TraceFormat format) {
        java.util.function.Function<String, String> trace = source -> {
            var outcome = Tracer.trace(TraceRequest.builder(source).format(format).chronological(true)
                    .inspection(InspectionPolicy.FIELDS).build());
            assertThat(outcome.complete()).as(outcome.diagnostics().toString()).isTrue();
            return outcome.traceJson();
        };
        assertReproductions(format, trace.apply(CLASS_LOCAL), trace.apply(FOR_NAME));
        assertAllKinds(trace.apply(ALL_KINDS), format);
    }

    /** Consecutive field-only jobs on one reused batch guest, then a multithread job, in both formats. */
    @Test
    void consecutiveBatchJobsKeepReflectiveObjectsOpaque() throws Exception {
        List<JsonObject> jobs = new ArrayList<>();
        for (int round = 0; round < 2; round++) {
            for (TraceFormat format : TraceFormat.values()) {
                for (String id : SOURCES.keySet()) {
                    jobs.add(job(id, format, false));
                }
            }
        }
        // Multithread jobs use a dedicated guest and retire the reused one, so they run last.
        Stream.of("class-local", "all-kinds").forEach(id -> jobs.add(job(id, TraceFormat.MODERN, true)));
        StringBuilder input = new StringBuilder();
        jobs.forEach(job -> input.append(job).append('\n'));
        StringWriter output = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 100, 1, false)) {
            batch.processStream(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)), output);
        }
        List<JsonObject> results = output.toString().lines()
                .map(line -> JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("result")).toList();
        assertThat(results).hasSize(jobs.size());
        for (int i = 0; i < results.size(); i++) {
            JsonObject result = results.get(i);
            assertThat(result.get("complete").getAsBoolean()).as(result.toString()).isTrue();
            TraceFormat format = TraceFormat.valueOf(jobs.get(i).get("format").getAsString().toUpperCase());
            String trace = result.getAsJsonObject("trace").toString();
            switch (jobs.get(i).get("id").getAsString()) {
            case "class-local" -> assertThat(types(assertOpaque(trace, format))).contains("java.lang.Class");
            case "for-name" -> assertThat(types(assertOpaque(trace, format))).contains("java.lang.Class")
                    .anySatisfy(type -> assertThat(type).endsWith("ClassLoader"));
            default -> assertAllKinds(trace, format);
            }
        }
    }

    private static JsonObject job(String id, TraceFormat format, boolean multithread) {
        JsonObject job = new JsonObject();
        job.addProperty("id", id);
        job.addProperty("source", SOURCES.get(id));
        job.addProperty("format", format.name().toLowerCase());
        job.addProperty("allBreakpoints", true);
        job.addProperty("inspection", "FIELDS");
        job.addProperty("multithread", multithread);
        JsonObject limits = new JsonObject();
        limits.addProperty("timeoutMillis", 20000);
        job.add("limits", limits);
        return job;
    }
}
