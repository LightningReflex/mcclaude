package com.mcclaude.plugin.handlers;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/** Java's symbolic-link API does not expose the path stored in an NTFS junction. */
final class WindowsJunction {
    private static final int SHARE_ALL = 7;
    private static final int OPEN_EXISTING = 3;
    private static final int OPEN_REPARSE_POINT = 0x00200000;
    private static final int BACKUP_SEMANTICS = 0x02000000;
    private static final int GET_REPARSE_POINT = 0x000900A8;
    private static final int MOUNT_POINT_TAG = 0xA0000003;
    private static final int MAX_REPARSE_DATA = 16 * 1024;
    private static final int REPARSE_HEADER_LENGTH = 8;
    private static final int MOUNT_POINT_PATH_OFFSET = 16;
    private static final long INVALID_HANDLE = Native.POINTER_SIZE == 4 ? 0xFFFFFFFFL : -1L;
    private static final String NT_PREFIX = "\\??\\";

    private interface Kernel extends StdCallLibrary {
        Kernel INSTANCE = Native.load("kernel32", Kernel.class);

        Pointer CreateFileW(WString path, int access, int share, Pointer security, int creation, int flags, Pointer template);
        boolean DeviceIoControl(Pointer handle, int code, Pointer input, int inputSize, Pointer output, int outputSize,
                                IntByReference returned, Pointer overlapped);
        boolean CloseHandle(Pointer handle);
    }

    private WindowsJunction() {}

    static Path target(Path path) throws IOException {
        String absolute = path.toString();
        String nativePath = absolute.startsWith("\\\\") ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
        Kernel kernel = Kernel.INSTANCE;
        Pointer handle = kernel.CreateFileW(new WString(nativePath), 0, SHARE_ALL, null, OPEN_EXISTING,
                OPEN_REPARSE_POINT | BACKUP_SEMANTICS, null);
        if (handle == null || Pointer.nativeValue(handle) == INVALID_HANDLE) {
            throw new IOException("Cannot open the reparse point for " + path);
        }
        try (Memory buffer = new Memory(MAX_REPARSE_DATA)) {
            var returned = new IntByReference();
            if (!kernel.DeviceIoControl(handle, GET_REPARSE_POINT, null, 0, buffer, MAX_REPARSE_DATA, returned, null)) {
                throw new IOException("Cannot read the reparse point for " + path);
            }
            int size = returned.getValue();
            if (size < REPARSE_HEADER_LENGTH || size > MAX_REPARSE_DATA) {
                throw new IOException("Invalid reparse data for " + path);
            }
            int end = REPARSE_HEADER_LENGTH + Short.toUnsignedInt(buffer.getShort(4));
            if (end > size) {
                throw new IOException("Invalid reparse data for " + path);
            }
            if (buffer.getInt(0) != MOUNT_POINT_TAG) {
                return null;
            }
            if (end < MOUNT_POINT_PATH_OFFSET) {
                throw new IOException("Invalid junction data for " + path);
            }
            int offset = MOUNT_POINT_PATH_OFFSET + Short.toUnsignedInt(buffer.getShort(8));
            int length = Short.toUnsignedInt(buffer.getShort(10));
            if (length == 0 || (offset | length) % 2 != 0 || offset + length > end) {
                throw new IOException("Invalid junction target for " + path);
            }
            String stored = StandardCharsets.UTF_16LE.newDecoder()
                    .decode(ByteBuffer.wrap(buffer.getByteArray(offset, length))).toString();
            if (!stored.startsWith(NT_PREFIX)) {
                throw new IOException("Unsupported junction target for " + path);
            }
            String name = stored.substring(NT_PREFIX.length());
            try {
                Path target = Path.of(name.regionMatches(true, 0, "UNC\\", 0, 4) ? "\\\\" + name.substring(4) : name);
                if (!target.isAbsolute()) {
                    throw new IOException("Unsupported junction target for " + path);
                }
                // Junctions store native absolute paths. NTFS does not traverse "." or ".." in these targets.
                return target.equals(target.normalize()) ? target : null;
            } catch (InvalidPathException e) {
                throw new IOException("Invalid junction target for " + path, e);
            }
        } finally {
            kernel.CloseHandle(handle);
        }
    }
}
