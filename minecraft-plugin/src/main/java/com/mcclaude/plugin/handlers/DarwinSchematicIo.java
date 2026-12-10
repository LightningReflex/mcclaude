package com.mcclaude.plugin.handlers;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Darwin native contract. The production route stays quarantined until the APFS fixture is verified. */
final class DarwinSchematicIo implements AutoCloseable {
    private static final int NOFOLLOW = 0x100, DIRECTORY = 0x100000, CLOEXEC = 0x1000000, NONBLOCK = 4;
    private static final int DIR_FLAGS = DIRECTORY | NOFOLLOW | CLOEXEC;
    private static final int REGULAR = 1, DIR = 2, REMOVE_DIR = 0x80;
    private static final int COMMON = 0x80000000 | 0x2 | 0x8 | 0x8000 | 0x20000 | 0x02000000;
    private static final int FILE_ATTRS = 0x3; // ATTR_FILE_LINKCOUNT | ATTR_FILE_TOTALSIZE
    private static final String PAYLOAD = "payload.tmp";
    private static final int PC_EXTENDED_SECURITY = 13; // _PC_EXTENDED_SECURITY_NP
    private static final int FILESEC_ACL = 5;
    // Darwin's public 64-bit struct statfs layout (sys/mount.h).
    private static final int STATFS_FSID = 48, STATFS_FLAGS = 64, STATFS_TYPE = 72;
    private static final int MNT_LOCAL = 0x00001000, MNT_IGNORE_OWNERSHIP = 0x00200000;

    interface NativeApi extends Library {
        int open(String path, int flags);
        int openat(int dir, String path, int flags);
        // fcntl.h declares a variadic mode. Apple arm64 passes that argument
        // differently from a fixed fourth parameter.
        int openat(int dir, String path, int flags, Object... mode);
        int mkdirat(int dir, String path, int mode);
        int unlinkat(int dir, String path, int flags);
        int close(int fd);
        int geteuid();
        int fsync(int fd);
        int fstatfs(int fd, Pointer stat);
        NativeLong fpathconf(int fd, int name);
        Pointer filesec_init();
        void filesec_free(Pointer security);
        int fstatx_np(int fd, Pointer stat, Pointer security);
        int filesec_query_property(Pointer security, int property, IntByReference present);
        int fgetattrlist(int fd, Pointer list, Pointer buffer, NativeLong size, NativeLong options);
        int getattrlistat(int fd, String path, Pointer list, Pointer buffer, NativeLong size, NativeLong options);
        int fclonefileat(int source, int targetDir, String target, int flags);
        NativeLong read(int fd, byte[] bytes, NativeLong size);
        NativeLong write(int fd, byte[] bytes, NativeLong size);
    }

    record Mount(int fsid0, int fsid1, int flags, String type) {
        boolean sameVolume(Mount other) { return fsid0 == other.fsid0 && fsid1 == other.fsid1; }
        boolean enforcesOwnership() { return (flags & MNT_IGNORE_OWNERSHIP) == 0; }
    }

    static final class MountPolicyException extends IOException {
        private final String reason;

        MountPolicyException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        String reason() { return reason; }
    }

    record Identity(int device, int kind, int uid, int mode, long inode, int links, long size) {
        boolean sameObject(Identity other) {
            return device == other.device && inode == other.inode && kind == other.kind;
        }

        void requireFile() throws IOException {
            if (kind != REGULAR || inode == 0 || links != 1 || size < 0 || size > SpongeSchematic.MAX_COMPRESSED) {
                throw new IOException("Darwin schematic is not an eligible regular file.");
            }
        }

        void requirePrivate(int owner, int expectedMode, int expectedKind) throws IOException {
            if (kind != expectedKind || uid != owner || (mode & 0777) != expectedMode || inode == 0) {
                throw new IOException("Darwin staging permissions or identity could not be verified.");
            }
        }
    }

    private final NativeApi api;
    private final Path path;
    private final int dir;
    private final Identity root;
    private final Mount rootMount;

    private DarwinSchematicIo(NativeApi api, Path path, int dir) throws IOException {
        this.api = api;
        this.path = path;
        this.dir = dir;
        this.root = descriptor(dir, false);
        if (root.kind != DIR || root.inode == 0) throw new IOException("Invalid Darwin directory descriptor.");
        this.rootMount = mount(dir);
        verify();
    }

