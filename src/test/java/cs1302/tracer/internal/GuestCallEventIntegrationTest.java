package cs1302.tracer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cs1302.tracer.api.BatchTracer;
import cs1302.tracer.api.InspectionPolicy;
import cs1302.tracer.api.TraceFormat;
import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.api.TraceOutcome;
import cs1302.tracer.api.TraceRequest;
import cs1302.tracer.api.Tracer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

/**
 * Real-guest tests for events that other threads raise while a trusted inspection call runs (issue #96), and for
 * calls that fail, contend for monitors, or outlive the guest or the job. Most programs capture {@code main} at line A
 * while a worker thread is about to hit a selected breakpoint, throw, hold a monitor, or exit the guest; the capture's
 * guest call ({@code entrySet} or {@code toArray} of a collection, or a synchronized wrapper's accessor) runs while the
 * worker does so. Each case runs on a dedicated guest through the CLI command and on a persistent guest through
 * {@link Tracer}, except where its comment names the paths it needs, and {@link #consecutiveJobsOnAReusedGuest} runs
 * most cases again as consecutive jobs on one reused {@link BatchTracer} guest. Where field-only inspection, which
 * makes no guest calls, captures the same events between captures, a case compares the trusted steps with it. Every
 * run uses a finite deadline, so a stalled call fails the test as {@code stopped}/{@code timeout} instead of hanging
 * it.
 */
@Timeout(400)
class GuestCallEventIntegrationTest {

    private static final long DEADLINE_MILLIS = 20_000;

    private static final TraceLimits DEADLINE = TraceLimits.unlimited().toBuilder().timeoutMillis(DEADLINE_MILLIS)
            .build();

    private static final String NL = System.lineSeparator();

