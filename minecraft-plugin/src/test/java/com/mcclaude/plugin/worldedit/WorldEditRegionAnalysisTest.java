package com.mcclaude.plugin.worldedit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static com.mcclaude.plugin.worldedit.WorldEditRegionAnalysis.SurfaceMaterial;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditRegionAnalysisTest {
    private static final SurfaceMaterial STONE = new SurfaceMaterial("minecraft:stone", true);
    private static final SurfaceMaterial CHEST = new SurfaceMaterial("minecraft:chest", false);

    @Test void sparseRowMajorSurfaceCaptureStopsAtFirstNonAir() {
        var grid = WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(-2, 30, 4), new Point(2, 33, 6)), 2);
        assertEquals(6, grid.samples());
        assertEquals(24, grid.maxReads());
        var capture = new WorldEditRegionAnalysis.Capture(grid);
        java.util.function.Function<Point, SurfaceMaterial> surface = point -> {
            if (point.equals(new Point(-2, 33, 4))) return CHEST;
            if (point.equals(new Point(0, 31, 4))) return STONE;
            return SurfaceMaterial.AIR;
        };
        assertFalse(capture.advance(surface, 3, () -> false));
        assertThrows(IllegalStateException.class, capture::result);
        assertTrue(capture.advance(surface, 24, () -> false));
        var result = capture.result();
        assertEquals("[33,31,null,null,null,null]", result.getAsJsonArray("heightmap").toString());
        assertEquals(20, result.get("block_reads").getAsInt());
        assertEquals(1, result.getAsJsonObject("surface").get("outside_building_materials_columns").getAsInt());
        assertEquals(32, result.getAsJsonObject("surface").get("mean_y").getAsDouble());
        assertEquals(1, result.getAsJsonObject("surface_material_histogram").get("minecraft:chest").getAsInt());
        assertFalse(result.get("world_snapshot").getAsBoolean());
    }

    @Test void incompleteInvalidatedCaptureCannotReturnPartialStatistics() {
        var grid = WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(1, 2, 1)), 1);
        var capture = new WorldEditRegionAnalysis.Capture(grid);
        assertFalse(capture.advance(point -> STONE, 1, () -> false));
        assertThrows(IllegalArgumentException.class, () -> capture.advance(point -> null, 2, () -> false));
        assertThrows(IllegalStateException.class, capture::result);
        assertThrows(IllegalArgumentException.class, () ->
                WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(128, 128, 128)), 1));
        assertThrows(IllegalArgumentException.class, () ->
                WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(32, 90, 32)), 1));
    }

    @Test void boundedHistogramReportsOverflowWithoutDroppingHeightSamples() {
        var grid = WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 40, 0), new Point(15, 40, 15)), 1);
        var capture = new WorldEditRegionAnalysis.Capture(grid);
        assertTrue(capture.advance(point -> new SurfaceMaterial("minecraft:test_" + (point.z() * 16 + point.x()), false),
                256, () -> false));
        var result = capture.result();
        assertEquals(256, result.getAsJsonArray("heightmap").size());
        assertEquals(32, result.getAsJsonObject("surface_material_histogram").size());
        assertEquals(224, result.get("other_material_columns").getAsInt());
        assertTrue(result.get("histogram_truncated").getAsBoolean());
        assertTrue(result.toString().length() < 8192);
    }

    @Test void matchingAbortStopsTheCurrentSliceAndReleasesTheSlotOnBukkit() {
        var requests = new WorldEditRegionAnalysis.Requests();
        Object connection = new Object();
        var active = requests.reserve(connection, "analysis-a");
        var capture = capture();
        var reads = new AtomicInteger();
        assertFalse(capture.advance(point -> {
            reads.incrementAndGet();
            requests.cancel(connection, "analysis-a");
            return SurfaceMaterial.AIR;
        }, 256, active::stopped));
        assertEquals(1, reads.get());
        assertFalse(capture.advance(point -> { fail("A stopped capture must not read again"); return STONE; }, 256, active::stopped));
        assertFalse(requests.complete(active));
        assertThrows(IllegalStateException.class, capture::result);
        assertNull(requests.reserve(connection, "analysis-b")); // Listener marks stop without releasing the Bukkit slot.
        requests.discardStopped();
        var fresh = requests.reserve(connection, "analysis-b");
        assertNotNull(fresh);
        requests.cancel(connection, "analysis-a");
        assertFalse(fresh.stopped());
        assertTrue(requests.complete(fresh));
    }

    @Test void queuedStopAndRetirementCannotCancelAReconnectedOrCompletedRequest() {
        var requests = new WorldEditRegionAnalysis.Requests();
        // Even objects with equal values represent distinct socket instances.
        Object oldConnection = new String("socket");
        Object reconnected = new String("socket");
        var queued = requests.reserve(oldConnection, "request-id");
        requests.cancel(reconnected, "request-id");
        requests.retire(reconnected);
        assertFalse(queued.stopped());
        requests.retire(oldConnection);
        assertTrue(queued.stopped());
        assertFalse(capture().advance(point -> { fail("Queued request was retired"); return STONE; }, 256, queued::stopped));
        requests.discardStopped();

        var next = requests.reserve(reconnected, "request-id");
        assertNotNull(next);
        requests.cancel(oldConnection, "request-id");
        requests.retire(oldConnection);
        assertFalse(requests.complete(queued));
        requests.discardStopped();
        assertFalse(next.stopped());
        assertTrue(capture().advance(point -> STONE, 256, next::stopped));
        assertTrue(requests.complete(next));
        requests.cancel(reconnected, "request-id");
        assertFalse(next.stopped()); // Completed result won the race.
        assertFalse(requests.complete(next));

        var atShutdown = requests.reserve(reconnected, "shutdown");
        requests.close();
        assertTrue(atShutdown.stopped());
        assertFalse(requests.complete(atShutdown));
        assertNull(requests.reserve(reconnected, "too-late"));
    }

    private static WorldEditRegionAnalysis.Capture capture() {
        var grid = WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(1, 5, 1)), 1);
        return new WorldEditRegionAnalysis.Capture(grid);
    }
}
