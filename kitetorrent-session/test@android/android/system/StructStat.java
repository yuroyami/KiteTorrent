package android.system;

/** See {@link Os}. */
public final class StructStat {
    public final long st_ino;
    public final int st_mode;
    public final long st_size;
    public final long st_mtime;

    StructStat(long ino, int mode, long size, long mtime) {
        st_ino = ino;
        st_mode = mode;
        st_size = size;
        st_mtime = mtime;
    }
}
