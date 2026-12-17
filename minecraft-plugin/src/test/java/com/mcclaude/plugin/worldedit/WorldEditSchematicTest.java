package com.mcclaude.plugin.worldedit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorldEditSchematicTest {
    @TempDir Path temp;
    private static final WorldEditClipboards.Blocks FIXTURE = new WorldEditClipboards.Blocks(
            new WorldEditClipboards.Dimensions(2, 1, 2),
            List.of("minecraft:air", "minecraft:oak_stairs[facing=north]"), List.of(1, 0, 0, 1));

    @Test void ownerScopeAndExpiryAreIndependentOfTheOperationRegistry() {
        var clock = new AtomicLong();
        var storage = new WorldEditClipboards(UUID.randomUUID().toString(), clock::get);
        var clip = publish(storage, "alice", FIXTURE);
        assertNull(storage.owned("bob", clip.id()));
        assertEquals(0, storage.list("bob").size());
        assertSame(clip, storage.owned("alice", clip.id()));
        for (int i = 1; i < WorldEditClipboards.MAX_OWNER; i++) assertNotNull(publish(storage, "alice", FIXTURE));
        assertNull(publish(storage, "alice", FIXTURE));
        clock.set(WorldEditClipboards.LIFETIME.toNanos() - 1);
        assertSame(clip, storage.owned("alice", clip.id()));
        clock.incrementAndGet();
        assertNull(storage.owned("alice", clip.id()));
        assertEquals(0, storage.list("alice").size());
        assertNotNull(publish(storage, "alice", FIXTURE));
    }

    @Test void rejectsDecoderLimitsAndUnsafePayloadBeforeExpandedAllocation() throws IOException {
        byte[] encoded = SpongeSchematic.write(FIXTURE, 4999);
        assertEquals(FIXTURE, SpongeSchematic.read(encoded, 4999));
        assertThrows(IOException.class, () -> SpongeSchematic.read(encoded, 4998));
        assertThrows(IOException.class, () -> SpongeSchematic.read(new byte[SpongeSchematic.MAX_COMPRESSED + 1], 4999));
        byte[] raw;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(encoded))) { raw = gzip.readAllBytes(); }
        assertThrows(IOException.class, () -> SpongeSchematic.read(mutate(raw, "Width", 0x7f), 4999));
        assertThrows(IOException.class, () -> SpongeSchematic.read(mutate(raw, "Data", 0x7f), 4999));
        byte[] oversizedMetadata = metadataBomb(raw);
        assertTrue(oversizedMetadata.length < SpongeSchematic.MAX_COMPRESSED);
        assertThrows(IOException.class, () -> SpongeSchematic.read(oversizedMetadata, 4999));
    }

    @Test void twoBytePaletteIndicesRoundTrip() throws IOException {
        var states = new ArrayList<String>();
        for (int i = 0; i < 256; i++) states.add("minecraft:sample_" + i);
        var blocks = new WorldEditClipboards.Blocks(new WorldEditClipboards.Dimensions(16, 16, 1),
                states, java.util.stream.IntStream.range(0, 256).boxed().toList());
        assertEquals(blocks, SpongeSchematic.read(SpongeSchematic.write(blocks, 4999), 4999));
    }

    @Test void expiredPinsAndReservationsStillCountAndReleaseExactlyOnce() {
        var clock = new AtomicLong();
        var storage = new WorldEditClipboards(UUID.randomUUID().toString(), clock::get);
        var large = new WorldEditClipboards.Blocks(new WorldEditClipboards.Dimensions(32, 32, 32),
                List.of("minecraft:stone"), java.util.Collections.nCopies(32_768, 0));
        var clip = publish(storage, "alice", large);
        var preview = storage.pin(clip);
        var save = storage.pin(clip);
        clock.set(WorldEditClipboards.LIFETIME.toNanos());
        assertNull(storage.owned("alice", clip.id()));
        assertEquals(32_768, storage.chargedCells());
        var load = storage.reserve(32_768, WorldEditClipboards.TRANSFORM_BUDGET);
        assertNotNull(load);
        assertNull(storage.reserve(1, 0));
        assertNull(storage.reserve(0, 1));
        assertNotNull(storage.publish("alice", FIXTURE, null, load));
        load.close();
        load.close();
        assertEquals(32_772, storage.chargedCells());
        assertEquals(0, storage.chargedTransforms());
        preview.close();
        storage.clear();
        assertEquals(32_768, storage.chargedCells());
        save.close();
        assertEquals(0, storage.chargedCells());
    }

    private static WorldEditClipboards.Clip publish(WorldEditClipboards storage, String owner, WorldEditClipboards.Blocks blocks) {
        try (var budget = storage.reserve(blocks.size().volume(), 0)) {
            assertNotNull(budget);
            return storage.publish(owner, blocks, null, budget);
        }
    }

    @Test void readWriteAndCollisionStayInTheConfiguredRoot() throws IOException {
        assumeProductionFileIo();
        Path root = Files.createDirectory(temp.resolve("active-root"));
        assertNull(SchematicFiles.probe(root).readReason());
        assertNull(SchematicFiles.probe(root).writeReason());
        byte[] bytes = SpongeSchematic.write(FIXTURE, 4999);
        assertFalse(SchematicFiles.save(root, "cancelled.schem", bytes, () -> false));
        assertFalse(Files.exists(root.resolve("cancelled.schem")));
        assertTrue(SchematicFiles.save(root, "sample.schem", bytes, () -> true));
        assertArrayEquals(bytes, SchematicFiles.read(root, "sample.schem"));
        assertThrows(FileAlreadyExistsException.class,
                () -> SchematicFiles.save(root, "sample.schem", new byte[]{1, 2}, () -> true));
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve("sample.schem")));
        assertEquals(1, SchematicFiles.list(root).getAsJsonArray("items").size());
        assertThrows(IOException.class, () -> SchematicFiles.read(root, "../sample.schem"));
        assertThrows(IOException.class, () -> SchematicFiles.save(root, "CON.schem", bytes, () -> true));
        assertThrows(IOException.class, () -> SchematicFiles.save(root, "sample.schem:alt", bytes, () -> true));
        try (var files = Files.list(root)) { assertEquals(1, files.count()); }
    }

    @Test void actualSaveHonorsTheRegistryPublicationWinner() throws IOException {
        assumeProductionFileIo();
        Path root = Files.createDirectory(temp.resolve("publication-root"));
        byte[] bytes = SpongeSchematic.write(FIXTURE, 4999);
        var clock = new AtomicLong();
        var registry = new WorldEditOperationRegistry(clock::get, 4, java.time.Duration.ofMinutes(15));
        var timeout = java.time.Duration.ofSeconds(1);
        var stopped = registry.admit("owner", UUID.randomUUID().toString(), "a".repeat(64), timeout, 1);
        assertTrue(stopped.lease().claim());
        assertFalse(SchematicFiles.save(root, "stopped.schem", bytes, () -> {
            registry.lookup("owner", stopped.operation().operationId(), true);
            return true;
        }, stopped.lease()::beginPublication).committed());
        assertTrue(stopped.lease().settle(WorldEditOperationRegistry.Evidence.STOPPED));
        var stoppedResult = registry.lookup("owner", stopped.operation().operationId(), false).operation();
        assertEquals(WorldEditOperationRegistry.State.CANCELLED, stoppedResult.state());
        assertTrue(stoppedResult.quiesced());
        assertFalse(stoppedResult.publicationAdmitted());
        assertNull(stoppedResult.schematicName());
        assertFalse(Files.exists(root.resolve("stopped.schem")));

        var committed = registry.admit("owner", UUID.randomUUID().toString(), "a".repeat(64), timeout, 1);
        assertTrue(committed.lease().claim());
        assertTrue(SchematicFiles.save(root, "committed.schem", bytes, () -> true, () -> {
            assertTrue(committed.lease().beginPublication());
            clock.addAndGet(timeout.toNanos());
            var lateStop = registry.lookup("owner", committed.operation().operationId(), true).operation();
            assertTrue(lateStop.timedOut());
            assertTrue(lateStop.publicationAdmitted());
            assertFalse(lateStop.quiesced());
            assertEquals(1, registry.activeCount());
            return true;
        }).committed());
        assertArrayEquals(bytes, SchematicFiles.read(root, "committed.schem"));
        assertTrue(committed.lease().settle(WorldEditOperationRegistry.Evidence.COMPLETED, 0, null, null, "committed.schem"));
        var committedResult = registry.lookup("owner", committed.operation().operationId(), false).operation();
        assertEquals(WorldEditOperationRegistry.State.COMPLETED, committedResult.state());
        assertTrue(committedResult.quiesced() && committedResult.timedOut() && committedResult.publicationAdmitted());
        assertEquals("committed.schem", committedResult.schematicName());
        assertEquals(0, registry.activeCount());
    }

    @Test void refusesFileLinksAndLinkedRoot() throws IOException {
        assumeProductionFileIo();
        Path root = Files.createDirectory(temp.resolve("active-root"));
        Path outside = Files.write(temp.resolve("outside.schem"), new byte[]{1, 2});
        Files.createLink(root.resolve("hard.schem"), outside);
        assertThrows(IOException.class, () -> SchematicFiles.read(root, "hard.schem"));
        try {
            Files.createSymbolicLink(root.resolve("linked.schem"), outside);
            Files.createSymbolicLink(temp.resolve("linked-root"), root);
        } catch (FileSystemException | UnsupportedOperationException e) {
            assumeTrue(false, "Host cannot create test symbolic links.");
        }
        assertThrows(IOException.class, () -> SchematicFiles.read(root, "linked.schem"));
        assertThrows(IOException.class, () -> SchematicFiles.list(temp.resolve("linked-root")));
    }

    @Test void commitCannotPublishIntoAReplacedRoot() throws IOException {
        assumeProductionFileIo();
        Path root = Files.createDirectory(temp.resolve("active-root"));
        Path moved = temp.resolve("moved-root");
        byte[] bytes = SpongeSchematic.write(FIXTURE, 4999);
        if (com.sun.jna.Platform.isWindows()) {
            assertFalse(SchematicFiles.save(root, "sample.schem", bytes, () -> {
                assertThrows(IOException.class, () -> Files.move(root, moved));
                return false;
            }));
        } else {
            assertThrows(IOException.class, () -> SchematicFiles.save(root, "sample.schem", bytes, () -> {
                try {
                    Files.move(root, moved);
                    Files.createDirectory(root);
                    return true;
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }));
            try (var files = Files.list(moved)) { assertEquals(0, files.count()); }
        }
        assertFalse(Files.exists(root.resolve("sample.schem")));
        assertFalse(Files.exists(moved.resolve("sample.schem")));
    }

    private static void assumeProductionFileIo() {
        assumeTrue(SchematicFiles.platformReason() == null, "Production schematic I/O is unavailable on this platform.");
    }

    private static byte[] mutate(byte[] raw, String field, int highByte) throws IOException {
        byte[] modified = raw.clone();
        byte[] search = field.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int i = 2; i < modified.length - search.length; i++) {
            if (modified[i - 2] == 0 && modified[i - 1] == search.length
                    && Arrays.equals(modified, i, i + search.length, search, 0, search.length)) {
                modified[i + search.length] = (byte) highByte;
                return gzip(modified);
            }
        }
        throw new AssertionError(field);
    }

    private static byte[] metadataBomb(byte[] raw) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(bytes)) {
            data.write(raw, 0, raw.length - 2);
            data.writeByte(10); data.writeUTF("Metadata");
            for (int i = 0; i < 64; i++) {
                data.writeByte(12); data.writeUTF("array" + i);
                data.writeInt(4096);
                data.write(new byte[4096 * 8]);
            }
            data.writeByte(0); data.writeByte(0); data.writeByte(0);
        }
        return gzip(bytes.toByteArray());
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) { gzip.write(raw); }
        return bytes.toByteArray();
    }
}