    static DarwinSchematicIo openNative(Path path) throws IOException {
        if (!Platform.isMac() || !Platform.is64Bit()) throw new IOException("Darwin native fixture requires 64-bit macOS.");
        try {
            com.sun.jna.FunctionMapper symbols = (library, method) -> {
                String name = method.getName();
                return Platform.isIntel() && (name.equals("fstatx_np") || name.equals("fstatfs"))
                        ? name + "$INODE64" : name;
            };
            return open(path, Native.load(Platform.C_LIBRARY_NAME, NativeApi.class,
                    Map.of(Library.OPTION_FUNCTION_MAPPER, symbols)));
        } catch (LinkageError ex) {
            throw new IOException("Darwin schematic primitives are unavailable.", ex);
        }
    }

    static DarwinSchematicIo open(Path path, NativeApi api) throws IOException {
        Path absolute = path.toAbsolutePath();
        if (!absolute.normalize().equals(absolute)) throw new IOException("Invalid Darwin directory path.");
        int fd = api.open(absolute.getRoot().toString(), DIR_FLAGS);
        if (fd < 0) throw new IOException("Could not open Darwin directory root.");
        try {
            for (Path component : absolute) {
                int next = api.openat(fd, component.toString(), DIR_FLAGS);
                if (next < 0) throw new IOException("Could not pin a Darwin directory component.");
                api.close(fd);
                fd = next;
            }
            var result = new DarwinSchematicIo(api, absolute, fd);
            fd = -1;
            return result;
        } catch (LinkageError ex) {
            throw new IOException("Darwin schematic primitives are unavailable.", ex);
        } finally {
            if (fd >= 0) api.close(fd);
        }
    }

    private Mount mount(int fd) throws MountPolicyException {
        // Space for struct statfs (2168 bytes on Darwin LP64). No pathname query
        // is used: the flags and FSID apply to the mount of the opened descriptor.
        try (var stat = new Memory(4096)) {
            stat.clear();
            if (api.fstatfs(fd, stat) != 0) throw ownershipUnverified();
            int fsid0 = stat.getInt(STATFS_FSID);
            int fsid1 = stat.getInt(STATFS_FSID + 4);
            int flags = stat.getInt(STATFS_FLAGS);
            byte[] name = stat.getByteArray(STATFS_TYPE, 16);
            int end = 0;
            while (end < name.length && name[end] != 0) {
                if (name[end] < 32 || name[end] > 126) throw ownershipUnverified();
                end++;
            }
            if (stat.getInt(0) == 0 || fsid0 == 0 && fsid1 == 0 || end == 0 || end == name.length) {
                throw ownershipUnverified();
            }
            var mount = new Mount(fsid0, fsid1, flags, new String(name, 0, end, java.nio.charset.StandardCharsets.US_ASCII));
            if (!mount.enforcesOwnership()) {
                throw new MountPolicyException("worldedit_schematic_darwin_ownership_ignored",
                        "The Darwin volume is mounted with ownership checks disabled.");
            }
            if ((flags & MNT_LOCAL) == 0 || !mount.type.equals("apfs")) {
                throw new MountPolicyException("worldedit_schematic_darwin_volume_unsupported",
                        "Darwin schematic I/O requires a local APFS volume.");
            }
            return mount;
        } catch (LinkageError | RuntimeException ex) {
            throw ownershipUnverified();
        }
    }

    private static MountPolicyException ownershipUnverified() {
        return new MountPolicyException("worldedit_schematic_darwin_ownership_unverified",
                "Could not verify ownership enforcement on the pinned Darwin volume.");
    }

    private Mount verifyVolume(int fd) throws MountPolicyException {
        var actual = mount(fd);
        if (!rootMount.sameVolume(actual)) throw ownershipUnverified();
        return actual;
    }

    Mount verifiedVolume() throws MountPolicyException { return verifyVolume(dir); }

    private Identity descriptor(int fd, boolean file) throws IOException { return attributes(fd, null, file); }
    private Identity lookup(int fd, String name, boolean file) throws IOException { return attributes(fd, name, file); }

