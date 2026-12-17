package com.mcclaude.plugin.worldedit;

import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Stairs;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static org.bukkit.block.BlockFace.*;
import static org.bukkit.block.data.type.Stairs.Shape.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditConnectivityTest {
    @Test void recognizeSolidPostsWithoutTreatingPartialBlocksAsFullFaces() {
        for (String id : List.of("spruce_log", "stripped_oak_wood", "stone_bricks", "snow_block")) {
            assertTrue(WorldEditConnectivity.fullPath(id), id);
        }
        for (String id : List.of("snow", "spruce_fence_gate", "stone_brick_wall", "oak_slab", "oak_stairs")) {
            assertFalse(WorldEditConnectivity.fullPath(id), id);
        }
    }


    private static final Point CENTER = new Point(2, 100, 2);
    private static final BlockData OTHER = (BlockData) Proxy.newProxyInstance(BlockData.class.getClassLoader(),
            new Class<?>[]{BlockData.class}, (proxy, method, args) -> { throw new UnsupportedOperationException(); });

    @Test void stairsUseBothTurnsAndIgnoreNeighborsOnTheOtherHalf() {
        var stairs = stairs(NORTH, Bisected.Half.BOTTOM, STRAIGHT);
        var world = new Fixture();
        assertEquals(STRAIGHT, shape(world, stairs));
        Point front = CENTER.offset(0, 0, -1), rear = CENTER.offset(0, 0, 1);
        world.blocks.put(front, stairs(WEST, Bisected.Half.BOTTOM, STRAIGHT));
        assertEquals(OUTER_LEFT, shape(world, stairs));
        world.blocks.put(front, stairs(EAST, Bisected.Half.BOTTOM, STRAIGHT));
        assertEquals(OUTER_RIGHT, shape(world, stairs));
        world.blocks.put(front, stairs(EAST, Bisected.Half.TOP, STRAIGHT));
        world.blocks.put(rear, stairs(WEST, Bisected.Half.BOTTOM, STRAIGHT));
        assertEquals(INNER_LEFT, shape(world, stairs));
        world.blocks.put(rear, stairs(EAST, Bisected.Half.BOTTOM, STRAIGHT));
        assertEquals(INNER_RIGHT, shape(world, stairs));
        world.blocks.put(CENTER.offset(1, 0, 0), stairs(NORTH, Bisected.Half.BOTTOM, STRAIGHT));
        assertEquals(STRAIGHT, shape(world, stairs));
        world.blocks.put(front, null);
        assertNull(resolve(world, stairs));
        assertEquals(STRAIGHT, stairs.getShape());
    }

    private static Stairs.Shape shape(Fixture world, Stairs original) {
        return ((Stairs) resolve(world, original)).getShape();
    }

    private static BlockData resolve(Fixture world, Stairs original) {
        var area = new Bounds(CENTER, CENTER).grow(2, 0, 1);
        return WorldEditConnectivity.resolve(new Sample(world, area), CENTER, original, List.of("stairs"));
    }

    private static Stairs stairs(BlockFace facing, Bisected.Half half, Stairs.Shape initial) {
        var shape = new java.util.concurrent.atomic.AtomicReference<>(initial);
        return (Stairs) Proxy.newProxyInstance(Stairs.class.getClassLoader(), new Class<?>[]{Stairs.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFacing" -> facing;
                    case "getHalf" -> half;
                    case "getShape" -> shape.get();
                    case "setShape" -> { shape.set((Stairs.Shape) args[0]); yield null; }
                    case "clone" -> stairs(facing, half, shape.get());
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class Fixture implements Target {
        final Map<Point, BlockData> blocks = new HashMap<>();
        @Override public UUID id() { throw new UnsupportedOperationException(); }
        @Override public boolean loaded() { return true; }
        @Override public void check(Bounds bounds, Set<Long> chunks) { throw new UnsupportedOperationException(); }
        @Override public BlockData read(Point point) { return blocks.getOrDefault(point, OTHER); }
    }
}
