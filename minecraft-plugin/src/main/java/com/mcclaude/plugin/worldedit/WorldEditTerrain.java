package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import org.bukkit.block.data.BlockData;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** Freezes the generated surface before placing any tile. All coordinates are absolute block coordinates. */
final class WorldEditTerrain {
    static final int MAX_AXIS = 128;
    static final int MAX_HEIGHT = 64;
    static final int MAX_COLUMNS = 4096;
    static final int MAX_PLAN_COLUMNS = 8192;
    static final int MAX_VISITS = 65_536;
    static final int BULK_COLUMNS = 16_384;
    static final int BULK_VISITS = 262_144;
    static final int BULK_WORK = 8_388_608;
    static final int MAX_WORK = 2_097_152;
    static final int MAX_SMOOTH = 3;
    static final int MAX_LAYERS = 8;
    static final int TILE = 32;
    static final List<String> PROFILES = List.of("plain", "ridge", "valley");
    static final List<String> MODES = List.of("raise", "carve", "cut_and_fill");

    record Settings(Bounds bounds, int seed, int scale, int base, int amplitude, int octaves,
                    int persistence, int lacunarity, int falloff, int smooth, String profile, boolean queued) {
        int width() { return bounds.max().x() - bounds.min().x() + 1; }
        int length() { return bounds.max().z() - bounds.min().z() + 1; }
        int columns() { return width() * length(); }
        int margin() { return queued && falloff == 0 ? smooth + 1 : 0; }
        int fieldWork() { return (width() + 2 * margin()) * (length() + 2 * margin()) * (16 * octaves + 6 * smooth + 6); }
    }

    static final class Surface {
        private final Settings settings;
        private final int[] heights;
        private final int[] slopes;

        private Surface(Settings settings, int[] heights, int[] slopes) {
            this.settings = settings;
            this.heights = heights;
            this.slopes = slopes;
        }

        int height(Point p) { return heights[index(p)]; }
        int slope(Point p) { return slopes[index(p)]; }

        private int index(Point p) {
            return (p.z() - settings.bounds.min().z()) * settings.width() + p.x() - settings.bounds.min().x();
        }
    }

    record Range(int min, int max) {
        boolean contains(int n) { return min <= n && n <= max; }
    }
    record Layer(Range depth, Range height, Range slope, Brush brush) {
        boolean matches(int d, int h, int s) { return depth.contains(d) && height.contains(h) && slope.contains(s); }
    }
    static final class Stage {
        private final Bounds bounds;
        Stage(Bounds bounds) { this.bounds = bounds; }
        Bounds bounds() { return bounds; }
    }

    private WorldEditTerrain() {}

    static int visitLimit(int ordinary) { return visitLimit(ordinary, false); }
    static int visitLimit(int ordinary, boolean queued) {
        return queued && ordinary == WorldEditPlan.MAX_VOLUME ? BULK_VISITS : Math.min(MAX_VISITS, 2 * ordinary);
    }

    static Settings settings(JsonObject terrain, Bounds bounds, int planSeed) {
        return settings(terrain, bounds, planSeed, false);
    }

