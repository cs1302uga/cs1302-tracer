package cs1302.tracer.internal.trace;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.request.EventRequest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Registers a job's prepared submitted class: its breakpoints, its static lambda watchpoints, and its place among the
 * job's loaded classes. Dedicated and persistent event loops, and the guest calls their captures make, decide which
 * classes belong to the job and share this registration. Call it while the class's class-prepare event still holds
 * the guest suspended, so the requests exist before any of the class's code runs.
 */
final class JobClassRegistration {

    /** Prevents utility construction. */
    private JobClassRegistration() {} // JobClassRegistration

    /**
     * Registers a prepared class once. A class already among the loaded classes is left as it is, so registering the
     * same class again creates no duplicate requests.
     *
     * @param vm Guest.
     * @param type Prepared class that belongs to the job.
     * @param specs The job's breakpoint specifications.
     * @param analysis The job's source analysis.
     * @param loaded The job's loaded classes, in registration order.
     * @return Requests created for the class, which the job owns; empty when the class was already registered.
     * @throws AbsentInformationException If the class lacks line information.
     */
    static List<EventRequest> register(VirtualMachine vm, ReferenceType type, Collection<BreakpointSpec> specs,
            SourceAnalysis analysis, Set<ReferenceType> loaded) throws AbsentInformationException {
        if (loaded.contains(type)) {
            return List.of();
        } // if
        List<EventRequest> created = new ArrayList<>(DebugTraceHelper.registerBreakpoints(vm, type, specs));
        created.addAll(StaticLambdaOrigins.watch(vm, type, analysis));
        loaded.add(type);
        return created;
    } // register

} // JobClassRegistration
