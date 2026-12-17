package com.mcclaude.plugin.worldedit;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class WorldEditPlanTest {
    @Test void snowAllowsFullBlocksAndLayersOnly() {
        assertTrue(WorldEditPlan.buildingPath("snow_block"));
        assertTrue(WorldEditPlan.buildingPath("snow"));
        assertFalse(WorldEditPlan.buildingPath("powder_snow"));
        assertFalse(WorldEditPlan.buildingPath("snowball"));
    }

    @Test void payloadRejectsAmbiguousIntegersDuplicateNamesAndOversizedJson() {
        assertEquals(-10, WorldEditPlan.parsePayload("{\"coordinate\":-10}").get("coordinate").getAsInt());
        for (String invalid : new String[] {
                "{\"bounds\":{},\"bounds\":{}}", "{\"x\":1e2}", "{\"x\":1.0}", "{\"x\":-0}",
                "{\"x\":2147483648}", "{\"x\":NaN}", "{\"x\":null}", "{}{}",
                "{\"text\":\"" + "a".repeat(16_384) + "\"}"
        }) {
            assertThrows(IllegalArgumentException.class, () -> WorldEditPlan.parsePayload(invalid), invalid);
        }
    }

    @Test void cuboidEnumeratorVisitAllCoordinatesExactlyOnce() {
        var min = new WorldEditPlan.Point(-17, -2, -1);
        var max = new WorldEditPlan.Point(-15, 2, 1);
        var bounds = new WorldEditPlan.Bounds(min, max);
        var visited = new HashSet<WorldEditPlan.Point>();
        for (int i = 0; i < bounds.volume(); i++) {
            var point = bounds.at(i);
            assertTrue(bounds.contains(point));
            assertTrue(visited.add(point));
        }
        assertEquals(45, visited.size());
        assertTrue(visited.contains(min));
        assertTrue(visited.contains(max));
    }

    @Test void simplexHasSeededVariationAndNearbyCoherenceAtScale15() {
        double origin = WorldEditNoise.simplex(11.0 / 15, 110.0 / 15, 5.0 / 15, 7);
        assertEquals(origin, WorldEditNoise.simplex(11.0 / 15, 110.0 / 15, 5.0 / 15, 7));
        assertNotEquals(origin, WorldEditNoise.simplex(11.0 / 15, 110.0 / 15, 5.0 / 15, 8));
        assertTrue(Math.abs(origin - WorldEditNoise.simplex(12.0 / 15, 110.0 / 15, 5.0 / 15, 7)) < 0.4);
    }
}