    static Settings settings(JsonObject terrain, Bounds bounds, int planSeed, boolean queued) {
        fields(terrain, "seed", "scale", "base_height", "amplitude", "octaves", "persistence_milli",
                "lacunarity_milli", "falloff", "smooth", "profile");
        validateBounds(bounds, MAX_AXIS);
        if (bounds.max().y() - bounds.min().y() >= MAX_HEIGHT) throw invalid("Terrain is limited to 64 vertical cells.");
        var result = new Settings(bounds,
                integer(terrain.get("seed"), Integer.MIN_VALUE, Integer.MAX_VALUE) ^ planSeed,
                integer(terrain.get("scale"), 1, 512),
                integer(terrain.get("base_height"), bounds.min().y(), bounds.max().y()),
                integer(terrain.get("amplitude"), 0, 64),
                integer(terrain.get("octaves"), 1, 6),
                integer(terrain.get("persistence_milli"), 0, 1000),
                integer(terrain.get("lacunarity_milli"), 1000, 3000),
                integer(terrain.get("falloff"), 0, 32),
                integer(terrain.get("smooth"), 0, MAX_SMOOTH), string(terrain, "profile"), queued);
        if (!PROFILES.contains(result.profile)) throw invalid("Unsupported terrain profile.");
        if (result.columns() > (queued ? BULK_COLUMNS : MAX_COLUMNS)) throw invalid("Terrain stage exceeds the column limit.");
        double highFrequency = 1.0 / result.scale;
        for (int octave = 1; octave < result.octaves; octave++) highFrequency *= result.lacunarity / 1000.0;
        double farthest = Math.max(Math.max(Math.abs(bounds.min().x()), Math.abs(bounds.max().x())),
                Math.max(Math.abs(bounds.min().z()), Math.abs(bounds.max().z())));
        // The reused simplex implementation uses integer lattice coordinates and an integer lattice sum.
        if (farthest * highFrequency > 250_000_000) throw invalid("Terrain octave lattice exceeds the supported coordinate range.");
        return result;
    }

    static Surface generate(Settings settings) {
        // The extra ring is synthetic noise only. Never read or edit beyond the signed world bounds.
        int margin = settings.margin();
        int width = settings.width() + 2 * margin, length = settings.length() + 2 * margin;
        double[] elevation = new double[width * length];
        for (int z = 0; z < length; z++) {
            for (int x = 0; x < width; x++) {
                var p = settings.bounds.min().offset(x - margin, 0, z - margin);
                double signal = fractal(settings, p.x(), p.z());
                elevation[z * width + x] = switch (settings.profile) {
                    case "ridge" -> 1 - Math.abs(signal);
                    case "valley" -> Math.abs(signal) - 1;
                    default -> signal;
                };
            }
        }
        if (settings.smooth > 0) elevation = smooth(elevation, width, length, settings.smooth);
        var heights = new int[elevation.length];
        var slopes = new int[elevation.length];
        for (int z = 0; z < length; z++) {
            for (int x = 0; x < width; x++) {
                int edge = Math.min(Math.min(x, width - x - 1), Math.min(z, length - z - 1));
                double weight = settings.falloff == 0 ? 1 : Math.min(1, edge / (double) settings.falloff);
                int h = (int) Math.floor(settings.base + settings.amplitude * weight * elevation[z * width + x] + 0.5);
                heights[z * width + x] = Math.clamp(h, settings.bounds.min().y(), settings.bounds.max().y());
            }
        }
        for (int z = 0; z < length; z++) {
            for (int x = 0; x < width; x++) {
                int h = heights[z * width + x];
                int west = heights[index(x - 1, z, width, length)];
                int east = heights[index(x + 1, z, width, length)];
                int north = heights[index(x, z - 1, width, length)];
                int south = heights[index(x, z + 1, width, length)];
                slopes[z * width + x] = Math.max(Math.max(Math.abs(h - west), Math.abs(h - east)),
                        Math.max(Math.abs(h - north), Math.abs(h - south)));
            }
        }
        if (margin == 0) return new Surface(settings, heights, slopes);
        return new Surface(settings, crop(heights, settings, width), crop(slopes, settings, width));
    }

    private static int[] crop(int[] padded, Settings settings, int stride) {
        var result = new int[settings.columns()];
        for (int z = 0; z < settings.length(); z++) {
            System.arraycopy(padded, (z + settings.margin()) * stride + settings.margin(),
                    result, z * settings.width(), settings.width());
        }
        return result;
    }

