package cs1302.tracer.internal.batch;

import static org.assertj.core.api.Assertions.assertThat;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import cs1302.tracer.internal.execution.TraceResult;
import cs1302.tracer.internal.serialize.PyTutorSerializer;
import cs1302.tracer.internal.trace.PersistentGuestSession;
import cs1302.tracer.internal.trace.StreamDrainer;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Real-guest tests for replacing a reusable batch guest once its debugger agent's object-ID watermark reaches the
 * worker's limit (issue #104).
 *
 * <p>Each test observes the worker's between-job probes through the session's testing hook and counts guest launches
 * through the worker's session factory. Outputs are compared with object IDs renumbered by first appearance, because
 * raw IDs restart when a guest is replaced.</p>
 */
@Timeout(300)
class ObjectIdRecyclingTest {

    /** Elements the submitted collection boxes afresh on every iteration. */
    private static final int ELEMENTS = 50;

    /**
     * A submitted collection whose iterator boxes new {@code Integer}s, so every trusted inspection identifies
     * {@value #ELEMENTS} new objects to the debugger. The values stay outside the {@code Integer} cache.
     */
    private static final String BAG_SOURCE = """
            import java.util.AbstractCollection;
            import java.util.Iterator;

            public class Main {
                static class Bag extends AbstractCollection<Integer> {
                    private final int[] data;
                    Bag(int n) {
                        data = new int[n];
                        for (int i = 0; i < n; i++) {
                            data[i] = 1000 + i;
                        }
                    }
                    @Override
                    public Iterator<Integer> iterator() {
                        return new Iterator<Integer>() {
                            private int k = 0;
                            public boolean hasNext() {
                                return k < data.length;
                            }
                            public Integer next() {
                                return Integer.valueOf(data[k++]);
                            }
                        };
                    }
                    @Override
                    public int size() {
                        return data.length;
                    }
                }

                public static void main(String[] args) {
                    Bag bag = new Bag(%d);
                    int sum = 0;
                    for (int i = 0; i < 8; i++) {
                        sum += i;
                    }
                    System.out.println(sum + " " + bag.size());
                }
            }
            """.formatted(ELEMENTS);

    private static final String BASIC_SOURCE = """
            public class BasicBatch {
                public static void main(String[] args) {
                    int val = 42;
                    String text = "test";
                    System.out.println(text + ":" + val);
                }
            }
            """;

    private static final String FINALIZING_SOURCE = """
            public class Main {
                static class F {
                    final int i;
                    F(int i) {
                        this.i = i;
                    }
                    @Override
                    protected void finalize() {
                        System.out.println("finalized " + i);
                    }
                }

                public static void main(String[] args) {
                    for (int i = 0; i < 5; i++) {
                        new F(i);
                    }
                    System.out.println("A done");
                }
            }
            """;

    /**
     * Collects garbage and runs pending finalizers in the guest. On a guest reused after {@link #FINALIZING_SOURCE},
     * this prints that job's {@code finalized} lines into this job's output (issue #107).
     */
    private static final String COLLECTING_SOURCE = """
            public class Main {
                @SuppressWarnings("removal")
                public static void main(String[] args) throws Exception {
                    System.gc();
                    System.runFinalization();
                    Thread.sleep(300);
                    System.out.println("B done");
                }
            }
            """;

    /** New objects {@link #MANY_OBJECTS_SOURCE} shows; more than {@link BatchTraceWorker#OBJECT_ID_LIMIT}. */
    private static final int MANY = 6_000;

    /** A job whose only snapshot, at main exit, shows {@value #MANY} new objects. */
    private static final String MANY_OBJECTS_SOURCE = """
            public class Many {
                public static void main(String[] args) {
                    Object[] items = new Object[%d];
                    for (int i = 0; i < items.length; i++) {
                        items[i] = new Object();
                    }
                    System.out.println(items.length);
                }
            }
            """.formatted(MANY);

