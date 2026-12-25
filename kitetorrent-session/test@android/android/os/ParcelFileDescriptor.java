package android.os;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/** See {@link android.system.Os}. */
public class ParcelFileDescriptor implements Closeable {
    private static final Map<FileDescriptor, String> PATHS = Collections.synchronizedMap(new IdentityHashMap<>());

    private final RandomAccessFile file;
    private final FileDescriptor descriptor;

    private ParcelFileDescriptor(File path) throws IOException {
        file = new RandomAccessFile(path, "rw");
        descriptor = file.getFD();
        PATHS.put(descriptor, path.getPath());
    }

    public static ParcelFileDescriptor openForTest(File path) throws IOException {
        return new ParcelFileDescriptor(path);
    }

    public static String pathOf(FileDescriptor descriptor) {
        return PATHS.get(descriptor);
    }

    public static int open() {
        return PATHS.size();
    }

    public FileDescriptor getFileDescriptor() {
        return descriptor;
    }

    @Override
    public void close() throws IOException {
        PATHS.remove(descriptor);
        file.close();
    }
}
