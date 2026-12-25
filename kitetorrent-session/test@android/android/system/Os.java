package android.system;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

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
                ((Number) Files.getAttribute(file, "unix:size", options)).longValue());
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

    /** Says that the filesystem cannot do it, which there are. */
    public static void posix_fallocate(FileDescriptor file, long offset, long length) throws ErrnoException {
        throw new ErrnoException("posix_fallocate", 95);
    }
}
