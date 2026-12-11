package cs1302.tracer.internal.trace;

import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.request.StepRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks per-invocation frame call identities across snapshots for one traced job.
 *
 * <p>Each thread's active stack is tracked by bottom-up raw JDI frame depth. A frame receives a fresh monotonic
 * non-negative {@code callId} the first time it is emitted into a snapshot and keeps that identity until the frame
 * leaves the stack. One-shot {@link StepRequest#STEP_OUT} requests pop returned or unwound frames without intercepting
 * deeper callees, keeping recursive or helper-heavy execution fast.</p>
 */
final class FrameCallTracker {

    private final Map<Long, List<Integer>> threadCallIds = new HashMap<>();
    private final Map<Long, StepRequest> activeSteps = new HashMap<>();
    private long nextCallId;

    /** Creates a job-local tracker starting at zero. */
    FrameCallTracker() {
        this(0);
    }

    /**
     * Creates a tracker at a supplied starting identity, allowing boundary tests without exhausting the range.
     *
     * @param firstCallId First identity to allocate.
     * @throws IllegalArgumentException If the starting identity is negative.
     */
    FrameCallTracker(int firstCallId) {
        if (firstCallId < 0) {
            throw new IllegalArgumentException("Frame invocation identities must be nonnegative");
        } // if
        this.nextCallId = firstCallId;
    }

    /**
     * Resolves and records call identities for one captured thread's emitted frames, in bottom-up call order.
     *
     * @param threadId Captured thread's unique ID.
     * @param rawDepth Total raw JDI frame count on the thread at capture time.
     * @param emittedDepths Bottom-up raw frame indices ({@code 0} = bottommost) for each emitted frame, in bottom-up
     *     order.
     * @return Assigned call IDs aligned with {@code emittedDepths}.
     * @throws IllegalStateException If allocating a new identity would exceed {@link Integer#MAX_VALUE}.
     */
    int[] assign(long threadId, int rawDepth, List<Integer> emittedDepths) {
        List<Integer> ids = this.threadCallIds.computeIfAbsent(threadId, key -> new ArrayList<>());
        while (ids.size() > rawDepth) {
            ids.removeLast();
        } // while
        while (ids.size() < rawDepth) {
            ids.add(null);
        } // while
        int[] assigned = new int[emittedDepths.size()];
        for (int i = 0; i < emittedDepths.size(); i++) {
            int depthIndex = emittedDepths.get(i);
            Integer existing = ids.get(depthIndex);
            if (existing == null) {
                if (this.nextCallId > Integer.MAX_VALUE) {
                    throw new IllegalStateException("Frame invocation identity range exhausted (0..2147483647)");
                } // if
                existing = (int) this.nextCallId++;
                ids.set(depthIndex, existing);
            } // if
            assigned[i] = existing;
        } // for
        return assigned;
    } // assign

    /**
     * Arms a one-shot {@link StepRequest#STEP_OUT} request on the thread if it currently holds at least one tracked
     * call identity, replacing any prior step request on that thread.
     *
     * @param thread Suspended guest thread.
     */
    void arm(ThreadReference thread) {
        long threadId = thread.uniqueID();
        List<Integer> ids = this.threadCallIds.get(threadId);
        if (ids == null || !hasAssignedId(ids)) {
            return;
        } // if
        disarm(threadId);
        try {
            StepRequest request = thread.virtualMachine().eventRequestManager()
                    .createStepRequest(thread, StepRequest.STEP_MIN, StepRequest.STEP_OUT);
            request.addCountFilter(1);
            request.enable();
            this.activeSteps.put(threadId, request);
        } catch (Exception ignored) {
            // A terminating or disconnected thread needs no step-out watch.
        } // try
    } // arm

    /**
     * Handles a completed step-out event, popping any frames above the thread's current depth and re-arming if tracked
     * frames remain on the stack.
     *
     * @param event Completed step event.
     */
    void onStep(StepEvent event) {
        ThreadReference thread = event.thread();
        long threadId = thread.uniqueID();
        StepRequest tracked = this.activeSteps.get(threadId);
        if (tracked == null || !tracked.equals(event.request())) {
            return;
        } // if
        disarm(threadId);
        int depth;
        try {
            depth = thread.frameCount();
        } catch (Exception ignored) {
            return;
        } // try
        List<Integer> ids = this.threadCallIds.get(threadId);
        while (ids.size() > depth) {
            ids.removeLast();
        } // while
        if (hasAssignedId(ids)) {
            arm(thread);
        } // if
    } // onStep

    /**
     * Removes any pending step-out request for the given thread.
     *
     * @param threadId Thread unique ID.
     */
    void disarm(long threadId) {
        StepRequest request = this.activeSteps.remove(threadId);
        if (request != null) {
            deleteQuietly(request);
        } // if
    } // disarm

    /**
     * Drops all tracking state and any pending step-out request for a terminating thread.
     *
     * @param threadId Thread unique ID.
     */
    void forget(long threadId) {
        disarm(threadId);
        this.threadCallIds.remove(threadId);
    } // forget

    /**
     * Deletes every pending step-out request and clears all job tracking state.
     */
    void clear() {
        for (StepRequest request : this.activeSteps.values()) {
            deleteQuietly(request);
        } // for
        this.activeSteps.clear();
        this.threadCallIds.clear();
    } // clear

    /**
     * Returns true when at least one slot in the thread's bottom-up list holds an assigned call identity.
     *
     * @param ids Bottom-up call-ID list.
     * @return True when any call identity is present.
     */
    private static boolean hasAssignedId(List<Integer> ids) {
        for (Integer id : ids) {
            if (id != null) {
                return true;
            } // if
        } // for
        return false;
    } // hasAssignedId

    /**
     * Deletes a step request, ignoring disconnected or already-removed VM errors.
     *
     * @param request Step request to delete.
     */
    private static void deleteQuietly(StepRequest request) {
        try {
            request.virtualMachine().eventRequestManager().deleteEventRequest(request);
        } catch (Exception ignored) {
            // A disconnected guest or deleted request needs no further cleanup.
        } // try
    } // deleteQuietly

} // FrameCallTracker
