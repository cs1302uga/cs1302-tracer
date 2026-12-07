package cs1302.tracer.internal.batch;

import static org.assertj.core.api.Assertions.assertThat;

import cs1302.tracer.api.TraceLimits;
import cs1302.tracer.internal.execution.TraceResult;
import cs1302.tracer.internal.serialize.TraceRendering;
import cs1302.tracer.internal.trace.PersistentGuestSession;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Real-guest tests that cleanup code an earlier batch job leaves behind cannot print into a later job's standard
 * output on the same worker (issue #107).
 *
 * <p>Each scenario runs an earlier job that leaves something behind when its entry method returns: unreachable objects
 * with a printing {@code finalize()}, a printing {@code Cleaner} action, a thread that keeps printing, or a
 * {@code finalize()} call that is still running. The later job is the same in every scenario: it collects garbage,
 * waits about a second, and prints one line. The worker is constructed so that neither the job count nor the object-ID
 * limit replaces its guest, so whatever keeps the earlier job's output out of the later job has to come from the
 * handling of the leftover cleanup itself.</p>
 *
 * <p>The earlier job's own result must not change: it completes with no stop reason, in particular not
 * {@code guest_exit}, and renders the same after the later job has run. The control tests run the same pairs of jobs
 * with a new guest for every job, which shows that the later job prints nothing else by itself.</p>
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class EarlierJobCleanupIsolationTest {

    /** The only line the later job prints. */
    private static final String LATER_OUTPUT = "B done\n";

    /**
     * The later job. It collects garbage until a weak reference of its own is cleared, so the collection has
     * processed references, then stays alive for a second so that the guest's finalizer, cleaner, and leftover
     * threads have time to run. It tests the reference with {@code refersTo}: in a traced guest on JDK 21 and 25, a
     * {@code get()} before each collection kept the referent alive.
     */
    private static final String LATER_SOURCE = """
            import java.lang.ref.WeakReference;

            public class Main {
                public static void main(String[] args) throws Exception {
                    WeakReference<Object> canary = new WeakReference<>(new Object());
                    for (int i = 0; i < 100 && !canary.refersTo(null); i++) {
                        System.gc();
                        Thread.sleep(20);
                    }
                    Thread.sleep(1000);
                    System.out.println("B done");
                }
            }
            """;

    /** Leaves five unreachable objects whose {@code finalize()} prints; no collection runs during the job. */
    private static final String FINALIZER_SOURCE = """
            public class Main {
                static class F {
                    final int i;
                    F(int i) {
                        this.i = i;
                    }
                    @Override
                    protected void finalize() {
                        System.out.println("A finalized " + i);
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

    /** Registers a printing action on an object it drops, and drops the {@code Cleaner} too. */
    private static final String CLEANER_DROPPED_SOURCE = """
            import java.lang.ref.Cleaner;

            public class Main {
                public static void main(String[] args) {
                    Cleaner cleaner = Cleaner.create();
                    cleaner.register(new Object(), () -> System.out.println("A cleaned"));
                    System.out.println("A done");
                }
            }
            """;

    /** Registers a printing action on an object it drops, and keeps the {@code Cleaner} in a static field. */
    private static final String CLEANER_KEPT_SOURCE = """
            import java.lang.ref.Cleaner;

            public class Main {
                static final Cleaner CLEANER = Cleaner.create();

                public static void main(String[] args) {
                    CLEANER.register(new Object(), () -> System.out.println("A cleaned"));
                    System.out.println("A done");
                }
            }
            """;

    /**
     * Leaves a daemon thread that prints every 200 ms. The thread is in the top-level thread group and has the
     * system class loader as its context class loader, so the harness does not recognize it as a job thread.
     */
    private static final String ESCAPED_THREAD_SOURCE = """
            public class Main {
                public static void main(String[] args) {
                    ThreadGroup root = Thread.currentThread().getThreadGroup();
                    while (root.getParent() != null) {
                        root = root.getParent();
                    }
                    Thread ticker = new Thread(root, () -> {
                        while (true) {
                            try {
                                Thread.sleep(200);
                            } catch (InterruptedException ignored) {
                                // keep printing
                            }
                            System.out.println("A tick");
                        }
                    }, "left-behind");
                    ticker.setDaemon(true);
                    ticker.setContextClassLoader(ClassLoader.getSystemClassLoader());
                    ticker.start();
                    System.out.println("A done");
                }
            }
            """;

    /** Leaves a daemon thread in the job's own thread group that prints every 200 ms and ends when interrupted. */
    private static final String INTERRUPTIBLE_THREAD_SOURCE = """
            public class Main {
                public static void main(String[] args) {
                    Thread ticker = new Thread(() -> {
                        try {
                            while (true) {
                                Thread.sleep(200);
                                System.out.println("A tick");
                            }
                        } catch (InterruptedException stopped) {
                            // ends with the job
                        }
                    }, "left-behind");
                    ticker.setDaemon(true);
                    ticker.start();
                    System.out.println("A done");
                }
            }
            """;

    /** Leaves a daemon thread in the job's own thread group that prints every 200 ms and ignores interruption. */
    private static final String UNINTERRUPTIBLE_THREAD_SOURCE = """
            public class Main {
                public static void main(String[] args) {
                    Thread ticker = new Thread(() -> {
                        while (true) {
                            try {
                                Thread.sleep(200);
                            } catch (InterruptedException ignored) {
                                // keep printing
                            }
                            System.out.println("A tick");
                        }
                    }, "left-behind");
                    ticker.setDaemon(true);
                    ticker.start();
                    System.out.println("A done");
                }
            }
            """;

    /** Leaves a virtual thread that prints every 200 ms. */
    private static final String VIRTUAL_THREAD_SOURCE = """
            public class Main {
                public static void main(String[] args) {
                    Thread.startVirtualThread(() -> {
                        while (true) {
                            try {
                                Thread.sleep(200);
                            } catch (InterruptedException ignored) {
                                // keep printing
                            }
                            System.out.println("A tick");
                        }
                    });
                    System.out.println("A done");
                }
            }
            """;

    /**
     * Returns from its entry method while the guest's finalizer thread is inside a {@code finalize()} that sleeps
     * for 750 ms and then prints.
     */
    private static final String RUNNING_FINALIZER_SOURCE = """
            public class Main {
                static volatile boolean started;

                static class Slow {
                    @Override
                    protected void finalize() throws InterruptedException {
                        started = true;
                        Thread.sleep(750);
                        System.out.println("A finalized late");
                    }
                }

                public static void main(String[] args) throws Exception {
                    new Slow();
                    while (!started) {
                        System.gc();
                        Thread.sleep(10);
                    }
                    System.out.println("A done");
                }
            }
            """;

    /** Standard output of an earlier job that prints nothing after its entry method returns. */
    private static final String EARLIER_OUTPUT = "A done\n";

    /**
     * Standard output of an earlier job with a printing thread: the thread's lines belong to the earlier job while
     * that job is still running, which a slow host can make long enough for a line or two.
     */
    private static final String EARLIER_OUTPUT_WITH_TICKS = "A done\n(?:A tick\n)*";

    /** An earlier job that leaves cleanup behind on a guest that stays alive. */
    private enum Leftover {

        /** Unreachable objects with a printing {@code finalize()}. */
        FINALIZER(FINALIZER_SOURCE, EARLIER_OUTPUT),
        /** A printing {@code Cleaner} action, with the {@code Cleaner} dropped. */
        CLEANER_DROPPED(CLEANER_DROPPED_SOURCE, EARLIER_OUTPUT),
        /** A printing {@code Cleaner} action, with the {@code Cleaner} in a static field. */
        CLEANER_KEPT(CLEANER_KEPT_SOURCE, EARLIER_OUTPUT),
        /** A printing daemon thread that the harness does not recognize as a job thread. */
        ESCAPED_THREAD(ESCAPED_THREAD_SOURCE, EARLIER_OUTPUT_WITH_TICKS),
        /** A printing daemon thread in the job's thread group that ends when interrupted. */
        INTERRUPTIBLE_THREAD(INTERRUPTIBLE_THREAD_SOURCE, EARLIER_OUTPUT_WITH_TICKS),
        /** A printing virtual thread. */
        VIRTUAL_THREAD(VIRTUAL_THREAD_SOURCE, EARLIER_OUTPUT_WITH_TICKS),
        /** A {@code finalize()} call that is still running when the job ends. */
        RUNNING_FINALIZER(RUNNING_FINALIZER_SOURCE, EARLIER_OUTPUT);

        private final String source;
        private final String output;

        /**
         * Describes an earlier job.
         *
         * @param source The job's source.
         * @param output Regular expression that the job's whole standard output must match.
         */
        Leftover(String source, String output) {
            this.source = source;
            this.output = output;
        } // Leftover

    } // Leftover

    /** Scenario 1: {@code finalize()} of objects that an earlier job left unreachable. */
    @Test
    @DisplayName("An earlier job's finalizers do not print into a later job's output (#107)")
    void finalizersOfAnEarlierJobDoNotPrintIntoALaterJob() {
        assertLaterJobIsIsolatedFrom(Leftover.FINALIZER);
    } // finalizersOfAnEarlierJobDoNotPrintIntoALaterJob

    /**
     * Scenario 2: a {@code Cleaner} action that an earlier job registered on an object it dropped.
     *
     * @param leftover Whether the earlier job dropped its {@code Cleaner} or kept it in a static field.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Leftover.class, names = { "CLEANER_DROPPED", "CLEANER_KEPT" })
    @DisplayName("An earlier job's Cleaner action does not print into a later job's output (#107)")
    void cleanerActionOfAnEarlierJobDoesNotPrintIntoALaterJob(Leftover leftover) {
        assertLaterJobIsIsolatedFrom(leftover);
    } // cleanerActionOfAnEarlierJobDoesNotPrintIntoALaterJob

    /** Scenario 3: a daemon thread that an earlier job started outside its own thread group. */
    @Test
    @DisplayName("A thread an earlier job left outside its thread group does not print into a later job's output"
            + " (#107)")
    void threadOutsideTheJobGroupDoesNotPrintIntoALaterJob() {
        assertLaterJobIsIsolatedFrom(Leftover.ESCAPED_THREAD);
    } // threadOutsideTheJobGroupDoesNotPrintIntoALaterJob

    /** Scenario 3, the ordinary case: the harness interrupts a daemon thread in the job's own thread group. */
    @Test
    @DisplayName("A job thread that ends when interrupted does not print into a later job's output")
    void interruptibleJobThreadDoesNotPrintIntoALaterJob() {
        assertLaterJobIsIsolatedFrom(Leftover.INTERRUPTIBLE_THREAD);
    } // interruptibleJobThreadDoesNotPrintIntoALaterJob

    /**
     * Scenario 3, the documented exception to an unchanged earlier result: a job thread that outlives the harness's
     * interrupt and join ends the guest, and its own job reports {@code guest_exit}. The later job then runs on a new
     * guest.
     */
    @Test
    @DisplayName("A job thread that ignores interruption ends its guest, and the later job runs on a new one")
    void uninterruptibleJobThreadEndsItsGuestBeforeALaterJob() {
        AtomicInteger launches = new AtomicInteger();
        try (BatchTraceWorker worker = reusingWorker(launches)) {
            TraceResult earlier = worker.execute(job("earlier", UNINTERRUPTIBLE_THREAD_SOURCE)).result();
            assertThat(earlier.stopReason()).as(describe(earlier)).isEqualTo("guest_exit");
            assertThat(earlier.stdout()).as(describe(earlier)).matches(EARLIER_OUTPUT_WITH_TICKS);
            TraceResult later = worker.execute(job("later", LATER_SOURCE)).result();
            assertLaterJob(later, "new guest after " + describe(earlier));
        } // try
        assertThat(launches).hasValue(2);
    } // uninterruptibleJobThreadEndsItsGuestBeforeALaterJob

    /** Scenario 4: a virtual thread that an earlier job left running. */
    @Test
    @DisplayName("A virtual thread an earlier job left running does not print into a later job's output (#107)")
    void virtualThreadOfAnEarlierJobDoesNotPrintIntoALaterJob() {
        assertLaterJobIsIsolatedFrom(Leftover.VIRTUAL_THREAD);
    } // virtualThreadOfAnEarlierJobDoesNotPrintIntoALaterJob

    /** Scenario 5: a {@code finalize()} call that is still running when the earlier job ends. */
    @Test
    @DisplayName("A finalizer still running when an earlier job ends does not print into a later job's output (#107)")
    void finalizerRunningAtJobEndDoesNotPrintIntoALaterJob() {
        assertLaterJobIsIsolatedFrom(Leftover.RUNNING_FINALIZER);
    } // finalizerRunningAtJobEndDoesNotPrintIntoALaterJob

    /** Control: the later job prints only its own line on a guest that has run nothing else. */
    @Test
    @DisplayName("Control: the later job alone on a new guest prints only its own output")
    void laterJobAloneOnANewGuestPrintsOnlyItsOwnOutput() {
        AtomicInteger launches = new AtomicInteger();
        try (BatchTraceWorker worker = reusingWorker(launches)) {
            assertLaterJob(worker.execute(job("later", LATER_SOURCE)).result(), "no earlier job");
        } // try
        assertThat(launches).hasValue(1);
    } // laterJobAloneOnANewGuestPrintsOnlyItsOwnOutput

    /**
     * Control: with a new guest for every job, the later job prints only its own line after each earlier job.
     *
     * @param leftover Earlier job.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Leftover.class)
    @DisplayName("Control: on a new guest, the later job prints only its own output after each earlier job")
    void laterJobOnANewGuestPrintsOnlyItsOwnOutput(Leftover leftover) {
        AtomicInteger launches = new AtomicInteger();
        try (BatchTraceWorker worker = new BatchTraceWorker(1, () -> launch(launches), Long.MAX_VALUE)) {
            TraceResult earlier = worker.execute(job("earlier", leftover.source)).result();
            assertEarlierJob(earlier, leftover);
            TraceResult later = worker.execute(job("later", LATER_SOURCE)).result();
            assertLaterJob(later, "new guest after " + describe(earlier));
        } // try
        assertThat(launches).hasValue(2);
    } // laterJobOnANewGuestPrintsOnlyItsOwnOutput

    /**
     * Runs an earlier job and then the later job on one worker that reuses its guest by job count and object IDs, and
     * checks that the later job's output is its own and that the earlier job's result is complete and unchanged.
     *
     * @param leftover Earlier job.
     */
    private static void assertLaterJobIsIsolatedFrom(Leftover leftover) {
        AtomicInteger launches = new AtomicInteger();
        try (BatchTraceWorker worker = reusingWorker(launches)) {
            TraceResult earlier = worker.execute(job("earlier", leftover.source)).result();
            assertEarlierJob(earlier, leftover);
            String rendered = TraceRendering.freeze(earlier, false).json();

            TraceResult later = worker.execute(job("later", LATER_SOURCE)).result();
            assertThat(TraceRendering.freeze(earlier, false).json()).as("earlier job's result after the later job")
                    .isEqualTo(rendered);
            assertLaterJob(later, "guest launches=" + launches + ", after " + describe(earlier));
        } // try
    } // assertLaterJobIsIsolatedFrom

    /**
     * Checks that an earlier job completed with only its own output, and in particular did not end its guest.
     *
     * @param earlier Earlier job's result.
     * @param leftover Earlier job.
     */
    private static void assertEarlierJob(TraceResult earlier, Leftover leftover) {
        assertThat(earlier.stopReason()).as(describe(earlier)).isNull();
        assertThat(earlier.status()).as(describe(earlier)).isEqualTo("completed");
        assertThat(earlier.complete()).as(describe(earlier)).isTrue();
        assertThat(earlier.stdout()).as(describe(earlier)).matches(leftover.output);
        assertThat(earlier.stderr()).as(describe(earlier)).isEmpty();
    } // assertEarlierJob

    /**
     * Checks that the later job completed and that its output holds only its own line.
     *
     * @param later Later job's result.
     * @param context What ran before the later job, for the failure message.
     */
    private static void assertLaterJob(TraceResult later, String context) {
        assertThat(later.stdout()).as("later job's stdout (%s); later job: %s", context, describe(later))
                .isEqualTo(LATER_OUTPUT);
        assertThat(later.stderr()).as("later job's stderr (%s)", context).isEmpty();
        assertThat(later.stopReason()).as(describe(later)).isNull();
        assertThat(later.status()).as(describe(later)).isEqualTo("completed");
    } // assertLaterJob

    /**
     * Creates a worker that neither the job count nor the object-ID limit makes replace its guest.
     *
     * @param launches Counter of guest launches.
     * @return The worker.
     */
    private static BatchTraceWorker reusingWorker(AtomicInteger launches) {
        return new BatchTraceWorker(100, () -> launch(launches), Long.MAX_VALUE);
    } // reusingWorker

    /**
     * Launches a real guest and counts the launch.
     *
     * @param launches Counter of guest launches.
     * @return The new guest session.
     * @throws Exception If the guest cannot be launched.
     */
    private static PersistentGuestSession launch(AtomicInteger launches) throws Exception {
        launches.incrementAndGet();
        return PersistentGuestSession.create();
    } // launch

    /**
     * Builds a single-stack job that records one snapshot, at the end of the entry method.
     *
     * @param id Job ID.
     * @param source Job source.
     * @return The request.
     */
    private static BatchJobRequest job(String id, String source) {
        TraceLimits limits = TraceLimits.instructorDefaults().toBuilder().timeoutMillis(30_000).build();
        return BatchJobRequest.builder().id(id).source(source).format("modern").limits(limits).build();
    } // job

    /**
     * Describes a result for a failure message.
     *
     * @param result Job result.
     * @return Its status, stop reason, output, and diagnostics.
     */
    private static String describe(TraceResult result) {
        return "status=%s stopReason=%s stdout=<%s> stderr=<%s> diagnostics=%s".formatted(result.status(),
                result.stopReason(), result.stdout(), result.stderr(), result.diagnostics());
    } // describe

} // EarlierJobCleanupIsolationTest