    private Identity attributes(int fd, String name, boolean file) throws IOException {
        try (var request = new Memory(24); var reply = new Memory(60)) {
            request.clear();
            reply.clear();
            request.setShort(0, (short) 5); // ATTR_BIT_MAP_COUNT
            request.setInt(4, COMMON);
            request.setInt(16, file ? FILE_ATTRS : 0);
            int rc = name == null
                    ? api.fgetattrlist(fd, request, reply, new NativeLong(reply.size()), new NativeLong(0))
                    : api.getattrlistat(fd, name, request, reply, new NativeLong(reply.size()), new NativeLong(1));
            if (rc != 0 || reply.getInt(0) != (file ? 60 : 48) || reply.getInt(4) != COMMON
                    || reply.getInt(16) != (file ? FILE_ATTRS : 0)) {
                throw new IOException("Darwin did not return the required file attributes.");
            }
            // getattrlist packs fields in attribute order at 4-byte alignment.
            return new Identity(reply.getInt(24), reply.getInt(28), reply.getInt(32), reply.getInt(36), reply.getLong(40),
                    file ? reply.getInt(48) : 0, file ? reply.getLong(52) : 0);
        } catch (LinkageError ex) {
            throw new IOException("Darwin attribute calls are unavailable.", ex);
        }
    }

    /**
     * Query a fresh filesec from the pinned descriptor. A successful property
     * query with no ACL is different from an ACL retrieval failure.
     * Reject every present ACL, including an explicit empty one.
     */
    private void verifyPrivateAcl(int fd) throws IOException {
        try {
            if (api.fpathconf(fd, PC_EXTENDED_SECURITY).longValue() != 1) {
                throw new IOException("Darwin staging ACL support could not be established.");
            }
            Pointer security = api.filesec_init();
            if (security == null) throw new IOException("Could not allocate Darwin staging security metadata.");
            // Space for Darwin's 64-bit struct stat; none of its fields are interpreted here.
            try (var stat = new Memory(512)) {
                var present = new IntByReference(-1);
                if (api.fstatx_np(fd, stat, security) != 0
                        || api.filesec_query_property(security, FILESEC_ACL, present) != 0
                        || present.getValue() != 0) {
                    throw new IOException("Darwin staging has an extended ACL or its absence could not be verified.");
                }
            } finally {
                api.filesec_free(security);
            }
        } catch (LinkageError ex) {
            throw new IOException("Darwin descriptor ACL primitives are unavailable.", ex);
        }
    }

    private Identity verifyPrivateDescriptor(int fd, Identity expected, int mode, int kind) throws IOException {
        verifyVolume(fd);
        boolean file = kind == REGULAR;
        var current = descriptor(fd, file);
        if (!expected.sameObject(current) || current.device != root.device) {
            throw new IOException("Darwin staging descriptor no longer identifies the expected object on the root volume.");
        }
        current.requirePrivate(api.geteuid(), mode, kind);
        if (file) current.requireFile();
        verifyPrivateAcl(fd);
        return current;
    }

    void verify() throws IOException {
        verifiedVolume();
        if (!path.equals(path.toRealPath()) || !root.sameObject(lookup(dir, path.toString(), false))) {
            throw new IOException("Configured Darwin directory was moved or replaced.");
        }
    }

    void verifyFileMetadata(String name) throws IOException {
        if (!SchematicFiles.validName(name)) throw new IOException("Invalid schematic name.");
        verify();
        lookup(dir, name, true).requireFile();
    }

    byte[] read(String name) throws IOException {
        if (!SchematicFiles.validName(name)) throw new IOException("Invalid schematic name.");
        verify();
        var expected = lookup(dir, name, true);
        expected.requireFile();
        int file = api.openat(dir, name, NOFOLLOW | NONBLOCK | CLOEXEC);
        if (file < 0) throw new IOException("Could not open Darwin schematic.");
        try {
            verifyVolume(file);
            var opened = descriptor(file, true);
            opened.requireFile();
            if (!expected.equals(opened)) throw new IOException("Darwin schematic changed before open.");
            var bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (;;) {
                int count = api.read(file, buffer, new NativeLong(buffer.length)).intValue();
                if (count < 0 || bytes.size() + count > opened.size()) throw new IOException("Darwin schematic read failed or grew.");
                if (count == 0) break;
                bytes.write(buffer, 0, count);
            }
            verify();
            if (bytes.size() != opened.size() || !opened.equals(descriptor(file, true)) || !opened.equals(lookup(dir, name, true))) {
                throw new IOException("Darwin schematic changed during read.");
            }
            return bytes.toByteArray();
        } finally {
            api.close(file);
        }
    }

