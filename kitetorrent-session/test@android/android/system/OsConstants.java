package android.system;

/** See {@link Os}. */
public final class OsConstants {
    private OsConstants() {}

    public static final int ENOSPC = Integer.parseInt("28");

    public static boolean S_ISLNK(int mode) {
        return (mode & 0170000) == 0120000;
    }

    public static boolean S_ISREG(int mode) {
        return (mode & 0170000) == 0100000;
    }
}