    private final List<Long> probes = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void observeProbes() throws Exception {
        hook().set(null, (LongConsumer) probes::add);
    } // observeProbes

    @AfterEach
    void stopObservingProbes() throws Exception {
        hook().set(null, null);
    } // stopObservingProbes

    private static java.lang.reflect.Field hook() throws NoSuchFieldException {
        var hook = PersistentGuestSession.class.getDeclaredField("watermarkHookForTesting");
        hook.setAccessible(true);
        return hook;
    } // hook

    /** Session factory that launches real guests and remembers each one. */
    private static final class Launcher implements Callable<PersistentGuestSession> {
        private final List<PersistentGuestSession> launched = new ArrayList<>();

        @Override
        public PersistentGuestSession call() throws Exception {
            PersistentGuestSession created = PersistentGuestSession.create();
            launched.add(created);
            return created;
        } // call

        int count() {
            return launched.size();
        } // count
    } // Launcher

    @ParameterizedTest(name = "format={0}")
    @ValueSource(strings = { "modern", "pytutor" })
    @DisplayName("ID-heavy trusted jobs grow the watermark, and the limit bounds it without changing output (#104)")
    void watermarkLimitBoundsGrowthWithoutChangingOutput(String format) throws Exception {
        long baseline = freshWatermark();

        // (a) Control: with no limit, every trusted inspection of the bag adds its freshly boxed elements.
        Launcher control = new Launcher();
        List<TraceResult> unlimited = new ArrayList<>();
        try (var worker = new BatchTraceWorker(100, control, Long.MAX_VALUE)) {
            for (int job = 0; job < 3; job++) {
                unlimited.add(completed(worker, bagJob(format, InspectionPolicy.TRUSTED)));
            } // for
        } // try
        assertThat(control.count()).isOne();
        assertThat(probes).hasSize(2);
        long perJob = probes.get(1) - probes.get(0);
        // Every ID in a job's trace was issued to the host; most are elements boxed afresh by an inspection.
        long shown = ids(unlimited.get(1)).size();
        assertThat(shown).as("distinct objects shown by one job").isGreaterThanOrEqualTo(5L * ELEMENTS);
        assertThat(perJob).as("IDs per job; probes=%s", probes).isGreaterThanOrEqualTo(shown);
        assertThat(probes.get(0)).isGreaterThan(baseline);

        // (b) A limit between one and two jobs' worth of IDs replaces the guest every second job.
        probes.clear();
        long limit = baseline + perJob * 3 / 2;
        Launcher limited = new Launcher();
        List<TraceResult> bounded = new ArrayList<>();
        try (var worker = new BatchTraceWorker(100, limited, limit)) {
            for (int job = 0; job < 4; job++) {
                bounded.add(completed(worker, bagJob(format, InspectionPolicy.TRUSTED)));
            } // for
        } // try
        assertThat(probes).as("limit=%d", limit).hasSize(3);
        long replacements = probes.stream().filter(probe -> probe >= limit).count();
        assertThat(replacements).as("probes=%s limit=%d", probes, limit).isPositive();
        assertThat(limited.count()).isEqualTo(1 + (int) replacements);
        assertThat(probes.stream().filter(probe -> probe < limit))
                .as("a reused guest stays below the limit").isNotEmpty();

        // (c) Replacing the guest changes raw IDs only.
        JsonElement expected = canonical(unlimited.getFirst());
        for (TraceResult result : concat(unlimited, bounded)) {
            assertThat(canonical(result)).isEqualTo(expected);
            assertThat(result.stdout()).isEqualTo(unlimited.getFirst().stdout());
            assertThat(result.stderr()).isEmpty();
        } // for
    } // watermarkLimitBoundsGrowthWithoutChangingOutput