    SchematicFiles.Publication save(String name, byte[] bytes, BooleanSupplier allowed, BooleanSupplier commit) throws IOException {
        if (!SchematicFiles.validName(name) || bytes.length == 0 || bytes.length > SpongeSchematic.MAX_COMPRESSED) {
            throw new IOException("Invalid Darwin schematic save.");
        }
        verify();
        // Check BSD permissions and ACL absence on the newly created, pinned staging objects.
        String staging = ".mcclaude-stage-" + UUID.randomUUID();
        if (api.mkdirat(dir, staging, 0700) != 0) throw new IOException("Could not create private Darwin staging.");
        Identity stageIdentity = null;
        Identity fileIdentity = null;
        int stage = -1, file = -1;
        SchematicFiles.Publication published = null;
        try {
            Identity expected = lookup(dir, staging, false);
            expected.requirePrivate(api.geteuid(), 0700, DIR);
            stage = api.openat(dir, staging, DIR_FLAGS);
            if (stage < 0) throw new IOException("Could not pin Darwin staging.");
            var opened = descriptor(stage, false);
            if (!expected.equals(opened)) throw new IOException("Darwin staging identity changed.");
            stageIdentity = opened;
            verifyPrivateDescriptor(stage, stageIdentity, 0700, DIR);
            file = api.openat(stage, PAYLOAD, 2 | 0xa00 | NOFOLLOW | CLOEXEC, 0600);
            if (file < 0) throw new IOException("Could not create exclusive Darwin staged file.");
            var stagedFile = descriptor(file, true);
            stagedFile.requireFile();
            stagedFile.requirePrivate(api.geteuid(), 0600, REGULAR);
            fileIdentity = stagedFile;
            verifyPrivateDescriptor(file, fileIdentity, 0600, REGULAR);
            verifiedVolume();
            if (api.write(file, bytes, new NativeLong(bytes.length)).longValue() != bytes.length || api.fsync(file) != 0) {
                throw new IOException("Could not finish staging Darwin schematic.");
            }
            if (!allowed.getAsBoolean()) return SchematicFiles.Publication.stopped();
            verify();
            verifyPrivateDescriptor(stage, stageIdentity, 0700, DIR);
            var complete = verifyPrivateDescriptor(file, fileIdentity, 0600, REGULAR);
            if (complete.size != bytes.length) throw new IOException("Darwin staged payload changed.");
            if (!commit.getAsBoolean()) return SchematicFiles.Publication.stopped();
            // The commit callback may have waited for the server thread.
            verify();
            verifyPrivateDescriptor(stage, stageIdentity, 0700, DIR);
            var ready = verifyPrivateDescriptor(file, fileIdentity, 0600, REGULAR);
            if (ready.size != bytes.length) throw new IOException("Darwin staged payload changed at commit.");
            // Apple specifies an exclusive destination. The source is the opened descriptor itself.
            if (api.fclonefileat(file, dir, name, 0) != 0) {
                if (Native.getLastError() == 17) throw new FileAlreadyExistsException(name);
                throw new IOException("Darwin filesystem refused a descriptor-backed clone.");
            }
            published = new SchematicFiles.Publication(true, null);
            try {
                if (!java.util.Arrays.equals(bytes, read(name))) throw new IOException("Darwin destination changed after clone.");
            } catch (IOException | RuntimeException e) {
                published = new SchematicFiles.Publication(true, "schematic_saved_in_pinned_root");
            }
        } catch (LinkageError e) {
            throw new IOException("Darwin clone primitives are unavailable.", e);
        } finally {
            if (file >= 0) api.close(file);
            if (stage >= 0) {
                if (fileIdentity != null) removeOwned(stage, PAYLOAD, fileIdentity, true);
                api.close(stage);
            }
            if (stageIdentity != null) removeOwned(dir, staging, stageIdentity, false);
        }
        return published;
    }

    private void removeOwned(int parent, String entry, Identity expected, boolean file) {
        try {
            if (expected.sameObject(lookup(parent, entry, file))) api.unlinkat(parent, entry, file ? 0 : REMOVE_DIR);
        } catch (IOException | RuntimeException | LinkageError ignored) {
            // Leave an unverified name alone. It is never exposed by the schematic listing.
        }
    }

    @Override public void close() { api.close(dir); }
}
