package com.mcclaude.plugin.worldedit;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditTerrainTest {
    private static final Bounds AREA = new Bounds(new Point(-3, 32, -2), new Point(43, 82, 9));

    private static WorldEditTerrain.Settings settings(Bounds area, String profile, int seed, int falloff, int smooth) {
        return WorldEditTerrain.settings(parsePayload("""
                {"seed":%d,"scale":13,"base_height":57,"amplitude":24,"octaves":4,
                 "persistence_milli":500,"lacunarity_milli":2000,"falloff":%d,"smooth":%d,"profile":"%s"}
                """.formatted(seed, falloff, smooth, profile)), area, 0);
    }

    @Test void seedAndTileOrderDoNotAlterTheFrozenStage() {
        var chosen = settings(AREA, "plain", 77, 3, 2);
        var correct = WorldEditTerrain.generate(chosen);
        var repeat = WorldEditTerrain.generate(chosen);
        var different = WorldEditTerrain.generate(settings(AREA, "plain", 201, 3, 2));
        var observed = new HashSet<Point>();
        int changed = 0;
        var tiles = WorldEditTerrain.tiles(AREA);
        assertEquals(2, tiles.size());
        for (Bounds tile : tiles.reversed()) {
            for (int z = tile.min().z(); z <= tile.max().z(); z++) {
                for (int x = tile.min().x(); x <= tile.max().x(); x++) {
                    var point = new Point(x, AREA.min().y(), z);
                    assertTrue(observed.add(point));
                    assertEquals(correct.height(point), repeat.height(point));
                    assertEquals(correct.slope(point), repeat.slope(point));
                    assertTrue(correct.height(point) >= AREA.min().y() && correct.height(point) <= AREA.max().y());
                    if (correct.height(point) != different.height(point)) changed++;
                }
            }
        }
        assertEquals(chosen.columns(), observed.size());
        assertTrue(changed > 10);
    }

    @Test void falloffPinsEdgesAndSmoothingUsesClampedCardinalNeighbors() {
        var smooth = WorldEditTerrain.generate(settings(AREA, "ridge", 15, 2, 3));
        var raw = WorldEditTerrain.generate(settings(AREA, "ridge", 15, 2, 0));
        var valley = WorldEditTerrain.generate(settings(AREA, "valley", 15, 2, 3));
        var edge = AREA.min();
        assertEquals(57, smooth.height(edge));
        assertEquals(0, smooth.slope(edge));
        int changed = 0;
        for (int z = AREA.min().z(); z <= AREA.max().z(); z++) {
            for (int x = AREA.min().x(); x <= AREA.max().x(); x++) {
                var p = new Point(x, 57, z);
                assertTrue(smooth.height(p) >= 57);
                assertTrue(valley.height(p) <= 57);
                assertTrue(smooth.slope(p) >= 0 && smooth.slope(p) <= 24);
                if (smooth.height(p) != raw.height(p)) changed++;
            }
        }
        assertTrue(changed > 10);
        var clipped = new Bounds(new Point(0, 57, 0), new Point(10, 58, 10));
        var ridge = WorldEditTerrain.generate(settings(clipped, "ridge", 3, 0, 1));
        assertEquals(58, ridge.height(new Point(4, 57, 5)));
    }

    @Test void adjacentQueuedWindowsMatchContinuousHeightAndSlopeAcrossBothAxes() {
        var noise = parsePayload("""
                {"seed":12,"scale":13,"base_height":57,"amplitude":24,"octaves":4,
                 "persistence_milli":500,"lacunarity_milli":2000,"falloff":0,"smooth":3,"profile":"ridge"}
                """);
        var whole = new Bounds(new Point(-32, 32, -32), new Point(31, 82, 31));
        var reference = WorldEditTerrain.generate(WorldEditTerrain.settings(noise, whole, 77, true));
        for (var tile : WorldEditTerrain.tiles(whole)) {
            var field = WorldEditTerrain.generate(WorldEditTerrain.settings(noise, tile, 77, true));
            for (int i = 0; i < 1024; i++) {
                var point = tile.at(i);
                assertEquals(reference.height(point), field.height(point));
                assertEquals(reference.slope(point), field.slope(point));
            }
        }
    }

    @Test void queuedTerrainVisitsEachColumnTopDownIncludingPartialEdgeTiles() {
        for (var tile : WorldEditTerrain.tiles(AREA)) {
            var seen = new HashSet<Point>();
            for (int i = 0; i < tile.volume(); i++) {
                var point = WorldEditTerrain.columnPoint(tile, i);
                assertTrue(tile.contains(point));
                assertTrue(seen.add(point));
                if (point.y() != tile.max().y()) {
                    assertEquals(point.offset(0, 1, 0), WorldEditTerrain.columnPoint(tile, i - 1));
                }
            }
            assertEquals(tile.volume(), seen.size());
        }
    }

    @Test void coordinateAndSmoothingCapsRejectBeforeFieldAllocation() {
        assertThrows(IllegalArgumentException.class, () -> settings(AREA, "plain", 6, 0, 4));
        assertThrows(IllegalArgumentException.class, () -> settings(
                new Bounds(new Point(0, 0, 0), new Point(64, 63, 64)), "plain", 6, 0, 0));
        var far = new Bounds(new Point(29_999_994, 50, 29_999_994), new Point(30_000_000, 63, 30_000_000));
        var noise = parsePayload("""
                {"seed":1,"scale":1,"base_height":57,"amplitude":10,"octaves":6,
                 "persistence_milli":500,"lacunarity_milli":3000,"falloff":0,"smooth":0,"profile":"plain"}
                """);
        assertThrows(IllegalArgumentException.class, () -> WorldEditTerrain.settings(noise, far, 0));
        assertEquals(65_536, WorldEditTerrain.visitLimit(MAX_VOLUME));
        assertEquals(2048, WorldEditTerrain.visitLimit(1024));
        assertEquals(2048, WorldEditTerrain.visitLimit(1024, true));
        assertEquals(262_144, WorldEditTerrain.visitLimit(MAX_VOLUME, true));
        var bulk = new Bounds(new Point(0, 50, 0), new Point(127, 65, 127));
        var profile = parsePayload("""
                {"seed":1,"scale":32,"base_height":57,"amplitude":7,"octaves":4,
                 "persistence_milli":500,"lacunarity_milli":2000,"falloff":0,"smooth":0,"profile":"plain"}
                """);
        assertEquals(16384, WorldEditTerrain.settings(profile, bulk, 0, true).columns());
        assertEquals(16, WorldEditTerrain.tiles(bulk).size());
        assertThrows(IllegalArgumentException.class, () -> WorldEditTerrain.settings(profile, bulk, 0));
    }
}
