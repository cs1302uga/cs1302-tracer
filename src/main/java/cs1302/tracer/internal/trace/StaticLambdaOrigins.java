package cs1302.tracer.internal.trace;

import com.sun.jdi.Field;
import com.sun.jdi.Location;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.ModificationWatchpointRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Identifies, at run time, the object that a static field's reconstructed lambda initializer stored, so snapshot
 * capture shows the initializer's source text only while the field still holds that object.
 *
 * <p>Source analysis knows the initializer's text but not which guest object it produced. A field can later hold an
 * instance of a named class, a different lambda, {@code null}, or the original object again, and a different lambda
 * may come from the same declaring class and even the same source line. The name of a hidden lambda class identifies
 * only its declaring class, and matching the implementation method that a hidden class calls (read through JDI
 * bytecode and constant-pool access) to a source line cannot separate two lambdas written on one line, such as
 * {@code F = x -> x + 1, G = y -> y * 3}. This class therefore records the object itself: when a submitted class is
 * prepared, before its static initializer runs, every field with a reconstructed lambda initializer gets a
 * modification watchpoint. The first store into the field from the declaring type's static initializer at a line of
 * the field's declarator is the initializer's own store; its value is the initializer's object, which the request
 * keeps as a property before it is disabled, so later stores raise no events. javac attributes that store to the
 * declarator's first line. Stores by other methods or classes have other locations, and source analysis declines to
 * reconstruct a field that its type also assigns on a declarator line in code that may run in the static initializer,
 * so no other static initializer store can be mistaken for the initializer's.
 *
 * <p>Watchpoints use {@link EventRequest#SUSPEND_NONE}: they suspend no thread. A static initializer
 * can run inside a guest method that heap inspection or output flushing invokes while the event loop waits for that
 * call to return; a suspending watchpoint would stop the invoking thread there and stall the trace. JDWP queues a
 * thread's events in the order that thread raises them, and a store's event precedes the storing thread's next
 * breakpoint, method-exit, or exception event, so the event loop records the object before it captures that thread
 * again. A store made inside such an invocation is recorded when the loop next takes events, after the capture that
 * made the call. Until the loop has taken a store's event, as in that capture or in a capture of another thread that
 * raced the store, the field is captured as an ordinary static without the text, never with text on another object.
 * Event loops resume guest threads only for events that suspended them. The loop takes no events during an
 * invocation, so if the invoked code stores to the field more than JDI's overload threshold of 10,000 times before
 * the initializer's store, JDI holds events and the storing thread blocks until the trace deadline. JDI offers no
 * location filter for watchpoints, so such stores cannot be excluded at the source.
 *
 * <p>The recorded object is held by the job's watchpoint request, so its lifetime is the job's. A dedicated guest
 * discards it with the VM, and a persistent guest deletes it with the job's other event requests; a later job
 * prepares new classes and records its own objects. JDI drops events still queued for a request that is already
 * disabled or deleted. Matching compares JDWP object IDs, which the guest never reuses; the request keeps its mirror,
 * so the ID stays assigned to the initializer's object for the job even after the guest collects that object, and a
 * collected initializer object never matches a later value. Without field-modification watchpoints nothing is
 * recorded, and no static lambda text is installed: showing the initializer text on an unverified object is the
 * defect this class prevents. Method-reference initializers are not reconstructed, so they are never watched.
 */
final class StaticLambdaOrigins {

    /** Request property holding the watched field's {@link SourceAnalysis.StaticLambda}. */
    private static final Object INITIALIZER = new Object();

    /** Request property holding the object stored by the field's initializer. */
    private static final Object ORIGIN = new Object();

    /** Prevents utility construction. */
    private StaticLambdaOrigins() {} // StaticLambdaOrigins

    /**
     * Watches the static fields of a newly prepared submitted class whose lambda initializers source analysis
     * reconstructed, with requests that suspend no thread. Call before the class's static initializer can run, such as
     * while its class-prepare event holds the guest suspended.
     *
     * @param vm Guest VM.
     * @param type Newly prepared submitted class.
     * @param analysis The job's source analysis.
     * @return Enabled requests that the job owns, or an empty list when the type has no such fields or the VM cannot
     *     watch field modification.
     */
    static List<EventRequest> watch(VirtualMachine vm, ReferenceType type, SourceAnalysis analysis) {
        Map<String, SourceAnalysis.StaticLambda> initializers = analysis.staticLambdas(type.name());
        if (initializers.isEmpty() || !vm.canWatchFieldModification()) {
            return List.of();
        } // if
        List<EventRequest> requests = new ArrayList<>();
        initializers.forEach((name, initializer) -> {
            Field field = type.fieldByName(name);
            if (field != null) {
                ModificationWatchpointRequest request = vm.eventRequestManager()
                        .createModificationWatchpointRequest(field);
                request.putProperty(INITIALIZER, initializer);
                request.setSuspendPolicy(EventRequest.SUSPEND_NONE);
                request.enable();
                requests.add(request);
            } // if
        });
        return requests;
    } // watch

    /**
     * Records the initializer's object when a watched store is the field initializer's own store, then disables the
     * request. Other stores leave the request waiting. Events from requests that {@link #watch} did not create are
     * ignored. A store event can be queued before the request is disabled, but JDI drops events whose request is
     * disabled or deleted when it removes their set from the event queue, so no second event reaches this method.
     *
     * @param event Field-modification event.
     */
    static void record(ModificationWatchpointEvent event) {
        EventRequest request = event.request();
        if (!(request.getProperty(INITIALIZER) instanceof SourceAnalysis.StaticLambda initializer)) {
            return;
        } // if
        Location location = event.location();
        if (location.method().isStaticInitializer() && location.declaringType().equals(event.field().declaringType())
                && initializer.declares(location.lineNumber())) {
            request.putProperty(ORIGIN, event.valueToBe());
            request.disable();
        } // if
    } // record

    /**
     * Returns true when a static field currently holds the object its lambda initializer stored.
     *
     * @param field Watched static field.
     * @param value Field's current value.
     * @return True only when the job's request for the field recorded {@code value} as the initializer's object.
     */
    static boolean holdsInitializer(Field field, ObjectReference value) {
        for (ModificationWatchpointRequest request : field.virtualMachine().eventRequestManager()
                .modificationWatchpointRequests()) {
            if (request.field().equals(field)) {
                return value.equals(request.getProperty(ORIGIN));
            } // if
        } // for
        return false;
    } // holdsInitializer

} // StaticLambdaOrigins
