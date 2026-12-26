package android.system;

/** See {@link Os}. */
public final class StructTimespec {
    public final long tv_sec;
    public final long tv_nsec;

    StructTimespec(long nanos) {
        tv_sec = Math.floorDiv(nanos, 1_000_000_000L);
        tv_nsec = Math.floorMod(nanos, 1_000_000_000L);
    }
}
