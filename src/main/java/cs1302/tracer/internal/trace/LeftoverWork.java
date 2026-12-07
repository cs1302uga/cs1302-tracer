package cs1302.tracer.internal.trace;

/**
 * What a completed job left on a reusable guest that could still run code during a later job, as
 * {@link LeftoverWorkProbe} read it while the guest was suspended at the job's completed sentinel.
 */
enum LeftoverWork {

    /** Nothing was found. */
    NONE,
    /** A live platform or virtual thread that was not alive when the guest first parked. */
    LIVE_THREAD,
    /** An object registered for finalization whose {@code finalize()} has not started. */
    UNFINALIZED,
    /** A {@code finalize()} call in progress. */
    FINALIZING,
    /** The guest could not be read, or its JDK lacks the structure the probe reads. Treated as leftover work. */
    UNKNOWN

} // LeftoverWork
