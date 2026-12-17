package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditGeometryTest {
    private static Set<Point> voxels(String shape, String fill) {
        var result = WorldEditGeometry.raster(parsePayload(shape), fill, MAX_VOLUME, WorldEditGeometry.MAX_RASTER_WORK);
        return result.selected().stream().mapToObj(result.bounds()::at).collect(Collectors.toSet());
    }

    @Test void sphereShellEmptiesOnlyTheSixNeighborInterior() {
        String shape = """
                {"type":"sphere","center":[-1,5,0],"radius":1}
                """;
        Point center = new Point(-1, 5, 0);
        var neighbors = Set.of(center.offset(1,0,0), center.offset(-1,0,0), center.offset(0,1,0),
                center.offset(0,-1,0), center.offset(0,0,1), center.offset(0,0,-1));
        assertEquals(neighbors, voxels(shape, "shell"));
        var solid = voxels(shape, "solid");
        assertEquals(7, solid.size());
        assertTrue(solid.contains(center));
        var ellipsoid = voxels("""
                {"type":"ellipsoid","center":[0,0,0],"radii":[2,1,1]}
                """, "solid");
        assertEquals(9, ellipsoid.size());
        assertTrue(ellipsoid.contains(new Point(2,0,0)));
        assertFalse(ellipsoid.contains(new Point(1,1,0)));
    }

    @Test void orientationOfVerticalShapesAndThinCuboidFormsIsExplicit() {
        var cylinder = voxels("""
                {"type":"cylinder","base":[4,8,2],"radius":1,"height":3}
                """, "solid");
        assertEquals(15, cylinder.size());
        assertFalse(cylinder.contains(new Point(4,7,2)));
        assertTrue(cylinder.contains(new Point(3,10,2)));
        assertEquals(6, voxels("""
                {"type":"cone","base":[4,8,2],"radius":1,"height":2}
                """, "solid").size());
        assertEquals(10, voxels("""
                {"type":"pyramid","base":[4,8,2],"radius":1,"height":2}
                """, "solid").size());
        var shape = "{\"type\":\"%s\",\"bounds\":{\"min\":[0,0,0],\"max\":[2,2,2]}}";
        assertEquals(26, voxels(shape.formatted("cuboid"), "shell").size());
        assertEquals(24, voxels(shape.formatted("walls"), "solid").size());
        assertEquals(9, voxels(shape.formatted("floor"), "solid").size());
    }

    @Test void curveSamplingAndPolygonAreDeterministicAndDeduplicated() {
        assertEquals(Set.of(new Point(-2,0,0), new Point(-1,1,0), new Point(0,1,0), new Point(1,1,0)),
                voxels("""
                        {"type":"polyline","points":[[-2,0,0],[0,1,0],[1,1,0],[0,1,0]]}
                        """, "solid"));
        var spline = voxels("""
                {"type":"spline","points":[[0,0,0],[2,4,0],[4,0,0]]}
                """, "solid");
        assertEquals(Set.of(new Point(0,0,0), new Point(0,1,0), new Point(1,1,0), new Point(1,2,0),
                new Point(2,2,0), new Point(3,1,0), new Point(3,2,0), new Point(4,0,0), new Point(4,1,0)), spline);
        String triangle = """
                {"type":"polygon","vertices":[[0,4,0],[2,4,0],[0,4,2]],"height":2}
                """;
        assertEquals(12, voxels(triangle, "solid").size());
        assertFalse(voxels(triangle, "solid").contains(new Point(2,4,2)));
    }

    @Test void rejectsUnboundedAndDegenerateRastersBeforeEnumeration() {
        for (String invalid : new String[]{
                "{\"type\":\"sphere\",\"center\":[30000000,0,0],\"radius\":1}",
                "{\"type\":\"polyline\",\"points\":[[-30000000,0,0],[30000000,0,0]]}",
                "{\"type\":\"polyline\",\"points\":[[0,0,0],[0,0,0]]}",
                "{\"type\":\"spline\",\"points\":[[0,0,0],[1,0,0],[0,0,0]]}",
                "{\"type\":\"spline\",\"points\":[[0,0,0],[1,1,0],[2,2,0]]}",
                "{\"type\":\"polygon\",\"vertices\":[[0,0,0],[2,0,2],[0,0,2],[2,0,0]],\"height\":1}",
                "{\"type\":\"polygon\",\"vertices\":[[0,1,0],[2,0,0],[0,0,2]],\"height\":1}"}) {
            assertThrows(IllegalArgumentException.class, () -> voxels(invalid, "solid"), invalid);
        }
        JsonObject sphere = parsePayload("{\"type\":\"sphere\",\"center\":[0,0,0],\"radius\":3}");
        assertThrows(IllegalArgumentException.class, () -> WorldEditGeometry.raster(sphere, "solid", 342, 10_000));
        assertThrows(IllegalArgumentException.class, () -> WorldEditGeometry.raster(sphere, "shell", 343, 2400));
    }
}