    private static double fractal(Settings settings, int x, int z) {
        double weight = 1, frequency = 1.0 / settings.scale, total = 0, sum = 0;
        for (int i = 0; i < settings.octaves; i++) {
            double noise = WorldEditNoise.simplex(x * frequency, 0, z * frequency,
                    settings.seed + i * 0x9e3779b9); // Intentional 32-bit seed mixing, as in the pattern engine.
            sum += weight * Math.clamp(noise, -1.0, 1.0);
            total += weight;
            weight *= settings.persistence / 1000.0;
            frequency *= settings.lacunarity / 1000.0;
        }
        return Math.clamp(sum / total, -1.0, 1.0);
    }

    private static double[] smooth(double[] values, int width, int length, int passes) {
        var next = new double[values.length];
        for (int pass = 0; pass < passes; pass++) {
            for (int z = 0; z < length; z++) {
                for (int x = 0; x < width; x++) {
                    int center = z * width + x;
                    next[center] = (values[center] + values[index(x - 1, z, width, length)]
                            + values[index(x + 1, z, width, length)] + values[index(x, z - 1, width, length)]
                            + values[index(x, z + 1, width, length)]) / 5;
                }
            }
            var old = values;
            values = next;
            next = old;
        }
        return values;
    }

    private static int index(int x, int z, int width, int length) {
        return Math.clamp(z, 0, length - 1) * width + Math.clamp(x, 0, width - 1);
    }

    /** Complete each column from its surface down before exposing adjacent soil to random ticks. */
    static Point columnPoint(Bounds bounds, int index) {
        int height = bounds.max().y() - bounds.min().y() + 1;
        int width = bounds.max().x() - bounds.min().x() + 1;
        int column = index / height;
        return bounds.min().offset(column % width, height - 1 - index % height, column / width);
    }

    static List<Bounds> tiles(Bounds bounds) {
        var tiles = new ArrayList<Bounds>();
        for (int z = bounds.min().z(); z <= bounds.max().z(); z += TILE) {
            for (int x = bounds.min().x(); x <= bounds.max().x(); x += TILE) {
                tiles.add(new Bounds(new Point(x, bounds.min().y(), z),
                        new Point(Math.min(bounds.max().x(), x + TILE - 1), bounds.max().y(),
                                Math.min(bounds.max().z(), z + TILE - 1))));
            }
        }
        return tiles;
    }

    static Brush paint(Surface surface, String mode, List<Layer> layers, Brush foundation, BlockData air) {
        List<Layer> ordered = List.copyOf(layers);
        return (sample, p) -> {
            int height = surface.height(p);
            if (p.y() > height) return mode.equals("raise") ? null : air;
            if (mode.equals("carve") || mode.equals("raise") && !WorldEditConnectivity.air(sample.read(p))) return null;
            int depth = height - p.y();
            int slope = surface.slope(p);
            for (var layer : ordered) if (layer.matches(depth, height, slope)) return layer.brush().get(sample, p);
            return foundation.get(sample, p);
        };
    }

    /** One cooperative capture per terrain stage, shared by every tile. */
    static final class Snapshot implements Target {
        private final Target world;
        private final Bounds bounds;
        private final BlockData[] blocks;
        private int captured;

        Snapshot(Target world, Bounds bounds) {
            if (bounds.volume() > BULK_VISITS) throw invalid("Terrain snapshot exceeds its cell budget.");
            this.world = world;
            this.bounds = bounds;
            blocks = new BlockData[Math.toIntExact(bounds.volume())];
        }

        boolean capture(int batch) {
            int end = Math.min(captured + batch, blocks.length);
            while (captured < end) {
                var block = world.read(bounds.at(captured));
                blocks[captured++] = block == null ? null : block.clone();
            }
            return captured == blocks.length;
        }

        @Override public java.util.UUID id() { return world.id(); }
        @Override public boolean loaded() { return world.loaded(); }
        @Override public void check(Bounds area, Set<Long> chunks) { world.check(area, chunks); }
        @Override public BlockData read(Point p) {
            if (captured != blocks.length || !bounds.contains(p)) return null;
            return blocks[bounds.index(p)];
        }
    }
}
