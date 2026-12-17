package com.mcclaude.plugin.worldedit;

import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Fence;
import org.bukkit.block.data.type.Gate;
import org.bukkit.block.data.type.GlassPane;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.Wall;

import java.util.List;
import java.util.regex.Pattern;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static org.bukkit.block.BlockFace.*;

/** Explicit connection states for verified neighborhoods. Unknown neighbors preserve the prior state. */
final class WorldEditConnectivity {
    static final List<String> FAMILIES = List.of("stairs", "fences", "panes", "walls", "gates");
    static final int READS_PER_CELL = 10;
    private static final List<BlockFace> HORIZONTAL = List.of(NORTH, EAST, SOUTH, WEST);
    private static final Pattern FULL = Pattern.compile("stone|cobblestone|deepslate|bricks|dirt|bedrock|obsidian|"
            + "[a-z_]+_(?:concrete|planks|wool|terracotta|log|wood|bricks)|snow_block");

    private WorldEditConnectivity() {}

    static boolean multipart(BlockData state) { return state instanceof Door || state instanceof Bed; }

    static BlockData resolve(Sample sample, Point point, BlockData existing, List<String> families) {
        if (existing instanceof Stairs stairs && families.contains("stairs")) return stairs(sample, point, stairs);
        if (existing instanceof Gate gate && families.contains("gates")) return gate(sample, point, gate);
        if (!(existing instanceof Fence && families.contains("fences"))
                && !(existing instanceof GlassPane && families.contains("panes"))
                && !(existing instanceof Wall && families.contains("walls"))) return null;

        if (existing instanceof Wall && !air(sample.read(point.offset(0, 1, 0)))) return null;
        var sides = new boolean[HORIZONTAL.size()];
        for (int i = 0; i < sides.length; i++) {
            var face = HORIZONTAL.get(i);
            var neighbor = sample.read(offset(point, face));
            if (!known(neighbor)) return null;
            sides[i] = connects(existing, neighbor, face);
        }
        var edited = existing.clone();
        if (edited instanceof Wall wall) {
            for (int i = 0; i < sides.length; i++) wall.setHeight(HORIZONTAL.get(i), sides[i] ? Wall.Height.LOW : Wall.Height.NONE);
            boolean straight = sides[0] && sides[2] && !sides[1] && !sides[3]
                    || sides[1] && sides[3] && !sides[0] && !sides[2];
            wall.setUp(!straight);
        } else if (edited instanceof org.bukkit.block.data.MultipleFacing multiple) {
            for (int i = 0; i < sides.length; i++) multiple.setFace(HORIZONTAL.get(i), sides[i]);
        }
        return edited;
    }

    private static boolean known(BlockData state) {
        return state != null && (air(state) || full(state) || state instanceof Fence || state instanceof GlassPane
                || state instanceof Gate || state instanceof Wall);
    }

    private static boolean connects(BlockData state, BlockData neighbor, BlockFace face) {
        if (full(neighbor)) return true;
        if (state instanceof GlassPane) return neighbor instanceof GlassPane;
        if (neighbor instanceof Gate gate) return perpendicular(gate.getFacing(), face);
        if (state instanceof Wall) return neighbor instanceof Wall || neighbor instanceof GlassPane;
        return neighbor instanceof Fence && (state.getMaterial() == org.bukkit.Material.NETHER_BRICK_FENCE)
                == (neighbor.getMaterial() == org.bukkit.Material.NETHER_BRICK_FENCE);
    }

    private static BlockData gate(Sample sample, Point point, Gate gate) {
        BlockFace side = counterclockwise(gate.getFacing());
        var left = sample.read(offset(point, side));
        var right = sample.read(offset(point, side.getOppositeFace()));
        if (left == null || right == null) return null;
        var result = (Gate) gate.clone();
        result.setInWall(left instanceof Wall || right instanceof Wall);
        return result;
    }

    private static BlockData stairs(Sample sample, Point point, Stairs stair) {
        BlockFace facing = stair.getFacing();
        var front = sample.read(offset(point, facing));
        var rear = sample.read(offset(point, facing.getOppositeFace()));
        if (front == null || rear == null) return null;
        var result = (Stairs) stair.clone();
        result.setShape(Stairs.Shape.STRAIGHT);
        if (corner(stair, front)) {
            BlockFace turn = ((Stairs) front).getFacing();
            var flank = sample.read(offset(point, turn.getOppositeFace()));
            if (flank == null) return null;
            if (!aligned(stair, flank)) {
                result.setShape(turn == counterclockwise(facing) ? Stairs.Shape.OUTER_LEFT : Stairs.Shape.OUTER_RIGHT);
                return result;
            }
        }
        if (corner(stair, rear)) {
            BlockFace turn = ((Stairs) rear).getFacing();
            var flank = sample.read(offset(point, turn));
            if (flank == null) return null;
            if (!aligned(stair, flank)) {
                result.setShape(turn == counterclockwise(facing) ? Stairs.Shape.INNER_LEFT : Stairs.Shape.INNER_RIGHT);
            }
        }
        return result;
    }

    private static boolean corner(Stairs stair, BlockData neighbor) {
        return neighbor instanceof Stairs other && stair.getHalf() == other.getHalf()
                && perpendicular(stair.getFacing(), other.getFacing());
    }

    private static boolean aligned(Stairs stair, BlockData neighbor) {
        return neighbor instanceof Stairs other && stair.getHalf() == other.getHalf() && stair.getFacing() == other.getFacing();
    }

    static boolean air(BlockData state) { return state != null && state.getMaterial().isAir(); }
    static boolean full(BlockData state) { return state != null && fullPath(state.getMaterial().getKey().getKey()); }
    static boolean fullPath(String path) { return FULL.matcher(path).matches(); }

    static Point offset(Point p, BlockFace face) { return p.offset(face.getModX(), face.getModY(), face.getModZ()); }

    private static boolean perpendicular(BlockFace a, BlockFace b) { return a.getModX() * b.getModX() + a.getModZ() * b.getModZ() == 0; }

    private static BlockFace counterclockwise(BlockFace facing) {
        return HORIZONTAL.get((HORIZONTAL.indexOf(facing) + 3) % 4);
    }
}
