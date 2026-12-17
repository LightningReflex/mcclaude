package com.mcclaude.plugin.worldedit;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DarwinSchematicTest {
    @TempDir Path temp;
    private static final byte[] PAYLOAD = {4, 8, 15, 16, 23, 42};

    @Test void onlyNative64BitArmDarwinIsEnabled() {
        assertNull(SchematicFiles.platformReason(Platform.MAC, true, true));
        assertEquals("worldedit_schematic_darwin_unverified", SchematicFiles.platformReason(Platform.MAC, false, true));
        assertEquals("worldedit_schematic_darwin_unverified", SchematicFiles.platformReason(Platform.MAC, true, false));
        assertEquals("worldedit_schematic_platform_unsupported", SchematicFiles.platformReason(Platform.FREEBSD, true, true));
        assertNull(SchematicFiles.platformReason(Platform.WINDOWS, false, true));
        assertNull(SchematicFiles.platformReason(Platform.LINUX, true, true));
    }

    @Test void contractRejectsOpenedIdentityAndLinkFailuresBeforeReading() throws IOException {
        var fixture = new Fixture();
        try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
            fixture.substitute = true;
            assertThrows(IOException.class, () -> root.read("sample.schem"));
            fixture.substitute = false;
            fixture.links = 2;
            assertThrows(IOException.class, () -> root.read("sample.schem"));
            assertEquals(0, fixture.reads);
            fixture.links = 1;
            assertArrayEquals(PAYLOAD, root.read("sample.schem"));
        }
    }

    @Test void contractTestsCancellationCollisionUnavailableCloneAndCleanup() throws IOException {
        var fixture = new Fixture();
        try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
            assertFalse(root.save("sample.schem", PAYLOAD, () -> true, () -> false).committed());
            assertEquals(0, fixture.clones);
            assertEquals(2, fixture.removed.size());
            fixture.collision = true;
            assertThrows(FileAlreadyExistsException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            fixture.collision = false;
            fixture.cloneUnavailable = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            assertEquals(6, fixture.removed.size());
        }
    }

    @Test void contractChecksRootBeforeCommitAndReportsKnownCloneAfterRootMoves() throws IOException {
        var fixture = new Fixture();
        try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> {
                fixture.moved = true;
                return true;
            }, () -> fail("Must not admit a clone after root verification failed")));
            assertEquals(0, fixture.clones);
            fixture.moved = false;
            fixture.moveOnClone = true;
            var result = root.save("sample.schem", PAYLOAD, () -> true, () -> true);
            assertTrue(result.committed());
            assertEquals("schematic_saved_in_pinned_root", result.detail());
        }
    }

    @Test void descriptorAclFailuresAndGrantsStopBeforeWriting() throws IOException {
        var fixture = new Fixture();
        try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
            fixture.aclAtFd = 3;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            assertEquals(0, fixture.filesOpened);
            assertEquals(1, fixture.removed.size());
            fixture.aclAtFd = 4;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            assertEquals(3, fixture.removed.size());
            fixture.aclAtFd = 0;
            fixture.filesecUnavailable = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            fixture.filesecUnavailable = false;
            fixture.statFailure = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            fixture.statFailure = false;
            fixture.aclQueryFailure = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            fixture.aclQueryFailure = false;
            fixture.unresolvedAclPresence = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            fixture.unresolvedAclPresence = false;
            fixture.noAclSupport = true;
            assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            assertEquals(0, fixture.writes);
            assertEquals(0, fixture.clones);
            assertEquals(fixture.allocatedSecurity, fixture.freedSecurity);
        }
    }

    @Test void changedStageOrFileAclStopsAtFinalCheck() throws IOException {
        for (int fd : new int[]{3, 4}) {
            var fixture = new Fixture();
            try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
                assertThrows(IOException.class, () -> root.save("sample.schem", PAYLOAD, () -> {
                    fixture.aclAtFd = fd;
                    return true;
                }, () -> fail("ACL change must stop publication before admission")));
                assertEquals(1, fixture.writes);
                assertEquals(0, fixture.clones);
                assertEquals(2, fixture.removed.size());
                assertEquals(fixture.allocatedSecurity, fixture.freedSecurity);
            }
        }
    }

    @Test void contractRefusesAnIgnoredUnsupportedOrUnverifiableRootMount() throws IOException {
        Path path = temp.toRealPath();
        var fixture = new Fixture();
        fixture.ignoreOwnershipFd = 2;
        var failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_ownership_ignored", failure.reason());

        fixture.ignoreOwnershipFd = 0;
        fixture.filesystemType = "hfs";
        failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_volume_unsupported", failure.reason());
        fixture.filesystemType = "apfs";
        fixture.localMount = false;
        failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_volume_unsupported", failure.reason());

        fixture.localMount = true;
        fixture.mountCallFails = true;
        failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_ownership_unverified", failure.reason());
        fixture.mountCallFails = false;
        fixture.blankMountReply = true;
        failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_ownership_unverified", failure.reason());
        fixture.blankMountReply = false;
        fixture.mountSymbolUnavailable = true;
        failure = assertThrows(DarwinSchematicIo.MountPolicyException.class, () -> DarwinSchematicIo.open(path, fixture.api()));
        assertEquals("worldedit_schematic_darwin_ownership_unverified", failure.reason());
        assertEquals(0, fixture.writes);
        assertEquals(0, fixture.clones);
    }

    @Test void contractChecksMountOnStageAndPayloadBeforeWritingAndAtCommit() throws IOException {
        for (int fd : new int[]{3, 4}) {
            var fixture = new Fixture();
            try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
                fixture.changedMountFd = fd;
                var failure = assertThrows(DarwinSchematicIo.MountPolicyException.class,
                        () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
                assertEquals("worldedit_schematic_darwin_ownership_unverified", failure.reason());
                assertEquals(0, fixture.writes);
                assertEquals(0, fixture.clones);

                fixture.changedMountFd = 0;
                failure = assertThrows(DarwinSchematicIo.MountPolicyException.class,
                        () -> root.save("sample.schem", PAYLOAD, () -> {
                            fixture.ignoreOwnershipFd = fd;
                            return true;
                        }, () -> fail("Do not admit publication on a mount with ownership disabled")));
                assertEquals("worldedit_schematic_darwin_ownership_ignored", failure.reason());
                assertEquals(1, fixture.writes);
                assertEquals(0, fixture.clones);
            }
        }

        var fixture = new Fixture();
        try (var root = DarwinSchematicIo.open(temp.toRealPath(), fixture.api())) {
            var failure = assertThrows(DarwinSchematicIo.MountPolicyException.class,
                    () -> root.save("sample.schem", PAYLOAD, () -> true, () -> {
                        fixture.ignoreOwnershipFd = 2;
                        return true;
                    }));
            assertEquals("worldedit_schematic_darwin_ownership_ignored", failure.reason());
            assertEquals(0, fixture.clones);
        }
    }

    @Test void nativeApfsDescriptorSmoke() throws IOException {
        assumeTrue(SchematicFiles.darwinVerified(), "Native APFS smoke requires Apple Silicon");
        Path rootPath = Files.createDirectory(temp.resolve("native-root")).toRealPath();
        assertEquals(new SchematicFiles.Health(null, null), SchematicFiles.probe(rootPath));
        assertTrue(SchematicFiles.save(rootPath, "production.schem", PAYLOAD, () -> true));
        assertArrayEquals(PAYLOAD, SchematicFiles.read(rootPath, "production.schem"));
        assertEquals(1, SchematicFiles.list(rootPath).getAsJsonArray("items").size());
        try (var root = DarwinSchematicIo.openNative(rootPath)) {
            var volume = root.verifiedVolume();
            assertEquals("apfs", volume.type());
            assertTrue(volume.enforcesOwnership(), "The real disposable APFS volume must enforce ownership.");
            assertFalse(root.save("cancelled.schem", PAYLOAD, () -> true, () -> false).committed());
            assertFalse(Files.exists(rootPath.resolve("cancelled.schem")));
            assertTrue(root.save("sample.schem", PAYLOAD, () -> true, () -> true).committed());
            assertArrayEquals(PAYLOAD, root.read("sample.schem"));
            assertThrows(FileAlreadyExistsException.class, () -> root.save("sample.schem", PAYLOAD, () -> true, () -> true));
            Files.createSymbolicLink(rootPath.resolve("symlink.schem"), Path.of("sample.schem"));
            assertThrows(IOException.class, () -> root.read("symlink.schem"));
            Files.createLink(rootPath.resolve("hardlink.schem"), rootPath.resolve("sample.schem"));
            assertThrows(IOException.class, () -> root.read("sample.schem"));
            Files.delete(rootPath.resolve("hardlink.schem"));
            // Replace the staged name while the completed file is pinned. Publication must clone the original descriptor.
            assertTrue(root.save("pinned.schem", PAYLOAD, () -> {
                try (var files = Files.list(rootPath)) {
                    Path staging = files.filter(p -> p.getFileName().toString().startsWith(".mcclaude-stage-")).findFirst().orElseThrow();
                    Files.move(staging.resolve("payload.tmp"), staging.resolve("original.tmp"));
                    Files.write(staging.resolve("payload.tmp"), new byte[]{99});
                    return true;
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }, () -> true).committed());
            assertArrayEquals(PAYLOAD, root.read("pinned.schem"));
            // Unowned staging names must not be deleted even though that leaves the isolated fixture to clean up.
            try (var files = Files.list(rootPath)) {
                assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith(".mcclaude-stage-")));
            }
            Path moved = rootPath.resolveSibling("moved-root");
            try {
                assertThrows(IOException.class, () -> root.save("wrong-root.schem", PAYLOAD, () -> {
                    try {
                        Files.move(rootPath, moved);
                        return true;
                    } catch (IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                    }
                }, () -> fail("Do not clone after the configured root moves")));
                assertFalse(Files.exists(moved.resolve("wrong-root.schem")));
            } finally {
                if (Files.exists(moved)) Files.move(moved, rootPath);
            }
        }
    }

    @Test void nativeRejectsInheritedAclWithoutChangingConfiguredRoot() throws IOException, InterruptedException {
        assumeTrue(SchematicFiles.darwinVerified(), "Native ACL smoke requires Apple Silicon");
        Path rootPath = Files.createDirectory(temp.resolve("inheriting-root")).toRealPath();
        run("/bin/chmod", "+a", "everyone allow list,search,readattr,file_inherit,directory_inherit", rootPath.toString());
        var before = aclEntries(rootPath);
        assertFalse(before.isEmpty());
        Path control = Files.createDirectory(rootPath.resolve("inheritance-control"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        assertTrue(aclEntries(control).stream().anyMatch(ace -> ace.contains("inherited")), "Fixture must inherit the grant.");
        var failure = assertThrows(IOException.class, () -> SchematicFiles.save(rootPath, "rejected.schem", PAYLOAD,
                () -> fail("Inherited ACL must be rejected before commit authorization"), () -> true));
        assertTrue(failure.getMessage().contains("extended ACL"), failure.toString());
        assertFalse(Files.exists(rootPath.resolve("rejected.schem")));
        assertEquals(before, aclEntries(rootPath));
        try (var files = Files.list(rootPath)) {
            assertEquals(List.of(control), files.toList());
        }
    }

    @Test void nativeExistingSecondPrincipalCannotAccessStagedBytes() throws IOException {
        assumeTrue(SchematicFiles.darwinVerified(), "Native second-principal smoke requires Apple Silicon");
        String probe = System.getenv("MCCLAUDE_DARWIN_SECOND_PRINCIPAL_PROBE");
        assumeTrue(probe != null && !probe.isBlank(), "No separately authenticated, nonprivileged local probe configured");
        Path runner = Path.of(probe);
        assertTrue(runner.isAbsolute() && Files.isExecutable(runner), "Supply an absolute executable probe.");
        Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path rootPath = Files.createDirectory(temp.resolve("second-principal-root"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x"))).toRealPath();
        Path control = Files.writeString(rootPath.resolve("public-control.txt"), "McClaude Darwin fixture\n");
        Files.setPosixFilePermissions(control, PosixFilePermissions.fromString("rw-r--r--"));
        int owner = (int) Files.getAttribute(rootPath, "unix:uid");
        assertNotEquals(0, owner, "Run the fixture as an unprivileged account.");
        try (var root = DarwinSchematicIo.openNative(rootPath)) {
            assertTrue(root.save("private.schem", PAYLOAD, () -> {
                try (var files = Files.list(rootPath)) {
                    Path stage = files.filter(path -> path.getFileName().toString().startsWith(".mcclaude-stage-"))
                            .findFirst().orElseThrow();
                    String result = run(runner.toString(), control.toString(), stage.toString(),
                            stage.resolve("payload.tmp").toString()).strip();
                    assertTrue(result.matches("PASS_SECOND_PRINCIPAL [0-9]{1,10}"), result);
                    long uid = Long.parseLong(result.substring("PASS_SECOND_PRINCIPAL ".length()));
                    assertNotEquals(0, uid, "Second principal must not be root.");
                    assertNotEquals(Integer.toUnsignedLong(owner), uid, "Probe must use a distinct effective UID.");
                    return true;
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return fail("Second-principal probe interrupted", e);
                }
            }, () -> true).committed());
        }
    }

    private static List<String> aclEntries(Path path) throws IOException, InterruptedException {
        return run("/bin/ls", "-lde", path.toString()).lines().map(String::strip)
                .filter(line -> line.matches("[0-9]+:.*")).toList();
    }

    private static String run(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new IOException("Darwin fixture command timed out.");
            String output = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException("Darwin fixture command failed: " + output.strip());
            return output;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static final class Fixture {
        int clones;
        int links = 1;
        int size;
        int reads;
        int filesOpened, writes, allocatedSecurity, freedSecurity;
        int inspectedFd;
        int aclAtFd;
        boolean noAclSupport, filesecUnavailable, statFailure, aclQueryFailure, unresolvedAclPresence;
        boolean substitute, collision, cloneUnavailable, moved, moveOnClone;
        boolean localMount = true, mountCallFails, blankMountReply, mountSymbolUnavailable;
        String filesystemType = "apfs";
        int ignoreOwnershipFd, changedMountFd;
        final List<String> removed = new ArrayList<>();

        DarwinSchematicIo.NativeApi api() {
            return (DarwinSchematicIo.NativeApi) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{DarwinSchematicIo.NativeApi.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "open" -> {
                            assertEquals(2, args.length);
                            yield 1;
                        }
                        case "openat" -> switch ((String) args[1]) {
                            case "payload.tmp" -> {
                                assertTrue(method.isVarArgs());
                                assertArrayEquals(new Object[]{0600}, (Object[]) args[3]);
                                size = 0;
                                filesOpened++;
                                yield 4;
                            }
                            case "sample.schem" -> { assertEquals(3, args.length); reads = 0; yield 5; }
                            default -> {
                                assertEquals(3, args.length);
                                yield ((String) args[1]).startsWith(".mcclaude-stage-") ? 3 : 2;
                            }
                        };
                        case "close", "mkdirat", "fsync" -> 0;
                        case "geteuid" -> 501;
                        case "write" -> { writes++; size = ((byte[]) args[1]).length; yield new NativeLong(size); }
                        case "fpathconf" -> {
                            assertEquals(13, args[1]);
                            yield new NativeLong(noAclSupport ? 0 : 1);
                        }
                        case "fstatfs" -> {
                            if (mountSymbolUnavailable) throw new UnsatisfiedLinkError("fixture");
                            if (mountCallFails) yield -1;
                            if (!blankMountReply) {
                                int fd = (int) args[0];
                                Pointer stat = (Pointer) args[1];
                                stat.setInt(0, 4096);
                                stat.setInt(48, fd == changedMountFd ? 19 : 17);
                                stat.setInt(52, 23);
                                stat.setInt(64, (localMount ? 0x1000 : 0) | (fd == ignoreOwnershipFd ? 0x00200000 : 0));
                                stat.setString(72, filesystemType);
                            }
                            yield 0;
                        }
                        case "filesec_init" -> {
                            if (filesecUnavailable) throw new UnsatisfiedLinkError("fixture");
                            allocatedSecurity++;
                            yield Pointer.createConstant(10);
                        }
                        case "filesec_free" -> { freedSecurity++; yield null; }
                        case "fstatx_np" -> { inspectedFd = (int) args[0]; yield statFailure ? -1 : 0; }
                        case "filesec_query_property" -> {
                            assertEquals(5, args[1]);
                            if (!unresolvedAclPresence) {
                                ((IntByReference) args[2]).setValue(aclAtFd == inspectedFd ? 1 : 0);
                            }
                            yield aclQueryFailure ? -1 : 0;
                        }
                        case "read" -> {
                            if (reads++ != 0) yield new NativeLong(0);
                            System.arraycopy(PAYLOAD, 0, (byte[]) args[1], 0, PAYLOAD.length);
                            yield new NativeLong(PAYLOAD.length);
                        }
                        case "fgetattrlist" -> {
                            int fd = (int) args[0];
                            attrs((Pointer) args[1], (Pointer) args[2], fd == 4 ? 40 : fd == 5 ?
                                    (substitute ? 51 : 50) : fd == 3 ? 30 : 20,
                                    fd == 4 ? size : PAYLOAD.length, fd == 5 ? links : 1);
                            yield 0;
                        }
                        case "getattrlistat" -> {
                            String name = (String) args[1];
                            attrs((Pointer) args[2], (Pointer) args[3], name.equals("payload.tmp") ? 40 :
                                    name.equals("sample.schem") ? 50 : name.startsWith(".mcclaude-stage-") ? 30 : moved ? 21 : 20,
                                    name.equals("payload.tmp") ? size : PAYLOAD.length, name.equals("sample.schem") ? links : 1);
                            yield 0;
                        }
                        case "fclonefileat" -> {
                            if (cloneUnavailable) throw new UnsatisfiedLinkError("fixture");
                            assertEquals(4, args[0]);
                            assertEquals(2, args[1]);
                            clones++;
                            if (collision) { Native.setLastError(17); yield -1; }
                            if (moveOnClone) moved = true;
                            yield 0;
                        }
                        case "unlinkat" -> { removed.add((String) args[1]); yield 0; }
                        default -> throw new AssertionError(method);
                    });
        }

        private static void attrs(Pointer request, Pointer reply, int inode, int size, int links) {
            boolean file = request.getInt(16) != 0;
            reply.setInt(0, file ? 60 : 48);
            reply.setInt(4, request.getInt(4));
            reply.setInt(16, request.getInt(16));
            reply.setInt(24, 1);
            reply.setInt(28, inode >= 40 ? 1 : 2);
            reply.setInt(32, 501);
            reply.setInt(36, inode >= 40 ? 0600 : 0700);
            reply.setLong(40, inode);
            if (file) {
                reply.setInt(48, links);
                reply.setLong(52, size);
            }
        }
    }
}
