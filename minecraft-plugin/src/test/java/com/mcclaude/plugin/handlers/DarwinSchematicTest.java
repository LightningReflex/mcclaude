package com.mcclaude.plugin.handlers;

import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DarwinSchematicTest {
    @TempDir Path temp;
    private static final byte[] PAYLOAD = {4, 8, 15, 16, 23, 42};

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

    @Test void nativeApfsDescriptorSmoke() throws IOException {
        assumeTrue(Platform.isMac(), "Native APFS smoke requires a Mac");
        Path rootPath = Files.createDirectory(temp.resolve("native-root")).toRealPath();
        assertEquals("worldedit_schematic_darwin_unverified", SchematicFiles.probe(rootPath).readReason());
        assertThrows(IOException.class, () -> SchematicFiles.save(rootPath, "production.schem", PAYLOAD, () -> true));
        try (var root = DarwinSchematicIo.openNative(rootPath)) {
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

    private static final class Fixture {
        int clones;
        int links = 1;
        int size;
        int reads;
        boolean substitute, collision, cloneUnavailable, moved, moveOnClone;
        final List<String> removed = new ArrayList<>();

        DarwinSchematicIo.NativeApi api() {
            return (DarwinSchematicIo.NativeApi) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{DarwinSchematicIo.NativeApi.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "open" -> 1;
                        case "openat" -> switch ((String) args[1]) {
                            case "payload.tmp" -> { size = 0; yield 4; }
                            case "sample.schem" -> { reads = 0; yield 5; }
                            default -> ((String) args[1]).startsWith(".mcclaude-stage-") ? 3 : 2;
                        };
                        case "close", "mkdirat", "fsync" -> 0;
                        case "geteuid" -> 501;
                        case "write" -> { size = ((byte[]) args[1]).length; yield new NativeLong(size); }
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
