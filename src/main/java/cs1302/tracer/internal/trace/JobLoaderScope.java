package cs1302.tracer.internal.trace;

import com.sun.jdi.ClassLoaderReference;
import com.sun.jdi.ReferenceType;
import java.util.Objects;

/**
 * Class-loader scope of one dedicated-guest job. Guest code can define a submitted class again in its own class
 * loader, and JDI class-prepare requests match by name only, so the dedicated event loops use this scope to keep such
 * copies out of capture. The first submitted class prepared in the job pins the job's loader; the launcher prepares the
 * main class before any guest code runs. Persistent guests apply the same rule per job in
 * {@code PersistentGuestSession}.
 *
 * <p>An instance belongs to one event loop and is not thread-safe.
 */
final class JobLoaderScope {

    private boolean pinned;

    private ClassLoaderReference loader;

    /**
     * Admits a prepared submitted type when it belongs to the job, pinning the job's loader on the first call. Callers
     * pass only types whose binary names were compiled for the job.
     *
     * @param type Prepared submitted type.
     * @return Whether the type was defined by the job's loader.
     */
    boolean admit(ReferenceType type) {
        ClassLoaderReference candidate = type.classLoader();
        if (!pinned) {
            pinned = true;
            loader = candidate;
        } // if
        return Objects.equals(loader, candidate);
    } // admit

    /**
     * Reports whether an event from code defined by the given loader belongs to the job. Before any submitted class is
     * prepared, and for the bootstrap loader that defines JDK classes, every event belongs to the job.
     *
     * @param candidate Defining loader of the event's code, or {@code null} for the bootstrap loader.
     * @return Whether the event belongs to the job.
     */
    boolean owns(ClassLoaderReference candidate) {
        return !pinned || candidate == null || Objects.equals(loader, candidate);
    } // owns

} // JobLoaderScope
