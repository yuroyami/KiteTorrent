package android.system;

import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

/**
 * The host has no Android. `android.jar` has only stubs that throw, so these few calls are made with what
 * the host has. What a phone does with them needs a phone.
 */
public final class Os {
    private Os() {}

    public static StructStat lstat(String path) throws ErrnoException {
        return stat(path, LinkOption.NOFOLLOW_LINKS);
    }

    public static StructStat stat(String path) throws ErrnoException {
        return stat(path, new LinkOption[0]);
    }

    private static StructStat stat(String path, LinkOption... options) throws ErrnoException {
        Path file = Paths.get(path);
        try {
            return new StructStat(
                ((Number) Files.getAttribute(file, "unix:ino", options)).longValue(),
                ((Number) Files.getAttribute(file, "unix:mode", options)).intValue(),
                ((Number) Files.getAttribute(file, "unix:size", options)).longValue(),
                Files.getLastModifiedTime(file, options).to(TimeUnit.NANOSECONDS));
        } catch (IOException e) {
            throw new ErrnoException("stat", 2, e);
        }
    }

    public static void rename(String from, String to) throws ErrnoException {
        try {
            Files.move(Paths.get(from), Paths.get(to), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ErrnoException("rename", 2, e);
        }
    }

    public static StructStat fstat(FileDescriptor file) throws ErrnoException {
        return stat(ParcelFileDescriptor.pathOf(file));
    }

    public static int pread(FileDescriptor file, byte[] into, int intoOffset, int length, long offset) throws ErrnoException {
        try {
            return Math.max(new FileInputStream(file).getChannel().read(ByteBuffer.wrap(into, intoOffset, length), offset), 0);
        } catch (IOException e) {
            throw new ErrnoException("pread", 5, e);
        }
    }

    /** At most 1000 bytes, because a caller has to be ready for that. */
    public static int pwrite(FileDescriptor file, byte[] from, int fromOffset, int length, long offset) throws ErrnoException {
        try {
            return new FileOutputStream(file).getChannel().write(ByteBuffer.wrap(from, fromOffset, Math.min(length, 1000)), offset);
        } catch (IOException e) {
            throw new ErrnoException("pwrite", 5, e);
        }
    }

    public static void ftruncate(FileDescriptor file, long size) throws ErrnoException {
        try {
            new FileOutputStream(file).getChannel().truncate(size);
        } catch (IOException e) {
            throw new ErrnoException("ftruncate", 5, e);
        }
    }

    public static void fsync(FileDescriptor file) throws ErrnoException {
        try {
            file.sync();
        } catch (IOException e) {
            throw new ErrnoException("fsync", 5, e);
        }
    }

    /** Says that the filesystem cannot do it, which there are. */
    public static void posix_fallocate(FileDescriptor file, long offset, long length) throws ErrnoException {
        throw new ErrnoException("posix_fallocate", 95);
    }
}
