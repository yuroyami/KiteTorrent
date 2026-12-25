package android.system;

/** See {@link Os}. */
public final class ErrnoException extends Exception {
    public final int errno;

    public ErrnoException(String call, int errno) {
        this(call, errno, null);
    }

    public ErrnoException(String call, int errno, Throwable cause) {
        super(call + " failed: " + errno, cause);
        this.errno = errno;
    }
}