    /**
     * The worker waits until the capture at A calls {@code entrySet}, which releases it, then hits the selected
     * breakpoint W while the call sleeps. Without guest calls, main releases the worker itself just after A.
     */
    private static final String FOREIGN_BREAKPOINT = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final CountDownLatch GO = new CountDownLatch(1);
                public static void main(String[] args) throws Exception {
                    Thread worker = new Thread(() -> {
                        try { GO.await(); } catch (InterruptedException e) { return; }
                        int w = 2; // W
                        System.out.println(w);
                    });
                    worker.start();
                    Box box = new Box();
                    int n = 1; // A
                    GO.countDown();
                    worker.join();
                    System.out.println(n);
                }
            }
            class Box extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Main.GO.countDown();
                    try { Thread.sleep(100); } catch (InterruptedException e) { }
                    return Set.of();
                }
            }
            """;

    /**
     * As {@link #FOREIGN_BREAKPOINT}, but the released worker throws an uncaught exception at W. The default handler
     * holds {@code System.err}'s lock while it prints the stack trace; a capture of main that suspends the worker there
     * skips flushing {@code System.err} rather than waiting for the lock.
     */
    private static final String FOREIGN_EXCEPTION = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final CountDownLatch GO = new CountDownLatch(1);
                public static void main(String[] args) throws Exception {
                    Thread worker = new Thread(() -> {
                        try { GO.await(); } catch (InterruptedException e) { return; }
                        fail(); // W
                    });
                    worker.start();
                    Box box = new Box();
                    int n = 1; // A
                    GO.countDown();
                    worker.join();
                    System.out.println(n);
                }
                static void fail() {
                    throw new IllegalStateException("worker"); // THROW
                }
            }
            class Box extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Main.GO.countDown();
                    try { Thread.sleep(100); } catch (InterruptedException e) { }
                    return Set.of();
                }
            }
            """;

    /**
     * The worker holds {@code box}'s monitor when it hits W, and the capture's {@code entrySet} needs that monitor:
     * the call can finish only if the worker leaves W, and the call's thread, blocked on the monitor, shows no
     * progress, which is the case the stall limit releases.
     */
    private static final String HELD_MONITOR = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final CountDownLatch GO = new CountDownLatch(1);
                static final CountDownLatch HELD = new CountDownLatch(1);
                public static void main(String[] args) throws Exception {
                    Box box = new Box();
                    Thread worker = new Thread(() -> {
                        synchronized (box) {
                            HELD.countDown();
                            try { GO.await(); } catch (InterruptedException e) { return; }
                            int w = 2; // W
                            System.out.println(w);
                        }
                    });
                    worker.start();
                    HELD.await();
                    int n = 1; // A
                    GO.countDown();
                    worker.join();
                    System.out.println(n);
                }
            }
            class Box extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Main.GO.countDown();
                    synchronized (this) {
                        return Set.of();
                    }
                }
            }
            """;

    /**
     * The capture's {@code entrySet} at A releases the worker and spins until the worker passes W, so the call needs
     * the worker, while breakpoints in the spin loop raise events on the invoking thread far more often than once a
     * millisecond. Only a breakpoint run can show this: under chronological capture, the step before the worker starts
     * already inspects the map, and that call can never return.
     */
    private static final String SPIN_UNTIL_RELEASED = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final CountDownLatch GO = new CountDownLatch(1);
                static volatile boolean ready = false;
                public static void main(String[] args) throws Exception {
                    Spin box = new Spin();
                    Thread worker = new Thread(() -> {
                        try { GO.await(); } catch (InterruptedException e) { return; }
                        int w = 2; // W
                        ready = true;
                    });
                    worker.start();
                    int n = 1; // A
                    GO.countDown();
                    worker.join();
                    System.out.println(n + " " + box.size());
                }
            }
            class Spin extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Main.GO.countDown();
                    while (!Main.ready) { // LOOP
                        Thread.onSpinWait(); // SPIN
                    }
                    return Set.of();
                }
            }
            """;

    /**
     * As {@link #FOREIGN_BREAKPOINT}, but the capture's {@code entrySet} runs a busy loop, raising no events, for three
     * times the stall limit while the worker is held at W. The call's thread keeps running, so the worker stays held
     * however slowly the guest runs; the call ends well before the hold limit, which bounds a stretch without events.
     */
    private static final String BUSY_CALL = FOREIGN_BREAKPOINT.replace(
            "try { Thread.sleep(100); } catch (InterruptedException e) { }",
            "long end = System.nanoTime() + 1_500_000_000L; while (System.nanoTime() < end) { }");

    /**
     * A worker's capture at W calls a submitted map's {@code entrySet}, which sleeps, ignoring interrupts, for three
     * times the stall limit, so the call stalls and releases held threads. Meanwhile {@code main} returns: it waits
     * until the call has begun, so however slowly the worker starts, {@code main} returns during the call rather than
     * before the capture. Field-only inspection makes no call, so its worker lets {@code main} go after printing.
     */
    private static final String MAIN_RETURNS_DURING_CALL = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final CountDownLatch CALLED = new CountDownLatch(1);
                public static void main(String[] args) throws Exception {
                    Thread worker = new Thread(() -> {
                        Sleepy sleepy = new Sleepy();
                        int w = 2; // W
                        System.out.println(w);
                        CALLED.countDown();
                    });
                    worker.start();
                    CALLED.await();
                    System.out.println("main");
                }
            }
            class Sleepy extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Main.CALLED.countDown();
                    long end = System.nanoTime() + 1_500_000_000L;
                    while (System.nanoTime() < end) {
                        try { Thread.sleep(50); } catch (InterruptedException e) { }
                    }
                    return Set.of();
                }
            }
            """;

    /**
     * As {@link #MAIN_RETURNS_DURING_CALL}, but the worker reaches W only when a reusable guest's harness interrupts it
     * after {@code main} returns. The harness joins the worker, which the capture's call keeps busy, for 250 ms, then
     * marks the guest for replacement and reaches its job-completion sentinel while the call still runs.
     */
    private static final String JOB_ENDS_DURING_CALL = MAIN_RETURNS_DURING_CALL.replace(
            "Sleepy sleepy = new Sleepy();",
            "try { Thread.sleep(10_000); } catch (InterruptedException e) { } Sleepy sleepy = new Sleepy();")
            .replace("CALLED.await();", "");

    /**
     * A printer thread holds {@code System.out}'s lock while {@code printf} formats an argument whose {@code toString}
     * sleeps, and {@code main} reaches W meanwhile. The capture would flush {@code System.out} first, which needs that
     * lock.
     */
    private static final String FLUSH_WAITS_FOR_PRINTER = """
            import java.util.concurrent.CountDownLatch;
            public class Main {
                public static void main(String[] args) throws Exception {
                    CountDownLatch locked = new CountDownLatch(1);
                    Object slow = new Object() {
                        public String toString() {
                            locked.countDown();
                            try { Thread.sleep(1_000); } catch (InterruptedException e) { }
                            return "slow";
                        }
                    };
                    Thread printer = new Thread(() -> System.out.printf("%s%n", slow));
                    printer.start();
                    locked.await();
                    int w = 1; // W
                    printer.join();
                }
            }
            """;

    /**
     * The program installs a {@code System.out} whose {@code flush} enters a plain monitor, which a worker holds while
     * it sleeps for a second outside any stream method when the capture at W suspends it. The capture's checks cannot
     * see that lock, so the flush, which lets only the capturing thread run, waits for it.
     */
    private static final String FLUSH_WAITS_FOR_A_HIDDEN_LOCK = """
            import java.io.PrintStream;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final Object GATE = new Object();
                public static void main(String[] args) throws Exception {
                    System.setOut(new Gated(System.out));
                    CountDownLatch held = new CountDownLatch(1);
                    Thread worker = new Thread(() -> {
                        synchronized (GATE) {
                            held.countDown();
                            try { Thread.sleep(1_000); } catch (InterruptedException e) { }
                        }
                    });
                    worker.start();
                    held.await();
                    int w = 1; // W
                    worker.join();
                    System.out.println(w);
                }
            }
            class Gated extends PrintStream {
                Gated(PrintStream out) {
                    super(out, true);
                }
                @Override
                public void flush() {
                    synchronized (Main.GATE) {
                        super.flush();
                    }
                }
            }
            """;

    /**
     * A printer thread holds a print stream's lock while {@code printf} formats an argument whose submitted
     * {@code toString} takes steps, and {@code main} takes steps meanwhile. Under chronological capture, a flush of
     * {@code System.out} at one of main's steps would wait for the printer, which would be held at its next step. The
     * printer thread ({@code THREAD}) and the stream it prints to ({@code STREAM}), after an optional {@code SETUP},
     * vary by case.
     */
    private static final String PRINTER_TAKES_STEPS = """
            import java.util.concurrent.CountDownLatch;
            public class Main {
                public static void main(String[] args) throws Exception {
                    /*SETUP*/
                    CountDownLatch inside = new CountDownLatch(1);
                    Object slow = new Object() {
                        public String toString() {
                            inside.countDown();
                            int s = 0;
                            for (int i = 0; i < 5; i++) {
                                s += i; // T
                                try { Thread.sleep(20); } catch (InterruptedException e) { }
                            }
                            return "slow" + s;
                        }
                    };
                    Thread printer = THREAD(() -> STREAM.printf("%s%n", slow));
                    printer.start();
                    inside.await();
                    int m = 0;
                    for (int j = 0; j < 5; j++) {
                        m += j; // M
                        Thread.sleep(20);
                    }
                    printer.join();
                    System.out.println(m);
                } // END
            }
            """;

    /**
     * The program installs a {@code System.out} that buffers into a pipe of 1024 bytes and prints 4000 bytes to it,
     * which stay buffered. A flush of {@code System.out} at W would wait for the reader, suspended in
     * {@code PipedInputStream.read}, an input stream method, to make room; once the reader ran, it would reach T while
     * the flush still waited, and be held there.
     */
    private static final String PIPE_READER = """
            import java.io.BufferedOutputStream;
            import java.io.IOException;
            import java.io.PipedInputStream;
            import java.io.PipedOutputStream;
            import java.io.PrintStream;
            public class Main {
                public static void main(String[] args) throws Exception {
                    PipedInputStream in = new PipedInputStream(1024);
                    PipedOutputStream pipe = new PipedOutputStream(in);
                    PrintStream orig = System.out;
                    int[] total = new int[1];
                    Thread reader = new Thread(() -> {
                        try {
                            byte[] buf = new byte[64];
                            for (int n = in.read(buf); n > 0; n = in.read(buf)) {
                                total[0] += n; // T
                            }
                        } catch (IOException e) {
                            total[0] = -1;
                        }
                    });
                    reader.start();
                    System.setOut(new PrintStream(new BufferedOutputStream(pipe, 8192), false));
                    System.out.print("x".repeat(4000));
                    int w = 1; // W
                    System.out.close();
                    reader.join();
                    orig.println(total[0] + w);
                }
            }
            """;

    /**
     * As {@link #PIPE_READER}, but the capture at R runs on the pipe's only reader, while main waits for it outside any
     * stream method: a flush of {@code System.out} there would wait for room that only the flushing thread could
     * make, even with every other thread running.
     */
    private static final String PIPE_SELF = """
            import java.io.BufferedOutputStream;
            import java.io.IOException;
            import java.io.PipedInputStream;
            import java.io.PipedOutputStream;
            import java.io.PrintStream;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                public static void main(String[] args) throws Exception {
                    PipedInputStream in = new PipedInputStream(1024);
                    PipedOutputStream pipe = new PipedOutputStream(in);
                    PrintStream orig = System.out;
                    CountDownLatch printed = new CountDownLatch(1);
                    CountDownLatch reading = new CountDownLatch(1);
                    int[] total = new int[1];
                    Thread reader = new Thread(() -> {
                        try {
                            printed.await();
                            int r = 1; // R
                            reading.countDown();
                            byte[] buf = new byte[64];
                            for (int n = in.read(buf); n > 0; n = in.read(buf)) {
                                total[0] += n;
                            }
                        } catch (IOException | InterruptedException e) {
                            total[0] = -1;
                        }
                    });
                    reader.start();
                    System.setOut(new PrintStream(new BufferedOutputStream(pipe, 8192), false));
                    System.out.print("x".repeat(4000));
                    printed.countDown();
                    reading.await();
                    System.out.close();
                    reader.join();
                    orig.println(total[0]);
                }
            }
            """;

    /**
     * A submitted collection's {@code iterator}, which the capture's {@code toArray} calls at A, starts a thread that
     * steps through BG while the call sleeps, and {@code main} joins it later. No other thread of the job is alive when
     * the call begins, so the call pauses the job's requests, and the started thread must end that pause before it
     * runs.
     */
    private static final String CALL_STARTS_A_THREAD = """
            import java.util.AbstractCollection;
            import java.util.Iterator;
            import java.util.List;
            public class Main {
                static Thread started;
                static void background() {
                    for (int i = 0; i < 20; i++) {
                        int k = i; // BG
                    }
                }
                public static void main(String[] args) throws Exception {
                    AbstractCollection<Integer> bag = new AbstractCollection<>() {
                        public Iterator<Integer> iterator() {
                            if (started == null) {
                                started = new Thread(Main::background);
                                started.start();
                                try { Thread.sleep(100); } catch (InterruptedException e) { }
                            }
                            return List.<Integer>of().iterator();
                        }
                        public int size() {
                            return 0;
                        }
                    };
                    int m = 1; // A
                    Thread.sleep(200);
                    if (started != null) {
                        started.join();
                    }
                    System.out.println(m);
                }
            }
            """;

    /**
     * A submitted collection's {@code iterator} starts a background thread and joins it while no other job thread was
     * alive before the call (issue #108). Because {@code toArray} runs single-threaded when isolated, the started
     * thread stays suspended until the stall-and-share fallback resumes other threads after
     * {@link GuestInvocation#STALL_LIMIT_MILLIS}, ends the pause, and lets the call complete without deadlocking.
     */
    private static final String QUIET_CALL_JOINS_STARTED_THREAD = """
            import java.util.AbstractCollection;
            import java.util.Iterator;
            import java.util.List;
            public class Main {
                static int value;
                static boolean done;
                static void compute() {
                    int x = 42; // BG
                    value = x;
                }
                public static void main(String[] args) {
                    AbstractCollection<Integer> bag = new AbstractCollection<>() {
                        public Iterator<Integer> iterator() {
                            if (!done) {
                                done = true;
                                Thread t = new Thread(Main::compute);
                                t.start();
                                try {
                                    t.join();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return List.of(value).iterator();
                        }
                        public int size() {
                            return 1;
                        }
                    };
                    int a = 1; // A
                    System.out.println(a + ":" + value);
                }
            }
            """;

    /**
     * {@code main} holds a monitor while it calls itself, and a worker's capture calls a submitted map's
     * {@code entrySet}, which needs that monitor. The inner call's exit is not the job's end, so it is not kept: the
     * capture's call releases {@code main} once it has stalled, and {@code main} leaves the monitor.
     */
    private static final String RECURSIVE_MAIN_HOLDS_MONITOR = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                static final Object LOCK = new Object();
                static final CountDownLatch LOCKED = new CountDownLatch(1);
                public static void main(String[] args) throws Exception {
                    if (args.length > 0) {
                        return;
                    }
                    Thread worker = new Thread(() -> {
                        Locked map = new Locked();
                        try { LOCKED.await(); } catch (InterruptedException e) { }
                        int w = 2; // W
                        System.out.println(w);
                    });
                    worker.start();
                    synchronized (LOCK) {
                        LOCKED.countDown();
                        Thread.sleep(200);
                        main(new String[] { "again" });
                    }
                    worker.join();
                    System.out.println("done");
                }
            }
            class Locked extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    synchronized (Main.LOCK) {
                        return Set.of();
                    }
                }
            }
            """;

    /**
     * Three workers step through W while {@code main}'s captures at A inspect its list with {@code toArray}, which lets
     * them run. Field-only inspection captures every hit of A and W.
     */
    private static final String STEPS_DURING_TO_ARRAY = """
            import java.util.ArrayList;
            import java.util.List;
            public class Main {
                static void work() {
                    for (int i = 0; i < 15; i++) {
                        int w = i; // W
                    }
                }
                public static void main(String[] args) throws Exception {
                    List<Thread> workers = new ArrayList<>();
                    for (int t = 0; t < 3; t++) {
                        Thread worker = new Thread(Main::work);
                        workers.add(worker);
                        worker.start();
                    }
                    List<String> mine = new ArrayList<>();
                    for (int i = 0; i < 10; i++) {
                        mine.add("m" + i); // A
                    }
                    for (Thread worker : workers) {
                        worker.join();
                    }
                    System.out.println(mine.size());
                }
            }
            """;

    /** Text of the diagnostic that reports sets released without capture during a call. */
    private static final String DROPPED = "released without capture";

    /** A daemon worker exits the guest while the capture at A waits for a slow {@code entrySet}. */
    private static final String EXIT_DURING_CALL = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            public class Main {
                public static void main(String[] args) throws Exception {
                    Slow slow = new Slow();
                    Thread worker = new Thread(() -> {
                        try { Thread.sleep(300); } catch (InterruptedException e) { }
                        System.exit(7);
                    });
                    worker.setDaemon(true);
                    worker.start();
                    int n = 1; // A
                    Thread.sleep(5000);
                    System.out.println(n);
                }
            }
            class Slow extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { }
                    return Set.of();
                }
            }
            """;

    /** A submitted map whose {@code entrySet} throws while inspection waits for it. */
    private static final String ENTRY_SET_THROWS = """
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;
            public class Main {
                public static void main(String[] args) {
                    Table table = new Table();
                    int before = 1; // A
                    System.out.println(before);
                }
            }
            class Table extends AbstractMap<String, Integer> {
                public Set<Map.Entry<String, Integer>> entrySet() {
                    throw new IllegalStateException("no entries");
                }
            }
            """;

    /** S1 of the issue: only the capture's {@code entrySet} creates, and so loads, {@code Cell}. */
    private static final String S1 = """
            import java.util.*;
            public class Main {
                public static void main(String[] args) {
                    Box box = new Box();
                    box.put("a", 1);
                    box.put("b", 2);
                    int n = box.size(); // INSPECT
                    System.out.println(n); // PRINT
                }
            }
            class Box extends AbstractMap<String, Integer> {
                private final List<String> keys = new ArrayList<>();
                private final List<Integer> values = new ArrayList<>();
                public Integer put(String key, Integer value) { keys.add(key); values.add(value); return null; }
                public int size() { return keys.size(); }
                public Set<Map.Entry<String, Integer>> entrySet() {
                    Set<Map.Entry<String, Integer>> entries = new LinkedHashSet<>();
                    for (int i = 0; i < keys.size(); i++) {
                        entries.add(new Cell(keys.get(i), values.get(i)));
                    }
                    return entries;
                }
            }
            class Cell implements Map.Entry<String, Integer> {
                private final String key;
                private final int value;
                Cell(String key, int value) {
                    this.key = key;
                    this.value = value;
                }
                public String getKey() { return key; }
                public Integer getValue() { return value; }
                public Integer setValue(Integer value) { throw new UnsupportedOperationException(); }
            }
            """;

    /**
     * A worker holds a synchronized wrapper's monitor while main is captured at A. Platform inspection of the wrapper
     * calls its synchronized accessors, which return only after the worker, running during the call, releases the
     * monitor; a call that let only the invoking thread run would wait until the deadline.
     */
    private static final String CONTENDED = """
            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;
            import java.util.concurrent.CountDownLatch;
            public class Main {
                public static void main(String[] args) throws Exception {
                    List<Integer> list = Collections.synchronizedList(new ArrayList<>(List.of(4, 5)));
                    Map<String, Integer> map = Collections.synchronizedMap(new HashMap<>(Map.of("k", 6)));
                    CountDownLatch held = new CountDownLatch(1);
                    Thread worker = new Thread(() -> {
                        synchronized (/*LOCK*/) {
                            held.countDown();
                            try { Thread.sleep(500); } catch (InterruptedException e) { }
                        }
                    });
                    worker.start();
                    held.await();
                    int n = 1; // A
                    worker.join();
                    System.out.println(n);
                }
            }
            """;

    @TempDir
    Path directory;

    /** A finished trace: status fields and the parsed payload. */
    private record Run(String label, boolean complete, String stopReason, String stdout, JsonObject trace,
            TraceFormat format, String raw) {

        JsonArray steps() {
            return trace.getAsJsonArray(format == TraceFormat.MODERN ? "steps" : "trace");
        }

        List<Integer> lines() {
            List<Integer> lines = new ArrayList<>();
            steps().forEach(step -> lines.add(step.getAsJsonObject().get("line").getAsInt()));
            return lines;
        }

        void assertCompleted(String expectedStdout) {
            assertThat(complete).as("%s did not complete: %s", label, raw).isTrue();
            assertThat(stdout).as(label).isEqualTo(expectedStdout);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Paths

    private static Run api(String label, String source, TraceFormat format, InspectionPolicy policy,
            List<String> breakpoints) {
        TraceRequest.Builder builder = TraceRequest.builder(source).format(format).inspection(policy).limits(DEADLINE);
        builder = breakpoints == null ? builder.chronological(true) : builder.breakpoints(breakpoints).accumulate(true);
        TraceOutcome outcome = Tracer.trace(builder.build());
        JsonElement payload = outcome.traceJson() == null ? null : JsonParser.parseString(outcome.traceJson());
        JsonObject trace = payload == null || payload.isJsonNull() ? null : payload.getAsJsonObject();
        return new Run(label + " api " + format + " " + policy, outcome.complete(), outcome.stopReason(),
                outcome.stdout(), trace, format, outcome.json());
    }

    private Run cli(String label, String source, TraceFormat format, InspectionPolicy policy, List<String> breakpoints)
            throws Exception {
        Path dir = Files.createTempDirectory(directory, "job");
        Path input = dir.resolve("Main.java");
        Files.writeString(input, source);
        List<String> options = new ArrayList<>(List.of("--format", format.name().toLowerCase(), "--input",
                input.toString(), "--timeout-ms", String.valueOf(DEADLINE_MILLIS), "--result-envelope", "--inspection",
                policy.name()));
        if (breakpoints == null) {
            options.add("-a");
        } else {
            options.add("--accumulate-breakpoints");
            breakpoints.forEach(line -> options.addAll(List.of("-b", line)));
        } // if
        App.Trace command = new App.Trace();
        new CommandLine(command).parseArgs(options.toArray(String[]::new));
        AtomicInteger status = new AtomicInteger();
        command.exitHandler = status::set;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try (PrintStream captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(captured);
            command.run();
        } finally {
            System.setOut(previous);
        } // try
        JsonObject result = JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
        return fromEnvelope(label + " cli " + format + " " + policy, result, format);
    }

    private static Run fromEnvelope(String label, JsonObject result, TraceFormat format) {
        JsonElement trace = result.get("trace");
        JsonElement stop = result.get("stopReason");
        return new Run(label, result.get("complete").getAsBoolean(), stop == null || stop.isJsonNull() ? null
                : stop.getAsString(), result.get("stdout").getAsString(), trace == null || trace.isJsonNull() ? null
                        : trace.getAsJsonObject(), format, result.toString());
    }

    private static JsonObject job(String id, String source, TraceFormat format, InspectionPolicy policy,
            List<String> breakpoints) {
        JsonObject job = new JsonObject();
        job.addProperty("id", id);
        job.addProperty("source", source);
        job.addProperty("format", format.name().toLowerCase());
        job.addProperty("inspection", policy.name());
        if (breakpoints == null) {
            job.addProperty("allBreakpoints", true);
        } else {
            JsonArray lines = new JsonArray();
            breakpoints.forEach(lines::add);
            job.add("breakpoints", lines);
            job.addProperty("accumulateBreakpoints", true);
        } // if
        JsonObject limits = new JsonObject();
        limits.addProperty("timeoutMillis", DEADLINE_MILLIS);
        job.add("limits", limits);
        return job;
    }

    /** Runs jobs in order on one reused guest: one worker that never recycles it. */
    private static List<Run> batch(List<JsonObject> jobs) throws Exception {
        StringBuilder input = new StringBuilder();
        jobs.forEach(job -> input.append(job).append('\n'));
        StringWriter output = new StringWriter();
        try (BatchTracer batch = new BatchTracer(1, 100, 1, false)) {
            batch.processStream(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)), output);
        } // try
        List<JsonObject> results = output.toString().lines().map(line -> JsonParser.parseString(line)
                .getAsJsonObject()).toList();
        assertThat(results).hasSize(jobs.size());
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < jobs.size(); i++) {
            JsonObject job = jobs.get(i);
            TraceFormat format = TraceFormat.valueOf(job.get("format").getAsString().toUpperCase());
            runs.add(fromEnvelope(job.get("id").getAsString() + " batch " + format, results.get(i).getAsJsonObject(
                    "result"), format));
        } // for
        return runs;
    }

    private static String lineOf(String source, String marker) {
        List<String> lines = source.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(marker)) {
                return String.valueOf(i + 1);
            } // if
        } // for
        throw new AssertionError(marker);
    }

    private static int line(String source, String marker) {
        return Integer.parseInt(lineOf(source, marker));
    }

    private static List<String> aAndW(String source) {
        return List.of(lineOf(source, "// A"), lineOf(source, "// W"));
    }

    /** Number of entries in the map held by main's local {@code box} at a step, or -1 when it is not a map. */
    private static int boxEntries(Run run, JsonObject step) {
        JsonObject heap = step.getAsJsonObject("heap");
        if (run.format() == TraceFormat.MODERN) {
            for (JsonElement frame : step.getAsJsonArray("callStack")) {
                for (JsonElement local : frame.getAsJsonObject().getAsJsonArray("locals")) {
                    if (local.getAsJsonObject().get("name").getAsString().equals("box")) {
                        String ref = local.getAsJsonObject().getAsJsonObject("value").get("ref").getAsString();
                        int entries = 0;
                        for (JsonElement field : heap.getAsJsonObject(ref).getAsJsonArray("fields")) {
                            if (!field.getAsJsonObject().get("type").getAsString().equals("entry")) {
                                return -1;
                            } // if
                            entries++;
                        } // for
                        return entries;
                    } // if
                } // for
            } // for
        } else {
            for (JsonElement frame : step.getAsJsonArray("stack_to_render")) {
                JsonElement local = frame.getAsJsonObject().getAsJsonObject("encoded_locals").get("box");
                if (local != null) {
                    JsonArray box = heap.getAsJsonArray(local.getAsJsonArray().get(1).getAsString());
                    return box.get(0).getAsString().equals("DICT") ? box.size() - 1 : -1;
                } // if
            } // for
        } // if
        throw new AssertionError("no box in step " + step);
    }

    /** Asserts that the step at PRINT shows the map's two entries, which only its {@code entrySet} can read. */
    private static void assertBoxInspected(Run run) {
        int print = line(S1, "// PRINT");
        for (JsonElement step : run.steps()) {
            if (step.getAsJsonObject().get("line").getAsInt() == print) {
                assertThat(boxEntries(run, step.getAsJsonObject())).as(run.label()).isEqualTo(2);
                return;
            } // if
        } // for
        throw new AssertionError(run.label() + ": no step at PRINT");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Foreign events during a call

    /**
     * The worker's breakpoint W is hit during the capture's call. Its set is kept, with the worker suspended, and the
     * loop captures it right after A, as it does when W is hit between captures: the steps match field-only
     * inspection on the same path.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aBreakpointAnotherThreadHitsDuringACallIsCapturedAfterTheCall(TraceFormat format) throws Exception {
        String source = FOREIGN_BREAKPOINT;
        List<String> breakpoints = aAndW(source);
        List<Integer> expected = List.of(line(source, "// A"), line(source, "// W"));
        for (Run[] pair : List.of(
                new Run[] { cli("breakpoint", source, format, InspectionPolicy.TRUSTED, breakpoints),
                    cli("breakpoint", source, format, InspectionPolicy.FIELDS, breakpoints) },
                new Run[] { api("breakpoint", source, format, InspectionPolicy.TRUSTED, breakpoints),
                    api("breakpoint", source, format, InspectionPolicy.FIELDS, breakpoints) })) {
            for (Run run : pair) {
                run.assertCompleted("2" + NL + "1" + NL);
                assertThat(run.lines()).as(run.label()).isEqualTo(expected);
            } // for
        } // for
    }

    /**
     * The worker throws an uncaught exception during the capture's call. Its exception event is kept and handled after
     * the capture, so the job ends as it does without guest calls: the exception step is captured and the job reports
     * the guest exception.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void anExceptionAnotherThreadThrowsDuringACallIsHandledAfterTheCall(TraceFormat format) throws Exception {
        String source = FOREIGN_EXCEPTION;
        List<String> breakpoints = List.of(lineOf(source, "// A"));
        for (Run[] pair : List.of(
                new Run[] { cli("exception", source, format, InspectionPolicy.TRUSTED, breakpoints),
                    cli("exception", source, format, InspectionPolicy.FIELDS, breakpoints) },
                new Run[] { api("exception", source, format, InspectionPolicy.TRUSTED, breakpoints),
                    api("exception", source, format, InspectionPolicy.FIELDS, breakpoints) })) {
            Run trusted = pair[0];
            Run fields = pair[1];
            assertThat(trusted.complete()).as(trusted.raw()).isFalse();
            assertThat(trusted.stopReason()).as(trusted.raw()).isEqualTo("guest_exception")
                    .isEqualTo(fields.stopReason());
            assertThat(trusted.lines()).as(trusted.label()).isEqualTo(fields.lines())
                    .startsWith(line(source, "// A")).contains(line(source, "// THROW"));
        } // for
    }

    /**
     * Chronological capture steps both threads. Events the worker raises during a call are captured after it, so the
     * trace has every step that field-only inspection captures; only the interleaving differs, because the call
     * releases the worker earlier.
     */
    @Test
    void chronologicalCaptureKeepsEveryStepAnotherThreadTakesDuringACall() throws Exception {
        TraceFormat format = TraceFormat.MODERN;
        for (String source : List.of(FOREIGN_BREAKPOINT, FOREIGN_EXCEPTION)) {
            for (Run[] pair : List.of(
                    new Run[] { cli("chronological", source, format, InspectionPolicy.TRUSTED, null),
                        cli("chronological", source, format, InspectionPolicy.FIELDS, null) },
                    new Run[] { api("chronological", source, format, InspectionPolicy.TRUSTED, null),
                        api("chronological", source, format, InspectionPolicy.FIELDS, null) })) {
                Run run = pair[0];
                assertThat(run.stopReason()).as(run.raw()).isEqualTo(pair[1].stopReason());
                assertThat(run.lines().stream().sorted().toList()).as(run.label())
                        .isEqualTo(pair[1].lines().stream().sorted().toList());
            } // for
        } // for
    }

    /**
     * The worker hits W while it holds the monitor the capture's call needs. Holding the worker would block the call
     * until the deadline, so once the call has been blocked for the stall limit the worker is released: the trace
     * completes, and W, whose event was released during the call, is not captured. Field-only inspection makes no call
     * and captures W.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aThreadHeldAtABreakpointWhileItBlocksTheCallIsReleased(TraceFormat format) throws Exception {
        String source = HELD_MONITOR;
        List<String> breakpoints = aAndW(source);
        for (Run run : List.of(cli("held", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("held", source, format, InspectionPolicy.TRUSTED, breakpoints))) {
            run.assertCompleted("2" + NL + "1" + NL);
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// A"));
            assertThat(run.raw()).as(run.label()).contains(DROPPED);
        } // for
        Run fields = api("held", source, format, InspectionPolicy.FIELDS, breakpoints);
        fields.assertCompleted("2" + NL + "1" + NL);
        assertThat(fields.lines()).containsExactly(line(source, "// A"), line(source, "// W"));
        assertThat(fields.raw()).doesNotContain(DROPPED);
    }

    /**
     * The call needs the held worker and spins, raising events on its own breakpoints continuously, so it never
     * stalls; the event limit releases the worker, and the trace completes instead of spinning until the deadline. It
     * reports the dropped step W. The step at LOOP is main's own {@code size} call after the worker finishes; the spin
     * loop's steps during the call are not captured. This checks only that the release happens before the deadline;
     * {@code GuestInvocationTest} checks, with a fake clock, how the call's own events count toward the limits.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aCallSpinningOnAHeldThreadIsReleasedAtTheEventLimit(TraceFormat format) throws Exception {
        String source = SPIN_UNTIL_RELEASED;
        List<String> breakpoints = List.of(lineOf(source, "// A"), lineOf(source, "// W"), lineOf(source, "// LOOP"),
                lineOf(source, "// SPIN"));
        for (Run run : List.of(cli("spin", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("spin", source, format, InspectionPolicy.TRUSTED, breakpoints))) {
            run.assertCompleted("1 0" + NL);
            assertThat(run.raw()).as(run.label()).contains(DROPPED);
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// A"), line(source, "// LOOP"));
        } // for
    }

    /**
     * The worker hits W while the capture's call runs a busy loop for three times the stall limit. The call's thread
     * keeps running, so the worker is not released: its step is captured after A, as field-only inspection captures
     * it, and nothing is dropped.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aCallThatKeepsRunningKeepsTheHeldThreadsStep(TraceFormat format) throws Exception {
        String source = BUSY_CALL;
        List<String> breakpoints = aAndW(source);
        List<Integer> expected = List.of(line(source, "// A"), line(source, "// W"));
        for (Run run : List.of(cli("busy", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("busy", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("busy", source, format, InspectionPolicy.FIELDS, breakpoints))) {
            run.assertCompleted("2" + NL + "1" + NL);
            assertThat(run.lines()).as(run.label()).isEqualTo(expected);
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
    }

    /**
     * Other threads keep running while a capture's {@code toArray} runs, and every request stays enabled, so each
     * breakpoint they reach then is captured after the call: the trace has every hit of A and W that field-only
     * inspection captures, on every path.
     */
    @Test
    void stepsOtherThreadsTakeDuringToArrayAreCaptured() throws Exception {
        String source = STEPS_DURING_TO_ARRAY;
        List<String> breakpoints = List.of(lineOf(source, "// A"), lineOf(source, "// W"));
        int a = line(source, "// A");
        int w = line(source, "// W");
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("toArray", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("toArray", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("toArray", source, format, InspectionPolicy.FIELDS, breakpoints)));
        runs.addAll(batch(List.of(job("toArray", source, format, InspectionPolicy.TRUSTED, breakpoints),
                job("toArray again", source, format, InspectionPolicy.TRUSTED, breakpoints))));
        for (Run run : runs) {
            run.assertCompleted("10" + NL);
            assertThat(run.lines()).as(run.label()).filteredOn(line -> line == a).hasSize(10);
            assertThat(run.lines()).as(run.label()).filteredOn(line -> line == w).hasSize(45);
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
    }

    /**
     * {@code main} returns while a worker's capture waits for a call that stalls. The exit of {@code main} is kept, not
     * released with the other held threads, so the final state is captured after the call and a reusable guest ends the
     * job only then, when the worker can finish: the job completes on every path, as it does with field-only
     * inspection, and nothing is dropped. Under field-only inspection the worker prints before {@code main}.
     */
    @Test
    void mainReturningDuringACallIsHandledAfterTheCall() throws Exception {
        String source = MAIN_RETURNS_DURING_CALL;
        List<String> breakpoints = List.of(lineOf(source, "// W"));
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("main returns", source, format, InspectionPolicy.TRUSTED,
                breakpoints), api("main returns", source, format, InspectionPolicy.TRUSTED, breakpoints)));
        runs.addAll(batch(List.of(job("main returns", source, format, InspectionPolicy.TRUSTED, breakpoints))));
        Run fields = api("main returns", source, format, InspectionPolicy.FIELDS, breakpoints);
        fields.assertCompleted("2" + NL + "main" + NL);
        runs.add(fields);
        for (Run run : runs) {
            assertThat(run.complete()).as(run.raw()).isTrue();
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// W"));
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
    }

    /**
     * The capture at W suspended a thread that holds {@code System.out}'s lock. The capture skips that stream's flush
     * instead of waiting for the lock, which the printer holds for a second, or for the deadline. Field-only
     * inspection does not flush.
     */
    @Test
    void aCaptureSkipsTheFlushOfAStreamThatAnotherThreadHolds() throws Exception {
        String source = FLUSH_WAITS_FOR_PRINTER;
        List<String> breakpoints = List.of(lineOf(source, "// W"));
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("printer", source, format, InspectionPolicy.TRUSTED,
                breakpoints), api("printer", source, format, InspectionPolicy.TRUSTED, breakpoints)));
        runs.addAll(batch(List.of(job("printer", source, format, InspectionPolicy.TRUSTED, breakpoints))));
        runs.add(api("printer", source, format, InspectionPolicy.FIELDS, breakpoints));
        for (Run run : runs) {
            run.assertCompleted("slow" + NL);
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// W"));
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
    }

    /**
     * A flush that waits for a lock the capture's checks cannot see, held by a suspended thread, lets the other threads
     * run once it has stalled for half a second, so the worker leaves the monitor and the flush returns long before the
     * deadline, on every path. The worker raises no event meanwhile, so nothing is released without capture.
     */
    @Test
    void aFlushWaitingForALockTheChecksCannotSeeLetsOtherThreadsRun() throws Exception {
        String source = FLUSH_WAITS_FOR_A_HIDDEN_LOCK;
        List<String> breakpoints = List.of(lineOf(source, "// W"));
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("hidden lock", source, format, InspectionPolicy.TRUSTED,
                breakpoints), api("hidden lock", source, format, InspectionPolicy.TRUSTED, breakpoints)));
        runs.addAll(batch(List.of(job("hidden lock", source, format, InspectionPolicy.TRUSTED, breakpoints))));
        runs.add(api("hidden lock", source, format, InspectionPolicy.FIELDS, breakpoints));
        for (Run run : runs) {
            run.assertCompleted("1" + NL);
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// W"));
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
    }

    /**
     * Main's captures happen while the printer holds a stream's lock and takes steps in a submitted {@code toString}.
     * Each capture skips the flushes, so the printer is never held at a step while a flush waits for it: no event is
     * released, and the trace has every step that field-only inspection captures, on every path. That holds for a
     * platform printer of {@code System.out}, for a virtual one, whose ownership of the stream's monitor
     * {@code ObjectReference.owningThread} does not report from Java 23, for a printer of the stream that a
     * program-installed {@code System.out} wraps, whose lock the flush of {@code System.out} would wait for, and for a
     * platform or virtual printer that calls {@code toString} in its own {@code synchronized} block on
     * {@code System.out}, outside any stream method. It holds as well for a daemon printer in the JVM's top-level
     * thread group, which the tracer counts as a JVM system thread, as it does the finalizer that runs a program's
     * {@code finalize}. The step at the exit of {@code main} is left out of the comparison: chronological capture
     * omits it when it repeats the step before, which depends on when the printed output reaches the snapshots.
     *
     * @param printer The printer's case.
     */
    @ParameterizedTest
    @ValueSource(strings = { "platform", "virtual", "wrapped", "synchronized", "synchronized virtual",
            "system daemon" })
    void aPrinterTakingStepsWhileItHoldsTheStreamLockKeepsThem(String printer) throws Exception {
        String synchronizedPrint = "{ synchronized (System.out) { String text = slow.toString(); "
                + "System.out.println(text); } }";
        String source = switch (printer) {
        case "synchronized" -> PRINTER_TAKES_STEPS.replace("THREAD", "new Thread")
                .replace("STREAM.printf(\"%s%n\", slow)", synchronizedPrint);
        case "synchronized virtual" -> PRINTER_TAKES_STEPS.replace("THREAD", "Thread.ofVirtual().unstarted")
                .replace("STREAM.printf(\"%s%n\", slow)", synchronizedPrint);
        case "virtual" -> PRINTER_TAKES_STEPS.replace("THREAD", "Thread.ofVirtual().unstarted")
                .replace("STREAM", "System.out");
        case "system daemon" -> PRINTER_TAKES_STEPS
                .replace("THREAD", "Thread.ofPlatform().group(top).daemon().unstarted")
                .replace("STREAM", "System.out")
                .replace("/*SETUP*/", "ThreadGroup top = Thread.currentThread().getThreadGroup(); "
                        + "while (top.getParent() != null) { top = top.getParent(); }");
        case "wrapped" -> PRINTER_TAKES_STEPS.replace("THREAD", "new Thread").replace("STREAM", "orig")
                .replace("/*SETUP*/", "java.io.PrintStream orig = System.out; "
                        + "System.setOut(new java.io.PrintStream(orig, true));");
        default -> PRINTER_TAKES_STEPS.replace("THREAD", "new Thread").replace("STREAM", "System.out");
        };
        TraceFormat format = TraceFormat.MODERN;
        Run fields = api("printer steps", source, format, InspectionPolicy.FIELDS, null);
        fields.assertCompleted("slow10" + NL + "10" + NL);
        List<Run> runs = new ArrayList<>(List.of(cli("printer steps", source, format, InspectionPolicy.TRUSTED, null),
                api("printer steps", source, format, InspectionPolicy.TRUSTED, null)));
        runs.addAll(batch(List.of(job("printer steps", source, format, InspectionPolicy.TRUSTED, null))));
        int end = line(source, "// END");
        List<Integer> expected = fields.lines().stream().filter(line -> line != end).sorted().toList();
        assertThat(expected).as("the printer's steps").contains(line(source, "// T"));
        for (Run run : runs) {
            run.assertCompleted("slow10" + NL + "10" + NL);
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
            assertThat(run.lines().stream().filter(line -> line != end).sorted().toList()).as(run.label())
                    .isEqualTo(expected);
        } // for
    }

    /**
     * A capture still flushes the standard streams, whose output reaches the job's output: a character that
     * {@code System.out.write} leaves in the stream's buffer, with no newline to flush it, shows at the next step on
     * every path, on Java 21, whose standard streams end at a {@code FileOutputStream}, and on Java 25, whose standard
     * streams end at a subclass of it. On a dedicated guest, nothing else flushes it, as field-only inspection, which
     * does not flush, shows.
     */
    @Test
    void aCaptureFlushesOutputThatTheStandardStreamBuffers() throws Exception {
        String source = """
                public class Main {
                    public static void main(String[] args) {
                        System.out.write('?');
                        int w = 1; // W
                        System.out.println(w);
                    }
                }
                """;
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("buffered", source, format, InspectionPolicy.TRUSTED, null),
                api("buffered", source, format, InspectionPolicy.TRUSTED, null)));
        runs.addAll(batch(List.of(job("buffered", source, format, InspectionPolicy.TRUSTED, null))));
        for (Run run : runs) {
            run.assertCompleted("?1" + NL);
            assertThat(stdoutAt(run, line(source, "// W"))).as(run.label()).isEqualTo("?");
        } // for
        Run fields = cli("buffered", source, format, InspectionPolicy.FIELDS, null);
        fields.assertCompleted("?1" + NL);
        assertThat(stdoutAt(fields, line(source, "// W"))).as(fields.label()).isEmpty();
    }

    /** The output that a run's first step at a line shows. */
    private static String stdoutAt(Run run, int line) {
        for (JsonElement step : run.steps()) {
            if (step.getAsJsonObject().get("line").getAsInt() == line) {
                return step.getAsJsonObject().get("stdout").getAsString();
            } // if
        } // for
        throw new AssertionError(run.label() + ": no step at " + line);
    }

    /**
     * A capture does not flush a {@code System.out} whose output goes to a pipe, whose writer waits for its reader. At
     * main's step W, the reader is not held at T while a flush waits for it, so it keeps every step: each read takes
     * at most 64 of the 4000 bytes, so T is reached at least 63 times. At the reader's own step R, the capture does
     * not wait, until the deadline, for room that only the reader could make. Every path completes without releasing
     * an event.
     *
     * @param reader The reader's case.
     */
    @ParameterizedTest
    @ValueSource(strings = { "other thread", "capturing thread" })
    void aCaptureDoesNotFlushAStreamThatWritesToAPipe(String reader) throws Exception {
        boolean self = reader.equals("capturing thread");
        String source = self ? PIPE_SELF : PIPE_READER;
        List<String> breakpoints = self ? List.of(lineOf(source, "// R"))
                : List.of(lineOf(source, "// W"), lineOf(source, "// T"));
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("pipe", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("pipe", source, format, InspectionPolicy.TRUSTED, breakpoints)));
        runs.addAll(batch(List.of(job("pipe", source, format, InspectionPolicy.TRUSTED, breakpoints))));
        for (Run run : runs) {
            run.assertCompleted((self ? "4000" : "4001") + NL);
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
            if (self) {
                assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// R"));
            } else {
                int read = line(source, "// T");
                assertThat(run.lines()).as(run.label()).contains(line(source, "// W"));
                assertThat(run.lines().stream().filter(step -> step == read).count()).as(run.label())
                        .isGreaterThanOrEqualTo(63);
            } // if
        } // for
    }

    /**
     * The thread that a capture's {@code toArray} starts while the call has paused the job's requests ends that pause
     * before it runs, so its steps during the call are held and captured after it, as another thread's are, on a
     * dedicated guest and on consecutive jobs of a reused one. Field-only inspection makes no call and starts no
     * thread.
     */
    @Test
    void aThreadThatACallStartsKeepsItsSteps() throws Exception {
        String source = CALL_STARTS_A_THREAD;
        int bg = line(source, "// BG");
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("started", source, format, InspectionPolicy.TRUSTED, null),
                api("started", source, format, InspectionPolicy.TRUSTED, null)));
        runs.addAll(batch(List.of(job("started", source, format, InspectionPolicy.TRUSTED, null),
                job("started again", source, format, InspectionPolicy.TRUSTED, null))));
        for (Run run : runs) {
            run.assertCompleted("1" + NL);
            assertThat(run.lines()).as(run.label()).filteredOn(line -> line == bg).hasSize(20);
            assertThat(run.raw()).as(run.label()).doesNotContain(DROPPED);
        } // for
        Run fields = api("started", source, format, InspectionPolicy.FIELDS, null);
        fields.assertCompleted("1" + NL);
        assertThat(fields.lines()).as(fields.label()).doesNotContain(bg);
    }

    /**
     * An isolated quiet {@code toArray} call runs single-threaded; when it starts and joins a thread, the
     * stall-and-share fallback lets that thread run, ends the pause so its step is captured, and finishes without
     * deadlocking across CLI, Java API, and consecutive reused-guest batch jobs (issue #108).
     */
    @Test
    void anIsolatedQuietCallThatWaitsForAThreadItStartsSharesAndCompletes() throws Exception {
        String source = QUIET_CALL_JOINS_STARTED_THREAD;
        List<String> bps = List.of(lineOf(source, "// A"), lineOf(source, "// BG"));
        int aLine = line(source, "// A");
        List<Run> runs = new ArrayList<>(List.of(
                cli("quiet join modern", source, TraceFormat.MODERN, InspectionPolicy.TRUSTED, bps),
                api("quiet join pytutor", source, TraceFormat.PYTUTOR, InspectionPolicy.TRUSTED, bps)));
        runs.addAll(batch(List.of(
                job("quiet join 1", source, TraceFormat.MODERN, InspectionPolicy.TRUSTED, bps),
                job("quiet join 2", source, TraceFormat.PYTUTOR, InspectionPolicy.TRUSTED, bps))));
        for (Run run : runs) {
            run.assertCompleted("1:42" + NL);
            assertThat(run.lines()).as(run.label()).contains(aLine);
            assertThat(run.raw()).as(run.label()).contains("42");
        } // for
    }

    /**
     * A recursive call of {@code main} returns while the outer call holds the monitor that a worker's capture call
     * needs. That exit is released like any other held event once the call stalls, so the job completes on every path
     * instead of waiting for the deadline.
     */
    @Test
    void aRecursiveMainExitIsNotKeptDuringACall() throws Exception {
        String source = RECURSIVE_MAIN_HOLDS_MONITOR;
        TraceFormat format = TraceFormat.MODERN;
        List<Run> runs = new ArrayList<>(List.of(cli("recursive main", source, format, InspectionPolicy.TRUSTED,
                null), api("recursive main", source, format, InspectionPolicy.TRUSTED, null),
                api("recursive main", source, format, InspectionPolicy.FIELDS, null)));
        runs.addAll(batch(List.of(job("recursive main", source, format, InspectionPolicy.TRUSTED, null))));
        for (Run run : runs) {
            run.assertCompleted("2" + NL + "done" + NL);
            assertThat(run.lines()).as(run.label()).contains(line(source, "// W"));
        } // for
    }

    /**
     * On a reused guest, the harness reaches its job-completion sentinel while a worker's capture still waits for a
     * call that stalls. The sentinel is kept, not dropped when the call releases held threads, so the loop ends the
     * job there. The capture's call kept the worker running past the harness's 250 ms join, so the guest is replaced
     * and the job reports {@code guest_exit}, as any job whose threads outlive that join does; W is captured, and the
     * next job runs on the replacement guest.
     */
    @Test
    void theJobCompletionSentinelIsKeptDuringACall() throws Exception {
        String source = JOB_ENDS_DURING_CALL;
        List<String> breakpoints = List.of(lineOf(source, "// W"));
        List<Run> runs = batch(List.of(job("ends", source, TraceFormat.MODERN, InspectionPolicy.TRUSTED, breakpoints),
                job("next", FOREIGN_BREAKPOINT, TraceFormat.MODERN, InspectionPolicy.TRUSTED,
                        aAndW(FOREIGN_BREAKPOINT))));
        Run ended = runs.get(0);
        assertThat(ended.stopReason()).as(ended.raw()).isEqualTo("guest_exit");
        assertThat(ended.lines()).as(ended.label()).containsExactly(line(source, "// W"));
        assertThat(ended.raw()).as("the sentinel is not dropped").doesNotContain(DROPPED);
        runs.get(1).assertCompleted("2" + NL + "1" + NL);
        assertThat(runs.get(1).lines()).as(runs.get(1).label()).containsExactly(line(FOREIGN_BREAKPOINT, "// A"),
                line(FOREIGN_BREAKPOINT, "// W"));
    }

    /**
     * The guest exits while the capture at A waits for a call. The call returns, the capture keeps its snapshot, and
     * the job ends as a guest exit, as it does with field-only inspection. Only the dedicated guest
     * waits for the guest process to end before it reports, so only its result is sure to carry the exit code; a
     * persistent guest's result carries it when the process has already ended.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void theGuestExitingDuringACallEndsTheJobAsAGuestExit(TraceFormat format) throws Exception {
        String source = EXIT_DURING_CALL;
        List<String> breakpoints = List.of(lineOf(source, "// A"));
        Run dedicated = cli("exit", source, format, InspectionPolicy.TRUSTED, breakpoints);
        assertThat(dedicated.raw()).as(dedicated.label()).contains("\"guestExitCode\":7");
        for (Run run : List.of(dedicated, api("exit", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("exit", source, format, InspectionPolicy.FIELDS, breakpoints))) {
            assertThat(run.complete()).as(run.raw()).isFalse();
            assertThat(run.stopReason()).as(run.raw()).isEqualTo("guest_exit");
            assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// A"));
        } // for
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Calls that fail, contend, or load classes

    /** The accessor's exception ends only the call; inspection falls back to the map's fields and tracing goes on. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aCallThatThrowsFallsBackWithoutStalling(TraceFormat format) throws Exception {
        String source = ENTRY_SET_THROWS;
        List<String> breakpoints = List.of(lineOf(source, "// A"));
        for (Run run : List.of(cli("throws", source, format, InspectionPolicy.TRUSTED, breakpoints),
                api("throws", source, format, InspectionPolicy.TRUSTED, breakpoints),
                cli("throws -a", source, format, InspectionPolicy.TRUSTED, null),
                api("throws -a", source, format, InspectionPolicy.TRUSTED, null))) {
            run.assertCompleted("1" + NL);
            assertThat(run.lines()).as(run.label()).contains(line(source, "// A"));
        } // for
    }

    /** S1 on a dedicated guest run by the CLI command: the call that loads {@code Cell} completes. */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void s1OnTheCliCompletesAndShowsTheMap(TraceFormat format) throws Exception {
        Run run = cli("S1", S1, format, InspectionPolicy.TRUSTED, null);
        run.assertCompleted("2" + NL);
        assertBoxInspected(run);
    }

    /**
     * A worker holds a synchronized wrapper's monitor during the capture at A. Platform inspection calls let every
     * thread run, so the worker releases the monitor and the call returns; the capture shows the wrapper's elements.
     */
    @ParameterizedTest
    @EnumSource(TraceFormat.class)
    void aCallContendingForAMonitorAnotherThreadHoldsCompletes(TraceFormat format) throws Exception {
        for (String lock : List.of("list", "map")) {
            String source = CONTENDED.replace("/*LOCK*/", lock);
            List<String> breakpoints = List.of(lineOf(source, "// A"));
            for (Run run : List.of(cli("lock " + lock, source, format, InspectionPolicy.TRUSTED, breakpoints),
                    api("lock " + lock, source, format, InspectionPolicy.TRUSTED, breakpoints))) {
                run.assertCompleted("1" + NL);
                assertThat(run.lines()).as(run.label()).containsExactly(line(source, "// A"));
                String heap = run.steps().get(0).getAsJsonObject().get("heap").toString();
                assertThat(heap).as(run.label()).contains("4").contains("5").contains("\"k\"").contains("6");
            } // for
        } // for
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Reused guest

    /**
     * Every case above as consecutive jobs on one reused guest, ending with a guest exit and a job on the replacement
     * guest. Each job's events stay with that job: later jobs start with no event deferred by an earlier one.
     */
    @Test
    void consecutiveJobsOnAReusedGuest() throws Exception {
        TraceFormat modern = TraceFormat.MODERN;
        TraceFormat pytutor = TraceFormat.PYTUTOR;
        InspectionPolicy trusted = InspectionPolicy.TRUSTED;
        String list = CONTENDED.replace("/*LOCK*/", "list");
        List<Run> runs = batch(List.of(
                job("breakpoint", FOREIGN_BREAKPOINT, modern, trusted, aAndW(FOREIGN_BREAKPOINT)),
                job("exception", FOREIGN_EXCEPTION, pytutor, trusted, List.of(lineOf(FOREIGN_EXCEPTION, "// A"))),
                job("held", HELD_MONITOR, modern, trusted, aAndW(HELD_MONITOR)),
                job("throws", ENTRY_SET_THROWS, pytutor, trusted, List.of(lineOf(ENTRY_SET_THROWS, "// A"))),
                job("throws -a", ENTRY_SET_THROWS, modern, trusted, null),
                job("s1", S1, pytutor, trusted, null),
                job("lock", list, modern, trusted, List.of(lineOf(list, "// A"))),
                job("breakpoint again", FOREIGN_BREAKPOINT, pytutor, trusted, aAndW(FOREIGN_BREAKPOINT)),
                job("exit", EXIT_DURING_CALL, modern, trusted, List.of(lineOf(EXIT_DURING_CALL, "// A"))),
                job("after exit", FOREIGN_BREAKPOINT, modern, trusted, aAndW(FOREIGN_BREAKPOINT))));
        List<Integer> aw = List.of(line(FOREIGN_BREAKPOINT, "// A"), line(FOREIGN_BREAKPOINT, "// W"));
        for (int i : new int[] { 0, 7, 9 }) {
            runs.get(i).assertCompleted("2" + NL + "1" + NL);
            assertThat(runs.get(i).lines()).as(runs.get(i).label()).isEqualTo(aw);
        } // for
        assertThat(runs.get(1).stopReason()).as(runs.get(1).raw()).isEqualTo("guest_exception");
        assertThat(runs.get(1).lines()).as(runs.get(1).label()).contains(line(FOREIGN_EXCEPTION, "// THROW"));
        runs.get(2).assertCompleted("2" + NL + "1" + NL);
        assertThat(runs.get(2).lines()).as(runs.get(2).label()).containsExactly(line(HELD_MONITOR, "// A"));
        assertThat(runs.get(2).raw()).as(runs.get(2).label()).contains(DROPPED);
        runs.get(3).assertCompleted("1" + NL);
        assertThat(runs.get(3).raw()).as("dropped sets stay with their job").doesNotContain(DROPPED);
        runs.get(4).assertCompleted("1" + NL);
        runs.get(5).assertCompleted("2" + NL);
        assertBoxInspected(runs.get(5));
        runs.get(6).assertCompleted("1" + NL);
        assertThat(runs.get(8).stopReason()).as(runs.get(8).raw()).isEqualTo("guest_exit");
        assertThat(runs.get(8).lines()).as(runs.get(8).label()).containsExactly(line(EXIT_DURING_CALL, "// A"));
    }
}
