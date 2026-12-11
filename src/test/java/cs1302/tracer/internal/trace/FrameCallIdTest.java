package cs1302.tracer.internal.trace;

import static cs1302.tracer.internal.trace.JdiValueContractTest.mirror;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.StepRequest;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import cs1302.tracer.internal.App;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FrameCallIdTest {

    @Test
    void exhaustedIdentitiesPreserveActiveFramesAndRejectNewInvocations() throws Exception {
        var tracker = new FrameCallTracker();
        assertThat(tracker.assign(42L, 1, List.of(0))).containsExactly(0);
        // Reach the real allocation boundary without executing billions of calls.
        var counter = FrameCallTracker.class.getDeclaredField("nextCallId");
        counter.setAccessible(true);
        counter.set(tracker, Integer.MAX_VALUE);
        assertThat(tracker.assign(42L, 2, List.of(0, 1))).containsExactly(0, Integer.MAX_VALUE);
        assertThat(tracker.assign(42L, 2, List.of(0, 1))).containsExactly(0, Integer.MAX_VALUE);
        assertThatThrownBy(() -> tracker.assign(43L, 1, List.of(0)))
                .isInstanceOf(IllegalStateException.class).hasMessage("Frame invocation ID range exhausted");
        assertThat(tracker.assign(42L, 1, List.of(0))).containsExactly(0);
        assertThatThrownBy(() -> tracker.assign(42L, 2, List.of(0, 1)))
                .isInstanceOf(IllegalStateException.class).hasMessage("Frame invocation ID range exhausted");
    }

    private static final String WALK = """
            public class Walk {
                static int dbl(int k) {
                    return k + k;
                }

                public static void main(String[] args) {
                    int s = dbl(3) + dbl(4);
                    System.out.println(s);
                }
            }
            """;

    private static final String SAME = """
            public class Same {
                static int dbl(int k) {
                    return k + k;
                }

                public static void main(String[] args) {
                    int s = dbl(3) + dbl(3);
                    System.out.println(s);
                }
            }
            """;

    private static final String DOWN = """
            public class Down {
                static int down(int n) {
                    return n <= 0 ? 0 : down(n - 1);
                }

                public static void main(String[] args) {
                    int u = down(1) + down(2);
                    System.out.println(u);
                }
            }
            """;

    private static JsonObject traceCli(Path dir, String fileName, String source, String format, String... extra)
            throws Exception {
        Path file = dir.resolve(fileName);
        Files.writeString(file, source);
        List<String> args = new ArrayList<>(List.of("trace", "-f", format, "-a", "-i", file.toString()));
        args.addAll(List.of(extra));
        java.io.PrintStream oldOut = System.out;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
            exit = App.execute(args.toArray(String[]::new));
        } finally {
            System.setOut(oldOut);
        }
        assertThat(exit).isZero();
        return JsonParser.parseString(captured.toString(StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static List<List<Integer>> modernCallIds(JsonObject trace) {
        List<List<Integer>> result = new ArrayList<>();
        for (var elem : trace.getAsJsonArray("steps")) {
            List<Integer> ids = new ArrayList<>();
            for (var frame : elem.getAsJsonObject().getAsJsonArray("callStack")) {
                ids.add(frame.getAsJsonObject().get("callId").getAsInt());
            }
            result.add(ids);
        }
        return result;
    }

    private static List<List<Integer>> pyTutorFrameIds(JsonObject trace) {
        List<List<Integer>> result = new ArrayList<>();
        for (var elem : trace.getAsJsonArray("trace")) {
            List<Integer> ids = new ArrayList<>();
            for (var frame : elem.getAsJsonObject().getAsJsonArray("stack_to_render")) {
                JsonObject obj = frame.getAsJsonObject();
                int id = obj.get("frame_id").getAsInt();
                assertThat(obj.get("unique_hash").getAsString()).isEqualTo(String.valueOf(id));
                ids.add(id);
            }
            result.add(ids);
        }
        return result;
    }

    private static void assertTwoCalls(List<List<Integer>> stacks) {
        assertThat(stacks).hasSizeGreaterThanOrEqualTo(5);
        int mainId = stacks.get(0).get(0);
        assertThat(stacks.get(0)).containsExactly(mainId);
        assertThat(stacks.get(1)).hasSize(2);
        assertThat(stacks.get(2)).hasSize(2);
        assertThat(stacks.get(1).get(0)).isEqualTo(mainId);
        assertThat(stacks.get(2).get(0)).isEqualTo(mainId);
        int firstDbl = stacks.get(1).get(1);
        int secondDbl = stacks.get(2).get(1);
        assertThat(firstDbl).isNotEqualTo(mainId);
        assertThat(secondDbl).isNotEqualTo(mainId).isNotEqualTo(firstDbl);
        for (int i = 3; i < stacks.size(); i++) {
            assertThat(stacks.get(i)).containsExactly(mainId);
        }
    }

    private static void assertDown(List<List<Integer>> stacks) {
        assertThat(stacks).hasSizeGreaterThanOrEqualTo(8);
        assertThat(stacks.stream().flatMap(List::stream).distinct().toList()).hasSize(6);
        int mainId = stacks.get(0).get(0);
        // Step 1: main
        assertThat(stacks.get(0)).containsExactly(mainId);
        // Step 2: main > down(1)
        assertThat(stacks.get(1)).hasSize(2);
        int down1 = stacks.get(1).get(1);
        // Step 3: main > down(1) > down(0)
        assertThat(stacks.get(2)).hasSize(3);
        assertThat(stacks.get(2).get(0)).isEqualTo(mainId);
        assertThat(stacks.get(2).get(1)).isEqualTo(down1);
        int down1Inner = stacks.get(2).get(2);
        assertThat(down1Inner).isNotEqualTo(down1);
        // Step 4: main > down(2) — must be a new callId, distinct from down(1)
        assertThat(stacks.get(3)).hasSize(2);
        assertThat(stacks.get(3).get(0)).isEqualTo(mainId);
        int down2 = stacks.get(3).get(1);
        assertThat(down2).isNotEqualTo(down1).isNotEqualTo(down1Inner);
        // Step 5: main > down(2) > down(1)
        assertThat(stacks.get(4)).hasSize(3);
        assertThat(stacks.get(4).get(0)).isEqualTo(mainId);
        assertThat(stacks.get(4).get(1)).isEqualTo(down2);
        int down2Mid = stacks.get(4).get(2);
        assertThat(down2Mid).isNotEqualTo(down2).isNotEqualTo(down1).isNotEqualTo(down1Inner);
        // Step 6: main > down(2) > down(1) > down(0)
        assertThat(stacks.get(5)).hasSize(4);
        assertThat(stacks.get(5).get(0)).isEqualTo(mainId);
        assertThat(stacks.get(5).get(1)).isEqualTo(down2);
        assertThat(stacks.get(5).get(2)).isEqualTo(down2Mid);
        int down2Leaf = stacks.get(5).get(3);
        assertThat(down2Leaf).isNotEqualTo(down2).isNotEqualTo(down2Mid);
        // Remaining steps back in main keep mainId
        for (int i = 6; i < stacks.size(); i++) {
            assertThat(stacks.get(i)).containsExactly(mainId);
        }
    }

    @Test
    void walkSameAndDownAssignDistinctPerCallIdsAcrossCliApiBatchAndFormats(@TempDir Path dir) throws Exception {
        // Dedicated CLI — modern and pytutor
        assertTwoCalls(modernCallIds(traceCli(dir, "Walk.java", WALK, "modern")));
        assertTwoCalls(pyTutorFrameIds(traceCli(dir, "Walk.java", WALK, "pytutor")));
        assertTwoCalls(modernCallIds(traceCli(dir, "Same.java", SAME, "modern")));
        assertTwoCalls(pyTutorFrameIds(traceCli(dir, "Same.java", SAME, "pytutor")));
        assertDown(modernCallIds(traceCli(dir, "Down.java", DOWN, "modern")));
        assertDown(pyTutorFrameIds(traceCli(dir, "Down.java", DOWN, "pytutor")));

        // Java API (reusable guest) — modern and pytutor
        for (TraceFormat format : TraceFormat.values()) {
            var same = Tracer.trace(TraceRequest.builder(SAME).format(format).chronological(true).build());
            assertThat(same.complete()).as(same.diagnostics().toString()).isTrue();
            JsonObject parsedSame = JsonParser.parseString(same.traceJson()).getAsJsonObject();
            assertTwoCalls(format == TraceFormat.MODERN ? modernCallIds(parsedSame) : pyTutorFrameIds(parsedSame));

            var down = Tracer.trace(TraceRequest.builder(DOWN).format(format).chronological(true).build());
            assertThat(down.complete()).as(down.diagnostics().toString()).isTrue();
            JsonObject parsedDown = JsonParser.parseString(down.traceJson()).getAsJsonObject();
            assertDown(format == TraceFormat.MODERN ? modernCallIds(parsedDown) : pyTutorFrameIds(parsedDown));
        }

        // Consecutive batch jobs on one reused worker keep per-job call IDs isolated starting from 0
        StringBuilder batchIn = new StringBuilder();
        for (TraceFormat format : TraceFormat.values()) {
            for (String src : List.of(SAME, DOWN, WALK)) {
                JsonObject job = new JsonObject();
                job.addProperty("source", src);
                job.addProperty("format", format.toString());
                job.addProperty("allBreakpoints", true);
                batchIn.append(job).append('\n');
            }
        }
        StringWriter batchOut = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 10, 1, false)) {
            batch.processStream(
                    new ByteArrayInputStream(batchIn.toString().getBytes(StandardCharsets.UTF_8)), batchOut);
        }
        List<String> lines = batchOut.toString().lines().toList();
        assertThat(lines).hasSize(6);
        for (int i = 0; i < lines.size(); i++) {
            JsonObject result = JsonParser.parseString(lines.get(i)).getAsJsonObject().getAsJsonObject("result");
            assertThat(result.get("complete").getAsBoolean()).isTrue();
            JsonObject trace = result.getAsJsonObject("trace");
            List<List<Integer>> stacks = "modern".equals(result.get("format").getAsString())
                    ? modernCallIds(trace) : pyTutorFrameIds(trace);
            assertThat(stacks.get(0).get(0)).isZero();
            if (i % 3 == 1) {
                assertDown(stacks);
            } else {
                assertTwoCalls(stacks);
            }
        }
    }

    @Test
    void doWhileLoopsExceptionUnwindLambdasAndRecursiveHelperPreserveCallIds() {
        // 1. Method starting with do-while loop keeps one callId across iterations
        String doWhileSrc = """
                public class DoLoop {
                    static int spin(int n) {
                        do {
                            n--;
                        } while (n > 0);
                        return n;
                    }
                    public static void main(String[] args) {
                        int a = spin(3) + spin(2);
                        System.out.println(a);
                    }
                }
                """;
        var doOut = Tracer.trace(TraceRequest.builder(doWhileSrc).format(TraceFormat.MODERN)
                .chronological(true).build());
        assertThat(doOut.complete()).as(doOut.diagnostics().toString()).isTrue();
        List<Integer> spinCallIds = new ArrayList<>();
        for (var step : JsonParser.parseString(doOut.traceJson()).getAsJsonObject().getAsJsonArray("steps")) {
            JsonArray stack = step.getAsJsonObject().getAsJsonArray("callStack");
            JsonObject top = stack.get(stack.size() - 1).getAsJsonObject();
            if ("spin".equals(top.get("methodName").getAsString())) {
                spinCallIds.add(top.get("callId").getAsInt());
            }
        }
        // First spin(3) visits lines multiple times with one callId; second spin(2) uses a second distinct callId.
        assertThat(spinCallIds.stream().distinct().toList()).hasSize(2);
        assertThat(spinCallIds.getFirst()).isEqualTo(spinCallIds.get(1));

        // 2. Multi-frame exception unwinding keeps catcher's callId and assigns fresh IDs on the next call
        String unwindSrc = """
                public class Unwind {
                    static void boom(int d) {
                        if (d == 0) {
                            throw new RuntimeException("x");
                        }
                        boom(d - 1);
                    }
                    static int run(int d) {
                        try {
                            boom(d);
                        } catch (RuntimeException e) {
                            return d;
                        }
                        return -1;
                    }
                    public static void main(String[] args) {
                        int x = run(1) + run(1);
                        System.out.println(x);
                    }
                }
                """;
        var unwindOut = Tracer.trace(TraceRequest.builder(unwindSrc).format(TraceFormat.MODERN)
                .chronological(true).build());
        assertThat(unwindOut.complete()).as(unwindOut.diagnostics().toString()).isTrue();
        List<Integer> runCallIds = new ArrayList<>();
        for (var step : JsonParser.parseString(unwindOut.traceJson()).getAsJsonObject().getAsJsonArray("steps")) {
            JsonArray stack = step.getAsJsonObject().getAsJsonArray("callStack");
            JsonObject top = stack.get(stack.size() - 1).getAsJsonObject();
            if ("run".equals(top.get("methodName").getAsString())) {
                runCallIds.add(top.get("callId").getAsInt());
            }
        }
        assertThat(runCallIds.stream().distinct().toList()).hasSize(2);

        // 3. Lambdas invoked from JDK List.forEach get distinct callIds per element
        String lambdaSrc = """
                import java.util.List;
                public class LambdaLoop {
                    static int inc(int x) {
                        return x + 1;
                    }
                    public static void main(String[] args) {
                        List.of(1, 2).forEach(x -> inc(x));
                    }
                }
                """;
        var lambdaOut = Tracer.trace(TraceRequest.builder(lambdaSrc).format(TraceFormat.MODERN)
                .chronological(true).build());
        assertThat(lambdaOut.complete()).as(lambdaOut.json()).isTrue();
        List<Integer> incCallIds = new ArrayList<>();
        for (var step : JsonParser.parseString(lambdaOut.traceJson()).getAsJsonObject().getAsJsonArray("steps")) {
            JsonArray stack = step.getAsJsonObject().getAsJsonArray("callStack");
            JsonObject top = stack.get(stack.size() - 1).getAsJsonObject();
            if ("inc".equals(top.get("methodName").getAsString())) {
                incCallIds.add(top.get("callId").getAsInt());
            }
        }
        assertThat(incCallIds).hasSize(2);
        assertThat(incCallIds.get(0)).isNotEqualTo(incCallIds.get(1));

        // 4. Recursive helper with targeted breakpoints avoids MethodEntry overhead and finishes under default limits
        String fibSrc = """
                public class FibMain {
                    public static void main(String[] args) {
                        int a = FibHelper.fib(16);
                        int b = FibHelper.fib(16);
                        System.out.println(a + b);
                    }
                }
                class FibHelper {
                    static int fib(int n) {
                        return n <= 1 ? n : fib(n - 1) + fib(n - 2);
                    }
                }
                """;
        var fibOut = Tracer.trace(TraceRequest.builder(fibSrc).format(TraceFormat.MODERN)
                .breakpoints(List.of("3", "4", "5")).build());
        assertThat(fibOut.complete()).as(fibOut.diagnostics().toString()).isTrue();
        assertThat(fibOut.stdout()).isEqualTo("1974" + System.lineSeparator());
    }

    @Test
    void multithreadCaptureTracksDistinctCallIdsPerThreadIncludingAfterNativeSleep() {
        String mtSrc = """
                public class MtCalls {
                    static volatile boolean sleeping = false;
                    static int work(int n) throws Exception {
                        sleeping = true;
                        Thread.sleep(50);
                        return n * 2;
                    }
                    public static void main(String[] args) throws Exception {
                        Thread worker = new Thread(() -> {
                            try {
                                int a = work(1);
                                int b = work(2);
                                System.out.println(a + b);
                            } catch (Exception e) { }
                        }, "worker");
                        worker.start();
                        while (!sleeping) {
                            Thread.sleep(5);
                        }
                        int x = 1;
                        worker.join();
                        System.out.println(x);
                    }
                }
                """;
        var out = Tracer.trace(TraceRequest.builder(mtSrc).format(TraceFormat.MODERN)
                .breakpoints(List.of("6", "20")).inspection(InspectionPolicy.FIELDS).multithread(true).build());
        assertThat(out.complete()).as(out.diagnostics().toString()).isTrue();
        List<Integer> workIds = new ArrayList<>();
        Map<Integer, String> identityOwners = new java.util.HashMap<>();
        for (var step : JsonParser.parseString(out.traceJson()).getAsJsonObject().getAsJsonArray("steps")) {
            JsonObject stepObj = step.getAsJsonObject();
            for (var thread : stepObj.getAsJsonArray("threads")) {
                JsonObject owner = thread.getAsJsonObject();
                for (var frame : owner.getAsJsonArray("callStack")) {
                    JsonObject captured = frame.getAsJsonObject();
                    int callId = captured.get("callId").getAsInt();
                    String ownerKey = owner.get("id") + ":" + captured.get("methodName").getAsString();
                    String previous = identityOwners.putIfAbsent(callId, ownerKey);
                    assertThat(previous == null || previous.equals(ownerKey)).as("owner of callId %s", callId)
                            .isTrue();
                }
            }
            if ("step_line".equals(stepObj.get("event").getAsString())
                    && "work".equals(stepObj.get("method").getAsString())) {
                JsonArray stack = stepObj.getAsJsonArray("callStack");
                int workId = stack.get(stack.size() - 1).getAsJsonObject().get("callId").getAsInt();
                workIds.add(workId);
                // threads[].callStack for worker must match top-level callStack
                for (var t : stepObj.getAsJsonArray("threads")) {
                    JsonObject tobj = t.getAsJsonObject();
                    if ("worker".equals(tobj.get("name").getAsString())) {
                        JsonArray tstack = tobj.getAsJsonArray("callStack");
                        assertThat(tstack.get(tstack.size() - 1).getAsJsonObject().get("callId").getAsInt())
                                .isEqualTo(workId);
                    }
                }
            }
        }
        assertThat(workIds).hasSize(2);
        assertThat(workIds.get(0)).isNotEqualTo(workIds.get(1));
    }

    @Test
    void frameCallTrackerUnitCoversAllLifecycleBranchesAndErrorHandling() {
        var tracker = new FrameCallTracker();
        var deleted = new ArrayList<StepRequest>();
        var created = new ArrayList<StepRequest>();
        var failDelete = new AtomicBoolean(false);
        var failCreate = new AtomicBoolean(false);
        var vmHolder = new VirtualMachine[1];

        var manager = (EventRequestManager) Proxy.newProxyInstance(EventRequestManager.class.getClassLoader(),
                new Class<?>[] { EventRequestManager.class }, (self, method, args) -> switch (method.getName()) {
                case "createStepRequest" -> {
                    if (failCreate.get()) {
                        throw new VMDisconnectedException();
                    }
                    StepRequest req = (StepRequest) Proxy.newProxyInstance(StepRequest.class.getClassLoader(),
                            new Class<?>[] { StepRequest.class }, (s, m, a) -> switch (m.getName()) {
                            case "virtualMachine" -> vmHolder[0];
                            case "equals" -> s == a[0];
                            case "hashCode" -> System.identityHashCode(s);
                            default -> null;
                            });
                    created.add(req);
                    yield req;
                }
                case "deleteEventRequest" -> {
                    if (failDelete.get()) {
                        throw new VMDisconnectedException();
                    }
                    deleted.add((StepRequest) args[0]);
                    yield null;
                }
                default -> null;
                });
        VirtualMachine vm = mirror(VirtualMachine.class, Map.of("eventRequestManager", manager));
        vmHolder[0] = vm;

        var frameCount = new AtomicInteger(2);
        var failFrameCount = new AtomicBoolean(false);
        ThreadReference thread = (ThreadReference) Proxy.newProxyInstance(ThreadReference.class.getClassLoader(),
                new Class<?>[] { ThreadReference.class }, (self, method, args) -> switch (method.getName()) {
                case "uniqueID" -> 42L;
                case "virtualMachine" -> vm;
                case "frameCount" -> {
                    if (failFrameCount.get()) {
                        throw new IncompatibleThreadStateException();
                    }
                    yield frameCount.get();
                }
                default -> null;
                });

        // Arming an unknown thread or a thread with only null slots does nothing
        tracker.arm(thread);
        assertThat(created).isEmpty();
        assertThat(tracker.assign(42L, 2, List.of())).isEmpty();
        tracker.arm(thread);
        assertThat(created).isEmpty();

        // Assign two frames (depth 0 and depth 1) and arm
        assertThat(tracker.assign(42L, 2, List.of(0, 1))).containsExactly(0, 1);
        tracker.arm(thread);
        assertThat(created).hasSize(1);
        StepRequest firstReq = created.get(0);

        // Re-assigning at shallower rawDepth trims stale slots; re-arming replaces prior request
        assertThat(tracker.assign(42L, 1, List.of(0))).containsExactly(0);
        assertThat(tracker.assign(42L, 2, List.of(0, 1))).containsExactly(0, 2);
        tracker.arm(thread);
        assertThat(deleted).containsExactly(firstReq);
        assertThat(created).hasSize(2);
        StepRequest secondReq = created.get(1);

        // StepEvent with wrong request or unknown thread is ignored
        StepEvent wrongReq = mirror(StepEvent.class, Map.of("thread", thread, "request", firstReq));
        tracker.onStep(wrongReq);
        assertThat(deleted).hasSize(1);
        ThreadReference unknownThread = mirror(ThreadReference.class, Map.of("uniqueID", 99L));
        tracker.onStep(mirror(StepEvent.class, Map.of("thread", unknownThread, "request", secondReq)));
        assertThat(deleted).hasSize(1);

        // StepEvent popping depth 2 -> 1 re-arms because depth 0 still has an assigned id
        frameCount.set(1);
        tracker.onStep(mirror(StepEvent.class, Map.of("thread", thread, "request", secondReq)));
        assertThat(deleted).containsExactly(firstReq, secondReq);
        assertThat(created).hasSize(3);
        StepRequest thirdReq = created.get(2);

        // StepEvent where thread.frameCount() throws cleans up the fired step and returns safely
        failFrameCount.set(true);
        tracker.onStep(mirror(StepEvent.class, Map.of("thread", thread, "request", thirdReq)));
        assertThat(deleted).containsExactly(firstReq, secondReq, thirdReq);
        failFrameCount.set(false);

        // Re-arm and pop to depth 0 (no assigned ids left) -> does NOT re-arm
        tracker.arm(thread);
        StepRequest fourthReq = created.get(3);
        frameCount.set(0);
        tracker.onStep(mirror(StepEvent.class, Map.of("thread", thread, "request", fourthReq)));
        assertThat(created).hasSize(4);

        // arm tolerates createStepRequest failure; forget and clear tolerate deleteEventRequest failure
        assertThat(tracker.assign(42L, 1, List.of(0))).containsExactly(3);
        failCreate.set(true);
        tracker.arm(thread);
        failCreate.set(false);
        tracker.arm(thread);
        failDelete.set(true);
        tracker.clear();
        failDelete.set(false);
        tracker.forget(42L);
    }
}