    @Test
    @DisplayName("A job after an ID-heavy job runs on a fresh guest that does not carry the old IDs")
    void lightJobAfterHeavyJobStartsFromAFreshTable() throws Exception {
        long baseline = freshWatermark();
        long heavy;
        try (var probe = new BatchTraceWorker(100, new Launcher(), Long.MAX_VALUE)) {
            completed(probe, bagJob("modern", InspectionPolicy.TRUSTED));
            completed(probe, bagJob("modern", InspectionPolicy.FIELDS));
            heavy = probes.getFirst() - baseline;
        } // try
        probes.clear();

        long limit = baseline + heavy / 2;
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, limit)) {
            completed(worker, bagJob("modern", InspectionPolicy.TRUSTED));
            TraceResult first = completed(worker, bagJob("modern", InspectionPolicy.FIELDS));
            TraceResult second = completed(worker, bagJob("modern", InspectionPolicy.FIELDS));
            assertThat(launcher.count()).as("probes=%s limit=%d", probes, limit).isEqualTo(2);
            assertThat(probes).hasSize(2);
            assertThat(probes.get(0)).isGreaterThanOrEqualTo(limit);
            assertThat(probes.get(1)).as("baseline=%d heavy=%d", baseline, heavy).isLessThan(limit);
            assertThat(canonical(second)).isEqualTo(canonical(first));
        } // try
    } // lightJobAfterHeavyJobStartsFromAFreshTable

    @Test
    @DisplayName("Replacing the guest by object IDs reuses the ordinary job-isolated recycle path")
    void everyJobOnANewGuestWhenTheLimitIsOne() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, 1)) {
            TraceResult first = completed(worker, basicJob("modern"));
            TraceResult second = completed(worker, basicJob("modern"));
            assertThat(launcher.count()).isEqualTo(2);
            assertThat(probes).singleElement().satisfies(probe -> assertThat(probe).isGreaterThanOrEqualTo(1));
            assertThat(launcher.launched.getFirst().isAlive()).isFalse();
            assertThat(canonical(second)).isEqualTo(canonical(first));
        } // try
    } // everyJobOnANewGuestWhenTheLimitIsOne

    @Test
    @DisplayName("A guest under the limit is reused")
    void guestUnderTheLimitIsReused() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, Long.MAX_VALUE)) {
            for (int job = 0; job < 3; job++) {
                completed(worker, basicJob("pytutor"));
            } // for
        } // try
        assertThat(launcher.count()).isOne();
        assertThat(probes).hasSize(2);
        assertThat(probes.get(1)).isGreaterThan(probes.get(0));
    } // guestUnderTheLimitIsReused

    @Test
    @DisplayName("A guest already due for replacement by job count is not probed")
    void jobCountReplacementSkipsTheProbe() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(1, launcher, Long.MAX_VALUE)) {
            completed(worker, basicJob("modern"));
            completed(worker, basicJob("modern"));
        } // try
        assertThat(launcher.count()).isEqualTo(2);
        assertThat(probes).isEmpty();
    } // jobCountReplacementSkipsTheProbe

    @Test
    @DisplayName("A guest that died between jobs is replaced without a probe")
    void deadGuestIsReplacedWithoutAProbe() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, Long.MAX_VALUE)) {
            completed(worker, basicJob("modern"));
            launcher.launched.getFirst().close();
            completed(worker, basicJob("modern"));
        } // try
        assertThat(launcher.count()).isEqualTo(2);
        assertThat(probes).isEmpty();
    } // deadGuestIsReplacedWithoutAProbe

    @Test
    @DisplayName("A failing probe replaces the guest like any other health failure")
    void failingProbeReplacesTheGuest() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, Long.MAX_VALUE)) {
            var field = BatchTraceWorker.class.getDeclaredField("session");
            field.setAccessible(true);
            field.set(worker, disconnectedSession());
            TraceResult result = completed(worker, basicJob("modern"));
            assertThat(result.stdout()).isEqualTo("test:42\n");
        } // try
        assertThat(launcher.count()).isOne();
        assertThat(probes).isEmpty();
    } // failingProbeReplacesTheGuest

    @Test
    @DisplayName("Multithread jobs between reusable jobs still close the guest, and no closed guest is probed")
    void multithreadJobsInterleaveWithReplacement() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, 1)) {
            completed(worker, basicJob("modern"));
            completed(worker, basicJob("modern"));
            TraceResult threaded = worker.execute(BatchJobRequest.builder().id("threads").source(BASIC_SOURCE)
                    .format("modern").multithread(true).build()).result();
            assertThat(threaded.status()).as(String.valueOf(threaded.diagnostics())).isEqualTo("completed");
            assertThat(launcher.launched).noneMatch(PersistentGuestSession::isAlive);
            completed(worker, basicJob("modern"));
            assertThat(launcher.count()).isEqualTo(3);
            assertThat(launcher.launched.getLast().isAlive()).isTrue();
        } // try
        assertThat(probes).as("only the second job's guest check probes").hasSize(1);
    } // multithreadJobsInterleaveWithReplacement

    @Test
    @DisplayName("Finalizers left by one job cannot print into the next job's output across a replacement")
    void finalizableGarbageStaysWithItsGuest() throws Exception {
        Launcher launcher = new Launcher();
        try (var worker = new BatchTraceWorker(100, launcher, 1)) {
            TraceResult first = completed(worker, job("A1", FINALIZING_SOURCE, "modern", InspectionPolicy.FIELDS));
            assertThat(first.stdout()).contains("A done\n");
            // Each B job forces a collection and finalization; only A's guest holds A's finalizable objects.
            for (String id : List.of("B1", "B2")) {
                TraceResult next = completed(worker, job(id, COLLECTING_SOURCE, "modern", InspectionPolicy.FIELDS));
                assertThat(next.stdout()).isEqualTo("B done\n");
                assertThat(next.stderr()).isEmpty();
            } // for
        } // try
        assertThat(launcher.count()).isEqualTo(3);
    } // finalizableGarbageStaysWithItsGuest

    @Test
    @DisplayName("The production object-ID limit is the documented 5,000")
    void productionLimitIsTheDocumentedValue() {
        // docs/reference/batch.md, the changelog, and the architecture guide state this value.
        assertThat(BatchTraceWorker.OBJECT_ID_LIMIT).isEqualTo(5_000L);
    } // productionLimitIsTheDocumentedValue

    @Test
    @DisplayName("BatchTracer workers replace a guest at the production object-ID limit (#104)")
    void batchTracerReplacesTheGuestAtTheProductionLimit() throws Exception {
        StringBuilder input = new StringBuilder();
        for (String[] job : List.of(new String[] { "many", MANY_OBJECTS_SOURCE },
                new String[] { "light1", BASIC_SOURCE }, new String[] { "light2", BASIC_SOURCE })) {
            JsonObject request = new JsonObject();
            request.addProperty("id", job[0]);
            request.addProperty("source", job[1]);
            request.addProperty("format", "modern");
            input.append(request).append('\n');
        } // for
        StringWriter output = new StringWriter();
        try (BatchTracer tracer = BatchTracer.builder().workers(1).maxJobsPerWorker(100).maxInFlight(4).build()) {
            tracer.processStream(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)), output);
        } // try
        List<String> lines = output.toString().lines().toList();
        assertThat(lines).hasSize(3);
        for (String line : lines) {
            JsonObject result = JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("result");
            assertThat(result.get("status").getAsString()).as(line).isEqualTo("completed");
        } // for
        // The guest that traced the many-object job reaches the limit and is replaced; the fresh guest that runs the
        // first light job stays far below it. With no limit, the second probe would exceed the first.
        assertThat(probes).hasSize(2);
        assertThat(probes.get(0)).isGreaterThanOrEqualTo(BatchTraceWorker.OBJECT_ID_LIMIT);
        assertThat(probes.get(1)).as("probes=%s", probes).isLessThan(BatchTraceWorker.OBJECT_ID_LIMIT);
    } // batchTracerReplacesTheGuestAtTheProductionLimit

    @Test
    @DisplayName("A one-shot Java trace never probes its guest")
    void oneShotTraceDoesNotProbe() {
        var outcome = Tracer.trace(TraceRequest.builder(BASIC_SOURCE).build());
        assertThat(outcome.complete()).isTrue();
        assertThat(probes).isEmpty();
    } // oneShotTraceDoesNotProbe

    /** Probes a newly launched guest; the probe is not recorded with the worker's probes. */
    private long freshWatermark() throws Exception {
        try (PersistentGuestSession fresh = PersistentGuestSession.create()) {
            long watermark = fresh.objectIdWatermark();
            probes.clear();
            return watermark;
        } // try
    } // freshWatermark

    private static BatchJobRequest bagJob(String format, InspectionPolicy inspection) {
        return job("bag", BAG_SOURCE, format, inspection);
    } // bagJob

    private static BatchJobRequest basicJob(String format) {
        return job("basic", BASIC_SOURCE, format, null);
    } // basicJob

    private static BatchJobRequest job(String id, String source, String format, InspectionPolicy inspection) {
        return BatchJobRequest.builder().id(id).source(source).format(format).allBreakpoints(true)
                .inspection(inspection).limits(TraceLimits.unlimited()).build();
    } // job

    private static TraceResult completed(BatchTraceWorker worker, BatchJobRequest request) {
        TraceResult result = worker.execute(request).result();
        assertThat(result.status()).as("%s: %s", request.id(), result.diagnostics()).isEqualTo("completed");
        assertThat(result.stopReason()).isNull();
        return result;
    } // completed

    private static List<TraceResult> concat(List<TraceResult> first, List<TraceResult> second) {
        List<TraceResult> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    } // concat

    /** Returns the distinct raw object IDs a trace shows. */
    private static java.util.Set<String> ids(TraceResult result) {
        Map<String, Integer> identities = new java.util.LinkedHashMap<>();
        new Canonicalizer(identities).visit(json(result));
        return identities.keySet();
    } // ids

    private static JsonElement json(TraceResult result) {
        return PyTutorSerializer.getGson(false).toJsonTree(result.trace());
    } // json

    /** Returns a trace with object IDs renumbered by first appearance, as {@code examples/verify.py} does. */
    private static JsonElement canonical(TraceResult result) {
        return new Canonicalizer(new java.util.HashMap<>()).visit(json(result));
    } // canonical

    /**
     * Renumbers heap identities by first appearance: object keys in sorted order, then heap entries in the order
     * their references were first seen. Shared JDK objects, such as cached boxes, keep an older and lower ID on a
     * reused guest, so ranking raw IDs by value would not be stable. Modern traces carry IDs as {@code heap} keys,
     * {@code id} fields and {@code {"ref": id}} values; Python Tutor traces as {@code heap}/{@code heap_attrs} keys
     * and {@code ["REF", id]} pairs.
     */
    private record Canonicalizer(Map<String, Integer> identities) {

        private int identity(String raw) {
            return identities.computeIfAbsent(raw, key -> identities.size() + 1);
        } // identity

        JsonElement visit(JsonElement node) {
            if (node instanceof JsonArray array) {
                JsonArray copy = new JsonArray();
                if (array.size() == 2 && array.get(0).isJsonPrimitive() && "REF".equals(array.get(0).getAsString())) {
                    copy.add("REF");
                    copy.add(identity(array.get(1).getAsString()));
                    return copy;
                } // if
                array.forEach(item -> copy.add(visit(item)));
                return copy;
            } // if
            if (!(node instanceof JsonObject object)) {
                return node;
            } // if
            if (object.keySet().equals(java.util.Set.of("ref")) && !object.get("ref").isJsonNull()) {
                JsonObject copy = new JsonObject();
                copy.addProperty("ref", identity(object.get("ref").getAsString()));
                return copy;
            } // if
            JsonObject copy = new JsonObject();
            for (String key : new TreeSet<>(object.keySet())) {
                if (!key.equals("heap") && !key.equals("heap_attrs")) {
                    copy.add(key, visit(object.get(key)));
                } // if
            } // for
            if (object.has("heap") && object.get("heap").isJsonObject()) {
                copy.add("heap", heap(object.getAsJsonObject("heap")));
            } // if
            if (object.has("heap_attrs") && object.get("heap_attrs").isJsonObject()) {
                JsonObject attrs = new JsonObject();
                object.getAsJsonObject("heap_attrs").entrySet()
                        .forEach(entry -> attrs.add(String.valueOf(identity(entry.getKey())), visit(entry.getValue())));
                copy.add("heap_attrs", attrs);
            } // if
            return copy;
        } // visit

        private JsonObject heap(JsonObject heap) {
            Map<String, JsonElement> pending = new java.util.HashMap<>();
            heap.entrySet().forEach(entry -> pending.put(entry.getKey(), entry.getValue()));
            JsonObject copy = new JsonObject();
            while (!pending.isEmpty()) {
                String next = pending.keySet().stream().filter(identities::containsKey)
                        .min(java.util.Comparator.comparing(identities::get))
                        .orElseGet(() -> pending.keySet().stream()
                                .min(java.util.Comparator.comparing(key -> withoutId(pending.get(key))))
                                .orElseThrow());
                JsonElement entry = pending.remove(next);
                int id = identity(next);
                if (entry instanceof JsonObject fields && fields.has("id")) {
                    fields = fields.deepCopy();
                    fields.addProperty("id", id);
                    entry = fields;
                } // if
                copy.add(String.valueOf(id), visit(entry));
            } // while
            return copy;
        } // heap

        private static String withoutId(JsonElement entry) {
            if (entry instanceof JsonObject fields) {
                JsonObject copy = fields.deepCopy();
                copy.remove("id");
                return copy.toString();
            } // if
            return entry.toString();
        } // withoutId
    } // Canonicalizer

    /** A session whose guest process looks alive but whose debugger connection is gone. */
    private static PersistentGuestSession disconnectedSession() throws Exception {
        Process process = new Process() {
            @Override
            public OutputStream getOutputStream() {
                return OutputStream.nullOutputStream();
            } // getOutputStream

            @Override
            public InputStream getInputStream() {
                return InputStream.nullInputStream();
            } // getInputStream

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            } // getErrorStream

            @Override
            public int waitFor() {
                return 0;
            } // waitFor

            @Override
            public boolean waitFor(long timeout, TimeUnit unit) {
                return true;
            } // waitFor

            @Override
            public int exitValue() {
                return 0;
            } // exitValue

            @Override
            public void destroy() {}

            @Override
            public boolean isAlive() {
                return true;
            } // isAlive
        };
        var vm = (VirtualMachine) Proxy.newProxyInstance(VirtualMachine.class.getClassLoader(),
                new Class<?>[] { VirtualMachine.class }, (self, method, args) -> switch (method.getName()) {
                    case "process" -> process;
                    case "mirrorOf" -> throw new VMDisconnectedException();
                    default -> null;
                });
        var field = (Field) Proxy.newProxyInstance(Field.class.getClassLoader(), new Class<?>[] { Field.class },
                (self, method, args) -> null);
        var harness = (ClassType) Proxy.newProxyInstance(ClassType.class.getClassLoader(),
                new Class<?>[] { ClassType.class }, (self, method, args) -> "fieldByName".equals(method.getName())
                        ? field : null);
        var ctor = PersistentGuestSession.class.getDeclaredConstructor(VirtualMachine.class, StreamDrainer.class,
                StreamDrainer.class, ClassType.class, com.sun.jdi.Location.class, com.sun.jdi.Location.class);
        ctor.setAccessible(true);
        return ctor.newInstance(vm, new StreamDrainer(InputStream.nullInputStream()),
                new StreamDrainer(InputStream.nullInputStream()), harness, null, null);
    } // disconnectedSession

} // ObjectIdRecyclingTest
