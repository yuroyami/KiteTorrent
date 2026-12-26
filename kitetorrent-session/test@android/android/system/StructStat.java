package android.system;

/** See {@link Os}. */
public final class StructStat {
    public final long st_ino;
    public final int st_mode;
    public final long st_size;
    public final long st_mtime;
    public final StructTimespec st_mtim;

    StructStat(long ino, int mode, long size, long mtimeNanos) {
        st_ino = ino;
        st_mode = mode;
        st_size = size;
        st_mtim = new StructTimespec(mtimeNanos);
        st_mtime = st_mtim.tv_sec;
    }
}
