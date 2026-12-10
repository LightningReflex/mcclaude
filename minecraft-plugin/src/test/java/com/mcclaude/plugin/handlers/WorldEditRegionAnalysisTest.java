package com.mcclaude.plugin.handlers;

import org.junit.jupiter.api.Test;

import static com.mcclaude.plugin.handlers.WorldEditPlan.*;
import static com.mcclaude.plugin.handlers.WorldEditRegionAnalysis.SurfaceMaterial;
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
        assertFalse(capture.advance(surface, 3));
        assertThrows(IllegalStateException.class, capture::result);
        assertTrue(capture.advance(surface, 24));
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
        assertFalse(capture.advance(point -> STONE, 1));
        assertThrows(IllegalArgumentException.class, () -> capture.advance(point -> null, 2));
        assertThrows(IllegalStateException.class, capture::result);
        assertThrows(IllegalArgumentException.class, () ->
                WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(128, 128, 128)), 1));
        assertThrows(IllegalArgumentException.class, () ->
                WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 0, 0), new Point(32, 90, 32)), 1));
    }

    @Test void boundedHistogramReportsOverflowWithoutDroppingHeightSamples() {
        var grid = WorldEditRegionAnalysis.Grid.of(new Bounds(new Point(0, 40, 0), new Point(15, 40, 15)), 1);
        var capture = new WorldEditRegionAnalysis.Capture(grid);
        assertTrue(capture.advance(point -> new SurfaceMaterial("minecraft:test_" + (point.z() * 16 + point.x()), false), 256));
        var result = capture.result();
        assertEquals(256, result.getAsJsonArray("heightmap").size());
        assertEquals(32, result.getAsJsonObject("surface_material_histogram").size());
        assertEquals(224, result.get("other_material_columns").getAsInt());
        assertTrue(result.get("histogram_truncated").getAsBoolean());
        assertTrue(result.toString().length() < 8192);
    }
}
