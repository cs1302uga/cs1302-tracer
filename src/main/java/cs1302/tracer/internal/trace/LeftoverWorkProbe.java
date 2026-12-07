package cs1302.tracer.internal.trace;

import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import java.util.List;
import java.util.Set;

/**
 * Reads, over JDI, whether a completed job left work on a reusable guest that could still run code during a later
 * job (issue #107).
 *
 * <p>A probe is created once per guest by {@link #baseline}, at the guest's first ready sentinel, and asked by
 * {@link #inspect} at each completed sentinel. Both run while every guest thread is suspended. They only read: they
 * invoke no guest method, resume no thread, create no guest object, and force no garbage collection.</p>
 *
 * <p>Three names the probe reads are private to the JDK: the class {@value #FINALIZER_CLASS}, its static field
 * {@value #UNFINALIZED_FIELD}, and its method {@value #RUN_FINALIZER_METHOD}. They were checked on JDK 21 and JDK 25,
 * where an object with a nontrivial {@code finalize()} stays on the list headed by that field from its registration
 * until that method unlinks it, and that method unlinks it before it calls {@code finalize()}. The probe fails closed:
 * a guest whose JDK lacks any of the names, or any read that fails, is reported as {@link LeftoverWork#UNKNOWN}, which
 * counts as leftover work. Neither method throws.</p>
 */
final class LeftoverWorkProbe {

    /** JDK-private: the class that lists objects awaiting finalization and calls {@code finalize()}. */
    static final String FINALIZER_CLASS = "java.lang.ref.Finalizer";
    /** JDK-private: static head of that list; {@code null} when nothing awaits finalization. */
    static final String UNFINALIZED_FIELD = "unfinalized";
    /** JDK-private: the method of that class that unlinks a node and then calls {@code finalize()}. */
    static final String RUN_FINALIZER_METHOD = "runFinalizer";

    /** Probe of a guest whose baseline was not read. It reports {@link LeftoverWork#UNKNOWN} at every stop. */
    static final LeftoverWorkProbe UNVERIFIED = new LeftoverWorkProbe(null, null, null, Set.of());

    /** The guest, or {@code null} for {@link #UNVERIFIED}. */
    private final VirtualMachine vm;
    /** The guest's {@value #FINALIZER_CLASS} mirror. */
    private final ReferenceType finalizerType;
    /** The guest's {@value #UNFINALIZED_FIELD} field mirror. */
    private final Field unfinalized;
    /**
     * Threads that were alive at the guest's first ready sentinel. The mirrors are held for the probe's lifetime,
     * which keeps JDI from disposing of their object IDs, so a baseline thread never comes back under a new mirror.
     */
    private final Set<ThreadReference> baselineThreads;

    /**
     * Creates a probe.
     *
     * @param vm The guest, or {@code null} for a probe that reads nothing.
     * @param finalizerType The guest's {@value #FINALIZER_CLASS} mirror.
     * @param unfinalized The guest's {@value #UNFINALIZED_FIELD} field mirror.
     * @param baselineThreads Threads that were alive before the guest's first job.
     */
    private LeftoverWorkProbe(VirtualMachine vm, ReferenceType finalizerType, Field unfinalized,
            Set<ThreadReference> baselineThreads) {
        this.vm = vm;
        this.finalizerType = finalizerType;
        this.unfinalized = unfinalized;
        this.baselineThreads = baselineThreads;
    } // LeftoverWorkProbe

    /**
     * Checks that the guest's JDK has the structure the probe reads and records the guest's threads. Call this with
     * every guest thread suspended, before the guest's first job. It never throws.
     *
     * @param vm The guest.
     * @return A probe for the guest, or {@link #UNVERIFIED} if a name is missing, the field is not a static
     *         {@value #FINALIZER_CLASS}, or a read failed.
     */
    static LeftoverWorkProbe baseline(VirtualMachine vm) {
        try {
            List<ReferenceType> types = vm.classesByName(FINALIZER_CLASS);
            if (types.isEmpty()) {
                return UNVERIFIED;
            } // if
            ReferenceType type = types.getFirst();
            Field field = type.fieldByName(UNFINALIZED_FIELD);
            if (field == null || !field.isStatic() || !FINALIZER_CLASS.equals(field.typeName())
                    || type.methodsByName(RUN_FINALIZER_METHOD).isEmpty()) {
                return UNVERIFIED;
            } // if
            return new LeftoverWorkProbe(vm, type, field, Set.copyOf(vm.allThreads()));
        } catch (RuntimeException unreadable) {
            return UNVERIFIED;
        } // try
    } // baseline

    /**
     * Reads what the job that just completed left on the guest. Call this with every guest thread suspended at a
     * completed sentinel. It never throws.
     *
     * <p>The first match wins: a live thread that is not a baseline thread, then an object awaiting finalization,
     * then a frame declared by {@value #FINALIZER_CLASS} on any thread, which is a {@code finalize()} call in
     * progress.</p>
     *
     * @return The reading; {@link LeftoverWork#UNKNOWN} for an unverified probe or a read that failed.
     */
    LeftoverWork inspect() {
        if (vm == null) {
            return LeftoverWork.UNKNOWN;
        } // if
        try {
            List<ThreadReference> live = vm.allThreads();
            if (!baselineThreads.containsAll(live)) {
                return LeftoverWork.LIVE_THREAD;
            } // if
            if (finalizerType.getValue(unfinalized) != null) {
                return LeftoverWork.UNFINALIZED;
            } // if
            for (ThreadReference thread : live) {
                for (StackFrame frame : thread.frames()) {
                    if (finalizerType.equals(frame.location().declaringType())) {
                        return LeftoverWork.FINALIZING;
                    } // if
                } // for
            } // for
            return LeftoverWork.NONE;
        } catch (RuntimeException | IncompatibleThreadStateException unreadable) {
            return LeftoverWork.UNKNOWN;
        } // try
    } // inspect

} // LeftoverWorkProbe
