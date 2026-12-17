package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Flat names only. Kernel guards pin the configured directory while files are opened and published. */
final class SchematicFiles {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}\\.schem");
    private static final Pattern DEVICE = Pattern.compile("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]");
    private static final int LIST_LIMIT = 32;
    private static final int SCAN_LIMIT = 2048;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    record Health(String readReason, String writeReason) {}
    record Publication(boolean committed, String detail) {
        static Publication stopped() { return new Publication(false, null); }
    }

    static String platformReason() {
        return platformReason(Platform.getOSType(), Platform.isARM(), Platform.is64Bit());
    }

    static String platformReason(int os, boolean arm, boolean wide) {
        return switch (os) {
            case Platform.MAC -> arm && wide ? null : "worldedit_schematic_darwin_unverified";
            case Platform.WINDOWS, Platform.LINUX -> null;
            default -> "worldedit_schematic_platform_unsupported";
        };
    }

    static boolean darwinVerified() {
        return Platform.isMac() && platformReason() == null;
    }

    static Health probe(Path path) {
        String platform = platformReason();
        if (platform != null) return new Health(platform, platform);
        try {
            Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
            try (var root = Root.open(path)) {
                Health health;
                if (!Files.isReadable(root.path) || !Platform.isWindows() && !Files.isExecutable(root.path)) {
                    health = new Health("worldedit_schematic_root_inaccessible", "worldedit_schematic_root_inaccessible");
                } else if (root.readOnly() || !Files.isWritable(root.path)) {
                    health = new Health(null, "worldedit_schematic_root_not_writable");
                } else {
                    health = new Health(null, root.publicationSupported() ? null : "worldedit_schematic_publication_unsupported");
                }
                root.verify();
                return health;
            }
        } catch (DarwinSchematicIo.MountPolicyException e) {
            return new Health(e.reason(), e.reason());
        } catch (NoSuchFileException e) {
            return new Health("worldedit_schematic_root_missing", "worldedit_schematic_root_missing");
        } catch (IOException | RuntimeException | LinkageError e) {
            return new Health("worldedit_schematic_root_inaccessible", "worldedit_schematic_root_inaccessible");
        }
    }

    static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches() && !DEVICE.matcher(name.substring(0, name.length() - 6)).matches();
    }

    private static void validateName(String name) throws IOException {
        if (!validName(name)) throw new IOException("Invalid schematic name.");
    }

    static JsonObject list(Path directory) throws IOException {
        try (var root = Root.open(directory); var entries = Files.newDirectoryStream(root.path)) {
            var items = new ArrayList<JsonObject>();
            int seen = 0;
            boolean truncated = false;
            for (var entry : entries) {
                if (++seen > SCAN_LIMIT) { truncated = true; break; }
                String name = entry.getFileName().toString();
                if (!validName(name)) continue;
                try {
                    long size = root.listedSize(name);
                    var item = new JsonObject();
                    item.addProperty("name", name);
                    item.addProperty("bytes", size);
                    item.addProperty("format", "sponge_v3_candidate");
                    items.add(item);
                } catch (IOException ignored) {
                    // Report only entries that can be inspected without following a link.
                }
            }
            root.verify();
            items.sort(Comparator.comparing(item -> item.get("name").getAsString()));
            var list = new JsonArray();
            items.stream().limit(LIST_LIMIT).forEach(list::add);
            var result = new JsonObject();
            result.add("items", list);
            result.addProperty("truncated", truncated || items.size() > LIST_LIMIT);
            return result;
        }
    }

    static byte[] read(Path directory, String name) throws IOException {
        validateName(name);
        try (var root = Root.open(directory)) {
            return root.readChecked(name);
        }
    }

    static boolean save(Path directory, String name, byte[] bytes, BooleanSupplier allowed) throws IOException {
        return save(directory, name, bytes, allowed, () -> true).committed();
    }

    static Publication save(Path directory, String name, byte[] bytes, BooleanSupplier allowed,
                            BooleanSupplier commit) throws IOException {
        validateName(name);
        if (bytes.length == 0 || bytes.length > SpongeSchematic.MAX_COMPRESSED) throw new IOException("Schematic size limit.");
        try (var root = Root.open(directory)) {
            return root.publish(name, bytes, allowed, commit);
        }
    }

    private abstract static class Root implements AutoCloseable {
        final Path path;
        final Object identity;

        Root(Path path) throws IOException {
            this.path = path;
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || !path.equals(path.toRealPath())) {
                throw new IOException("The configured schematic directory cannot be verified.");
            }
            identity = attrs.fileKey();
        }

        static Root open(Path configured) throws IOException {
            var path = configured.toAbsolutePath();
            if (!path.normalize().equals(path)) throw new IOException("Unsafe schematic directory path.");
            if (Platform.isWindows()) return WindowsRoot.openPinned(path);
            if (Platform.isLinux()) return PosixRoot.openPinned(path);
            if (darwinVerified()) return new DarwinRoot(path);
            throw new IOException("This filesystem cannot pin the schematic directory.");
        }

        void verify() throws IOException {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || !path.equals(path.toRealPath())
                    || !Objects.equals(identity, attrs.fileKey())) throw new IOException("Schematic directory changed.");
        }

        BasicFileAttributes regular(String name) throws IOException {
            var attrs = Files.readAttributes(path.resolve(name), BasicFileAttributes.class, NOFOLLOW);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.size() > SpongeSchematic.MAX_COMPRESSED) {
                throw new IOException("Invalid schematic file.");
            }
            return attrs;
        }

        abstract byte[] read(String name, BasicFileAttributes expected) throws IOException;
        byte[] readChecked(String name) throws IOException {
            var before = regular(name);
            byte[] data = read(name, before);
            var after = regular(name);
            verify();
            if (data.length != before.size() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey())) throw new IOException("Schematic changed during read.");
            return data;
        }
        abstract Publication publish(String name, byte[] bytes, BooleanSupplier allowed,
                                     BooleanSupplier commit) throws IOException;
        long listedSize(String name) throws IOException { return regular(name).size(); }
        boolean readOnly() throws IOException { return Files.getFileStore(path).isReadOnly(); }
        boolean publicationSupported() throws IOException { return true; }
        @Override public abstract void close();
    }

    private static final class DarwinRoot extends Root {
        private final DarwinSchematicIo io;

        DarwinRoot(Path path) throws IOException {
            super(path);
            io = DarwinSchematicIo.openNative(path);
        }

        @Override void verify() throws IOException { io.verify(); }
        @Override long listedSize(String name) throws IOException { return io.fileSize(name); }
        @Override boolean readOnly() throws IOException { return io.verifiedVolume().readOnly(); }
        @Override byte[] readChecked(String name) throws IOException { return io.read(name); }
        @Override byte[] read(String name, BasicFileAttributes ignored) throws IOException { return io.read(name); }
        @Override Publication publish(String name, byte[] bytes, BooleanSupplier allowed, BooleanSupplier commit) throws IOException {
            return io.save(name, bytes, allowed, commit);
        }
        @Override public void close() { io.close(); }
    }

    private interface Windows extends StdCallLibrary {
        Windows KERNEL = Native.load("kernel32", Windows.class);
        Pointer CreateFileW(WString path, int access, int share, Pointer security, int creation, int flags, Pointer template);
        boolean GetFileInformationByHandle(Pointer handle, Pointer info);
        boolean GetVolumeInformationByHandleW(Pointer handle, Pointer volumeName, int volumeNameSize,
                                              Pointer serial, Pointer maxComponent, IntByReference flags,
                                              Pointer fileSystemName, int fileSystemNameSize);
        boolean CloseHandle(Pointer handle);
    }

    private static final class WindowsRoot extends Root {
        private final List<Pointer> directories;

        WindowsRoot(Path path, List<Pointer> directories) throws IOException { super(path); this.directories = directories; }

        @Override boolean publicationSupported() {
            try {
                var flags = new IntByReference();
                return Windows.KERNEL.GetVolumeInformationByHandleW(directories.getLast(), null, 0,
                        null, null, flags, null, 0)
                        && (flags.getValue() & 0x00400000) != 0; // FILE_SUPPORTS_HARD_LINKS
            } catch (LinkageError e) {
                return false;
            }
        }

        static WindowsRoot openPinned(Path path) throws IOException {
            var handles = new ArrayList<Pointer>();
            try {
                Path next = path.getRoot();
                handles.add(open(next, true));
                for (Path segment : path) {
                    next = next.resolve(segment);
                    handles.add(open(next, true));
                }
                return new WindowsRoot(path, handles);
            } catch (IOException | RuntimeException e) {
                handles.forEach(Windows.KERNEL::CloseHandle);
                throw e;
            }
        }

        private static Pointer open(Path path, boolean directory) throws IOException {
            String absolute = path.toString();
            String nativePath = absolute.startsWith("\\\\") ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
            // Deny deletion or renaming of a pinned path component. A pinned file also denies writers.
            Pointer handle = Windows.KERNEL.CreateFileW(new WString(nativePath), 0x80, directory ? 3 : 1,
                    null, 3, 0x02200000, null);
            if (handle == null || Pointer.nativeValue(handle) == (Native.POINTER_SIZE == 4 ? 0xFFFFFFFFL : -1L)) {
                throw new IOException("Could not pin schematic path.");
            }
            try (var info = new Memory(52)) {
                if (Windows.KERNEL.GetFileInformationByHandle(handle, info)) {
                    int attributes = info.getInt(0);
                    if ((attributes & 0x400) == 0 && ((attributes & 0x10) != 0) == directory
                            && (directory || info.getInt(40) == 1)) return handle;
                }
            }
            Windows.KERNEL.CloseHandle(handle);
            throw new IOException("Schematic links and reparse points are unsupported.");
        }

        @Override BasicFileAttributes regular(String name) throws IOException {
            Pointer pinned = open(path.resolve(name), false);
            try {
                return super.regular(name);
            } finally {
                Windows.KERNEL.CloseHandle(pinned);
            }
        }

        @Override byte[] read(String name, BasicFileAttributes expected) throws IOException {
            var file = path.resolve(name);
            Pointer pinned = open(file, false);
            try (InputStream input = Channels.newInputStream(Files.newByteChannel(file, StandardOpenOption.READ, NOFOLLOW))) {
                byte[] bytes = input.readNBytes(SpongeSchematic.MAX_COMPRESSED + 1);
                if (bytes.length > SpongeSchematic.MAX_COMPRESSED) throw new IOException("Schematic size limit.");
                return bytes;
            } finally {
                Windows.KERNEL.CloseHandle(pinned);
            }
        }

        @Override Publication publish(String name, byte[] bytes, BooleanSupplier allowed, BooleanSupplier commit) throws IOException {
            var temporary = Files.createTempFile(path, ".mcclaude-", ".tmp");
            boolean committed = false;
            try {
                Files.write(temporary, bytes, StandardOpenOption.WRITE, NOFOLLOW);
                Pointer pinned = open(temporary, false);
                try {
                    if (!allowed.getAsBoolean()) return Publication.stopped();
                    verify();
                    if (!commit.getAsBoolean()) return Publication.stopped();
                    Files.createLink(path.resolve(name), temporary);
                    committed = true;
                    return new Publication(true, null);
                } finally {
                    Windows.KERNEL.CloseHandle(pinned);
                }
            } finally {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanup) {
                    if (!committed) throw cleanup;
                    // Publication has succeeded even if the private-name cleanup failed.
                }
            }
        }

        @Override public void close() {
            for (var handle : directories.reversed()) Windows.KERNEL.CloseHandle(handle);
        }
    }

    private interface Posix extends Library {
        Posix LIBC = Native.load(Platform.C_LIBRARY_NAME, Posix.class);
        int open(String name, int flags, int mode);
        int openat(int dir, String name, int flags, int mode);
        int linkat(int oldDir, String oldName, int dir, String name, int flags);
        int unlinkat(int dir, String name, int flags);
        NativeLong read(int fd, byte[] data, NativeLong count);
        NativeLong write(int fd, byte[] data, NativeLong count);
        int close(int fd);
    }

    private static final class PosixRoot extends Root {
        @Override boolean publicationSupported() throws IOException {
            return switch (Files.getFileStore(path).type().toLowerCase(Locale.ROOT)) {
                case "vfat", "exfat", "msdos" -> false;
                default -> true;
            };
        }

        private static final int NO_LINK = 0x20000;
        private static final int DIRECTORY = 0x10000;
        private static final int NONBLOCK = 0x800;
        private static final int CLOEXEC = 0x80000;
        private static final int CREATE_EXCLUSIVE = 0xc0;
        private final int dir;

        PosixRoot(Path path, int dir) throws IOException {
            super(path);
            this.dir = dir;
            verify();
        }

        @Override void verify() throws IOException {
            super.verify();
            if (!Files.isSameFile(fdPath(dir), path)) {
                throw new IOException("Schematic directory descriptor changed.");
            }
        }

        private static Path fdPath(int fd) { return Path.of("/proc/self/fd", Integer.toString(fd)); }

        static PosixRoot openPinned(Path path) throws IOException {
            int fd = Posix.LIBC.open(path.getRoot().toString(), DIRECTORY | NO_LINK | CLOEXEC, 0);
            if (fd < 0) throw new IOException("Could not pin schematic root path.");
            try {
                for (Path part : path) {
                    int child = Posix.LIBC.openat(fd, part.toString(), DIRECTORY | NO_LINK | CLOEXEC, 0);
                    if (child < 0) throw new IOException("Could not pin schematic path component.");
                    Posix.LIBC.close(fd);
                    fd = child;
                }
                var result = new PosixRoot(path, fd);
                fd = -1;
                return result;
            } finally {
                if (fd >= 0) Posix.LIBC.close(fd);
            }
        }

        @Override BasicFileAttributes regular(String name) throws IOException {
            var attrs = super.regular(name);
            if (!Integer.valueOf(1).equals(Files.getAttribute(path.resolve(name), "unix:nlink", NOFOLLOW))) {
                throw new IOException("Schematic hard links are unsupported.");
            }
            return attrs;
        }

        @Override byte[] read(String name, BasicFileAttributes expected) throws IOException {
            int file = Posix.LIBC.openat(dir, name, NO_LINK | NONBLOCK | CLOEXEC, 0);
            if (file < 0) throw new IOException("Could not open schematic file.");
            try {
                Path descriptor = fdPath(file);
                var actual = Files.readAttributes(descriptor, BasicFileAttributes.class);
                if (!actual.isRegularFile() || !Objects.equals(expected.fileKey(), actual.fileKey())
                        || !Integer.valueOf(1).equals(Files.getAttribute(descriptor, "unix:nlink"))) {
                    throw new IOException("Schematic file descriptor changed.");
                }
                var bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (;;) {
                    int count = Posix.LIBC.read(file, buffer, new NativeLong(buffer.length)).intValue();
                    if (count < 0 || bytes.size() + count > SpongeSchematic.MAX_COMPRESSED) {
                        throw new IOException("Schematic read failed or exceeded its limit.");
                    }
                    if (count == 0) return bytes.toByteArray();
                    bytes.write(buffer, 0, count);
                }
            } finally {
                Posix.LIBC.close(file);
            }
        }

        @Override Publication publish(String name, byte[] bytes, BooleanSupplier allowed, BooleanSupplier commit) throws IOException {
            String temporary = ".mcclaude-" + UUID.randomUUID().toString().toLowerCase(Locale.ROOT) + ".tmp";
            int file = Posix.LIBC.openat(dir, temporary, 1 | CREATE_EXCLUSIVE | NO_LINK | CLOEXEC, 0600);
            if (file < 0) throw new IOException("Could not prepare schematic save.");
            try {
                if (Posix.LIBC.write(file, bytes, new NativeLong(bytes.length)).longValue() != bytes.length) {
                    throw new IOException("Could not write schematic data.");
                }
                if (!allowed.getAsBoolean()) return Publication.stopped();
                verify();
                if (!commit.getAsBoolean()) return Publication.stopped();
                int link = Posix.LIBC.linkat(-100, fdPath(file).toString(), dir, name, 0x400);
                if (link != 0) {
                    if (Native.getLastError() == 17) throw new FileAlreadyExistsException(name);
                    throw new IOException("Schematic could not be published atomically.");
                }
                try {
                    verify();
                    return new Publication(true, null);
                } catch (IOException | RuntimeException ex) {
                    return new Publication(true, "schematic_saved_in_pinned_root");
                }
            } finally {
                Posix.LIBC.close(file);
                Posix.LIBC.unlinkat(dir, temporary, 0);
            }
        }

        @Override public void close() { Posix.LIBC.close(dir); }
    }
}
