package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

record WorldEditPlan(WorldEditPlan.Target world, List<WorldEditPlan.Step> steps, WorldEditPlan.Bounds bounds,
                     int visits, String digest, List<WorldEditClipboards.Clip> clips) {
    WorldEditPlan(Target world, List<Step> steps, Bounds bounds, int visits, String digest) {
        this(world, steps, bounds, visits, digest, List.of());
    }

    boolean copyOnly() { return steps.size() == 1 && steps.getFirst().copy(); }
    static final int MAX_AXIS = 64;
    static final int MAX_VOLUME = 32_768;
    static final int MAX_CHUNKS = 64;
    static final int MAX_STEPS = 8;
    static final int MAX_PAYLOAD_BYTES = 16_384;
    private static final int MAX_NODES = 128;
    private static final int MAX_WORK = 524_288;
    private static final Pattern BLOCK_ID = Pattern.compile("minecraft:[a-z0-9_]{1,63}");
    private static final Pattern PROPERTY = Pattern.compile("[a-z0-9_]{1,32}");
    // Phase 3 places simple building blocks. Live tile entities are also excluded as sources and destinations.
    private static final Pattern BUILDING = Pattern.compile(
            "(?:[a-z_]+_(?:concrete(?:_powder)?|wool|terracotta|stained_glass|planks|log|wood|slab|stairs|bricks)"
            + "|air|cave_air|void_air|stone|granite|diorite|andesite|dirt|grass_block|cobblestone|sand|gravel|glass|bricks|terracotta"
            + "|obsidian|bedrock|red_sand|sandstone|deepslate|netherrack|end_stone|basalt)");

    record Point(int x, int y, int z) {
        Point offset(int dx, int dy, int dz) { return new Point(x + dx, y + dy, z + dz); }
        JsonArray json() {
            var result = new JsonArray();
            result.add(x);
            result.add(y);
            result.add(z);
            return result;
        }
    }

    record Bounds(Point min, Point max) {
        boolean contains(Point p) {
            return p.x >= min.x && p.x <= max.x && p.y >= min.y && p.y <= max.y && p.z >= min.z && p.z <= max.z;
        }
        long volume() {
            return ((long) max.x - min.x + 1) * ((long) max.y - min.y + 1) * ((long) max.z - min.z + 1);
        }
        Point at(int index) {
            int xs = max.x - min.x + 1;
            int zs = max.z - min.z + 1;
            return min.offset(index % xs, index / (xs * zs), index / xs % zs);
        }
        Bounds merge(Bounds other) {
            return new Bounds(new Point(Math.min(min.x, other.min.x), Math.min(min.y, other.min.y), Math.min(min.z, other.min.z)),
                    new Point(Math.max(max.x, other.max.x), Math.max(max.y, other.max.y), Math.max(max.z, other.max.z)));
        }
        JsonObject json() {
            var result = new JsonObject();
            result.add("min", min.json());
            result.add("max", max.json());
            return result;
        }
        void check(World world, Set<Long> chunks) {
            if (min.y < world.getMinHeight() || max.y >= world.getMaxHeight()
                    || !insideBorder(world, min) || !insideBorder(world, max)) {
                throw invalid("Region is outside world height or border.");
            }
            for (int x = min.x >> 4; x <= max.x >> 4; x++) {
                for (int z = min.z >> 4; z <= max.z >> 4; z++) {
                    if (chunks.add(((long) x << 32) | (z & 0xffffffffL))) {
                        if (chunks.size() > MAX_CHUNKS) throw invalid("Plan exceeds the chunk limit.");
                        if (!world.isChunkLoaded(x, z)) throw invalid("All target chunks must already be loaded.");
                    }
                }
            }
        }
    }

    record Step(Bounds bounds, Mask mask, Brush pattern, boolean copy) {
        Step(Bounds bounds, Mask mask, Brush pattern) { this(bounds, mask, pattern, false); }
    }
    interface Target {
        UUID id();
        boolean loaded();
        void check(Bounds bounds, Set<Long> chunks);
        BlockData read(Point point);
    }

    record BukkitTarget(World world) implements Target {
        @Override public UUID id() { return world.getUID(); }
        @Override public boolean loaded() { return Bukkit.getWorld(id()) == world; }
        @Override public void check(Bounds bounds, Set<Long> chunks) { bounds.check(world, chunks); }
        @Override public BlockData read(Point point) {
            if (!loaded() || !world.isChunkLoaded(point.x >> 4, point.z >> 4)
                    || point.y < world.getMinHeight() || point.y >= world.getMaxHeight()
                    || !insideBorder(world, point)) return null;
            var block = world.getBlockAt(point.x, point.y, point.z);
            return block.getState(false) instanceof TileState ? null : block.getBlockData();
        }
    }

    record Sample(Target world, Bounds bounds) {
        BlockData read(Point p) {
            return bounds.contains(p) ? world.read(p) : null;
        }
    }

    @FunctionalInterface interface Mask { boolean test(Sample sample, Point point); }
    @FunctionalInterface interface Brush { BlockData get(Sample sample, Point point); }

    private record Palette(List<BlockData> blocks, int[] weights, int total) {
        BlockData at(int selected) {
            int index = 0;
            while (selected >= weights[index]) selected -= weights[index++];
            return blocks.get(index);
        }
        BlockData fraction(double fraction) { return at(Math.max(0, Math.min(total - 1, (int) (fraction * total)))); }
    }
    private static final class Budget {
        int nodes;
        int cost;
        void add(int depth, int units) {
            if (++nodes > MAX_NODES || depth > 8) throw invalid("Pattern or mask is too complex.");
            cost += units;
        }
    }

    static WorldEditPlan parse(JsonObject input, int maxVolume, Function<String, WorldEditClipboards.Clip> lookup) {
        fields(input, "world_id", "steps");
        String worldId = string(input, "world_id");
        if (!worldId.matches(WorldEditOperationRegistry.UUID_TEXT)) throw invalid("Use an explicit world UUID.");
        World world = Bukkit.getWorld(UUID.fromString(worldId));
        if (world == null) throw invalid("World is not loaded.");
        List<Step> steps = new ArrayList<>();
        List<WorldEditClipboards.Clip> clips = new ArrayList<>();
        Set<Long> chunks = new HashSet<>();
        Bounds all = null;
        long visits = 0;
        long work = 0;
        var requested = array(input.get("steps"), MAX_STEPS);
        for (var entry : requested) {
            var item = object(entry);
            String type = string(item, "type");
            if ("paste".equals(type)) {
                fields(item, "type", "clipboard_id", "destination", "rotation", "mirror", "ignore_air");
                String clipboardId = string(item, "clipboard_id");
                if (!WorldEditClipboards.validId(clipboardId)) throw invalid("Invalid clipboard ID.");
                var clip = lookup.apply(clipboardId);
                if (clip == null) throw invalid("Clipboard is expired or unavailable to this installation.");
                visits += clip.blocks().size().volume();
                work += 2L * clip.blocks().size().volume();
                if (visits > maxVolume || work > MAX_WORK) throw invalid("Paste exceeds the block visit or work limit.");
                var paste = WorldEditClipboards.paste(clip, point(item.get("destination"), 30_000_000),
                        integer(item.get("rotation"), 0, 270), string(item, "mirror"), bool(item.get("ignore_air")));
                paste.bounds().check(world, chunks);
                all = all == null ? paste.bounds() : all.merge(paste.bounds());
                steps.add(new Step(paste.bounds(), (sample, p) -> true, paste.brush()));
                clips.add(clip);
                continue;
            }
            if ("copy".equals(type)) {
                fields(item, "type", "bounds");
                if (requested.size() != 1) throw invalid("Copy must be the only step in its plan.");
                var bounds = bounds(item.get("bounds"));
                if (bounds.volume() > maxVolume) throw invalid("Copy exceeds the block visit limit.");
                bounds.check(world, chunks);
                return new WorldEditPlan(new BukkitTarget(world), List.of(new Step(bounds, null, null, true)),
                        bounds, (int) bounds.volume(), hash(input), List.of());
            }
            if ("set".equals(type)) fields(item, "type", "bounds", "pattern");
            else if ("replace".equals(type)) fields(item, "type", "bounds", "mask", "pattern");
            else throw invalid("Steps must use set, replace, copy or paste.");
            var bounds = bounds(item.get("bounds"));
            long volume = bounds.volume();
            visits += volume;
            if (visits > maxVolume) throw invalid("Plan exceeds the block visit limit.");
            bounds.check(world, chunks);
            all = all == null ? bounds : all.merge(bounds);
            var budget = new Budget();
            Mask mask = "set".equals(type) ? (sample, point) -> true : mask(object(item.get("mask")), budget, 0);
            Brush pattern = pattern(object(item.get("pattern")), budget, 0);
            work += volume * Math.max(1, budget.cost);
            if (work > MAX_WORK) throw invalid("Plan exceeds the pattern work limit.");
            steps.add(new Step(bounds, mask, pattern));
        }
        return new WorldEditPlan(new BukkitTarget(world), List.copyOf(steps), all, (int) visits, hash(input), List.copyOf(clips));
    }

    void checkLoaded() {
        if (!world.loaded()) throw invalid("Preview world was unloaded or replaced.");
        var chunks = new HashSet<Long>();
        for (var step : steps) world.check(step.bounds, chunks);
    }

    static boolean insideBorder(World world, Point p) {
        return world.getWorldBorder().isInside(new Location(world, p.x + 0.5, p.y, p.z + 0.5));
    }

    private static Bounds bounds(JsonElement value) {
        var region = object(value);
        fields(region, "min", "max");
        var min = point(region.get("min"), 30_000_000);
        var max = point(region.get("max"), 30_000_000);
        if (!axis(min.x, max.x) || !axis(min.y, max.y) || !axis(min.z, max.z)) {
            throw invalid("Cuboid coordinates must be ordered with each axis at most " + MAX_AXIS + " blocks.");
        }
        return new Bounds(min, max);
    }

    private static boolean axis(int min, int max) { return max >= min && (long) max - min < MAX_AXIS; }

    private static Point point(JsonElement value, int limit) {
        var coords = array(value, 3);
        if (coords.size() != 3) throw invalid("Coordinates require exactly three integers.");
        // JsonArray implements Iterable; iterate in coordinate order.
        var it = coords.iterator();
        return new Point(integer(it.next(), -limit, limit), integer(it.next(), -limit, limit),
                integer(it.next(), -limit, limit));
    }

    private static Mask mask(JsonObject node, Budget budget, int depth) {
        budget.add(depth, 1);
        return switch (string(node, "type")) {
            case "material" -> {
                fields(node, "type", "materials");
                Set<Material> materials = new HashSet<>();
                for (var item : array(node.get("materials"), 32)) materials.add(material(string(item)));
                yield (sample, point) -> {
                    var state = sample.read(point);
                    return state != null && materials.contains(state.getMaterial());
                };
            }
            case "air", "existing", "solid", "surface" -> {
                fields(node, "type");
                String type = string(node, "type");
                if (type.equals("surface")) budget.cost += 6;
                yield (sample, point) -> {
                    var state = sample.read(point);
                    if (state == null) return false;
                    return switch (type) {
                        case "air" -> state.getMaterial().isAir();
                        case "existing" -> !state.getMaterial().isAir();
                        case "solid" -> state.getMaterial().isSolid();
                        default -> surface(sample, point);
                    };
                };
            }
            case "y_range" -> {
                fields(node, "type", "min_y", "max_y");
                int min = integer(node.get("min_y"), -30_000_000, 30_000_000);
                int max = integer(node.get("max_y"), min, 30_000_000);
                yield (sample, point) -> point.y >= min && point.y <= max;
            }
            case "simplex_threshold" -> {
                fields(node, "type", "scale", "seed", "min", "max");
                int scale = integer(node.get("scale"), 1, 128);
                int seed = integer(node.get("seed"), Integer.MIN_VALUE, Integer.MAX_VALUE);
                int min = integer(node.get("min"), -1000, 1000);
                int max = integer(node.get("max"), min, 1000);
                budget.cost += 10;
                yield (sample, point) -> {
                    double noise = noise(point, scale, seed) * 1000;
                    return noise >= min && noise <= max;
                };
            }
            case "not" -> {
                fields(node, "type", "mask");
                var child = mask(object(node.get("mask")), budget, depth + 1);
                yield (sample, point) -> !child.test(sample, point);
            }
            case "all", "any" -> {
                fields(node, "type", "masks");
                boolean all = string(node, "type").equals("all");
                List<Mask> children = new ArrayList<>();
                for (var child : array(node.get("masks"), 8)) children.add(mask(object(child), budget, depth + 1));
                yield (sample, point) -> {
                    for (var child : children) if (child.test(sample, point) != all) return !all;
                    return all;
                };
            }
            default -> throw invalid("Unsupported mask type.");
        };
    }

    private static Brush pattern(JsonObject node, Budget budget, int depth) {
        budget.add(depth, 1);
        return switch (string(node, "type")) {
            case "block" -> {
                fields(node, "type", "block");
                var data = block(object(node.get("block")));
                yield (sample, point) -> data;
            }
            case "existing" -> {
                fields(node, "type");
                yield (sample, point) -> {
                    var data = sample.read(point);
                    return data != null && building(data.getMaterial()) ? data : null;
                };
            }
            case "weighted", "simplex", "linear_2d", "linear_3d" -> palettePattern(node, budget);
            case "conditional" -> {
                fields(node, "type", "mask", "then", "else");
                var condition = mask(object(node.get("mask")), budget, depth + 1);
                var yes = pattern(object(node.get("then")), budget, depth + 1);
                var no = pattern(object(node.get("else")), budget, depth + 1);
                yield (sample, point) -> (condition.test(sample, point) ? yes : no).get(sample, point);
            }
            case "offset", "spread", "surface_spread" -> transformPattern(node, budget, depth);
            default -> throw invalid("Unsupported pattern type.");
        };
    }

    private static Brush palettePattern(JsonObject node, Budget budget) {
        String type = string(node, "type");
        boolean simplex = type.equals("simplex");
        boolean random = simplex || type.equals("weighted");
        fields(node, simplex ? new String[]{"type", "entries", "scale", "seed"}
                : random ? new String[]{"type", "entries", "seed"} : new String[]{"type", "entries"});
        int scale = simplex ? integer(node.get("scale"), 1, 128) : 1;
        int seed = random ? integer(node.get("seed"), Integer.MIN_VALUE, Integer.MAX_VALUE) : 0;
        var entries = array(node.get("entries"), 16);
        var blocks = new ArrayList<BlockData>();
        int[] weights = new int[entries.size()];
        int sum = 0;
        for (var entry : entries) {
            var row = object(entry);
            fields(row, "block", "weight");
            int weight = integer(row.get("weight"), 1, 100);
            weights[blocks.size()] = weight;
            blocks.add(block(object(row.get("block"))));
            sum += weight;
        }
        budget.cost += simplex ? 10 : 2;
        var palette = new Palette(List.copyOf(blocks), weights, sum);
        return switch (type) {
            case "simplex" -> (sample, p) -> palette.fraction(
                    (noise(p, scale, seed) + 1) / 2);
            case "weighted" -> (sample, p) -> palette.at(Math.floorMod(WorldEditNoise.hash(p.x, p.y, p.z, seed), palette.total));
            case "linear_2d" -> (sample, p) -> palette.at(Math.floorMod(p.x + p.z, palette.total));
            default -> (sample, p) -> palette.at(Math.floorMod(p.x + p.y + p.z, palette.total));
        };
    }

    private static double noise(Point p, int scale, int seed) {
        return Math.clamp(WorldEditNoise.simplex(p.x / (double) scale, p.y / (double) scale, p.z / (double) scale, seed),
                -1.0, 1.0);
    }

    private static final List<Point> DIRECTIONS = List.of(new Point(1, 0, 0), new Point(-1, 0, 0),
            new Point(0, 1, 0), new Point(0, -1, 0), new Point(0, 0, 1), new Point(0, 0, -1));

    private static Brush transformPattern(JsonObject node, Budget budget, int depth) {
        String type = string(node, "type");
        if (type.equals("offset")) {
            fields(node, "type", "offset", "pattern");
            var offset = point(node.get("offset"), 8);
            var child = pattern(object(node.get("pattern")), budget, depth + 1);
            return (sample, p) -> sampleChild(sample, child, p.offset(offset.x, offset.y, offset.z));
        }
        fields(node, "type", "radius", "seed", "pattern");
        int radius = integer(node.get("radius"), 1, 4);
        int seed = integer(node.get("seed"), Integer.MIN_VALUE, Integer.MAX_VALUE);
        var child = pattern(object(node.get("pattern")), budget, depth + 1);
        if (type.equals("spread")) {
            budget.cost += 3;
            int width = 2 * radius + 1;
            return (sample, p) -> sampleChild(sample, child, p.offset(
                    Math.floorMod(WorldEditNoise.hash(p.x, p.y, p.z, seed), width) - radius,
                    Math.floorMod(WorldEditNoise.hash(p.x, p.y, p.z, seed + 1), width) - radius,
                    Math.floorMod(WorldEditNoise.hash(p.x, p.y, p.z, seed + 2), width) - radius));
        }
        budget.cost += 7 * radius;
        return (sample, p) -> {
            var current = p;
            for (int i = 0; i < radius; i++) {
                var direction = DIRECTIONS.get(Math.floorMod(WorldEditNoise.hash(current.x, current.y, current.z, seed + i), 6));
                var next = current.offset(direction.x, direction.y, direction.z);
                if (surface(sample, next)) current = next;
            }
            return child.get(sample, current);
        };
    }

    private static BlockData sampleChild(Sample sample, Brush child, Point p) {
        return sample.bounds.contains(p) ? child.get(sample, p) : null;
    }

    private static boolean surface(Sample sample, Point p) {
        var state = sample.read(p);
        if (state == null || !state.getMaterial().isSolid()) return false;
        for (var d : DIRECTIONS) {
            var neighbor = sample.read(p.offset(d.x, d.y, d.z));
            if (neighbor != null && neighbor.getMaterial().isAir()) return true;
        }
        return false;
    }

    private static BlockData block(JsonObject input) {
        if (input.has("properties")) fields(input, "id", "properties");
        else fields(input, "id");
        var id = string(input, "id");
        var material = material(id);
        if (!building(material)) throw invalid("Destination block is outside the supported building materials.");
        if (!input.has("properties")) return material.createBlockData();
        var properties = object(input.get("properties"));
        if (properties.size() > 12) throw invalid("Too many block state properties.");
        List<String> values = new ArrayList<>();
        properties.keySet().stream().sorted().forEach(key -> {
            var value = string(properties, key);
            if (!PROPERTY.matcher(key).matches() || !PROPERTY.matcher(value).matches()) {
                throw invalid("Invalid block state property.");
            }
            values.add(key + "=" + value);
        });
        try {
            return Bukkit.createBlockData(id + (values.isEmpty() ? "" : "[" + String.join(",", values) + "]"));
        } catch (IllegalArgumentException ex) {
            throw invalid("Unsupported block state properties for this material.");
        }
    }

    static boolean building(Material material) {
        String id = material.getKey().getKey();
        return BUILDING.matcher(id).matches();
    }

    private static Material material(String id) {
        if (!BLOCK_ID.matcher(id).matches()) throw invalid("Use a namespaced Minecraft block ID.");
        var material = Material.matchMaterial(id);
        if (material == null || !material.isBlock()) throw invalid("Unknown Minecraft block.");
        return material;
    }

    static JsonObject parsePayload(String payload) {
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) throw invalid("Plan request is too large.");
        try (var reader = new JsonReader(new StringReader(payload))) {
            reader.setStrictness(Strictness.STRICT);
            var parsed = object(read(reader, 0));
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalid("Unexpected data after JSON object.");
            return parsed;
        } catch (IOException | IllegalStateException e) {
            throw invalid("Invalid plan JSON.");
        }
    }

    private static JsonElement read(JsonReader reader, int depth) throws IOException {
        if (depth > 32) throw invalid("Plan JSON is too deeply nested.");
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                var obj = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (obj.has(name) || obj.size() >= 32) throw invalid("Duplicate or excessive plan fields.");
                    obj.add(name, read(reader, depth + 1));
                }
                reader.endObject();
                yield obj;
            }
            case BEGIN_ARRAY -> {
                var array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    if (array.size() >= 32) throw invalid("Plan array is too large.");
                    array.add(read(reader, depth + 1));
                }
                reader.endArray();
                yield array;
            }
            case STRING -> new JsonPrimitive(reader.nextString());
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NUMBER -> {
                String text = reader.nextString();
                if (!text.matches("0|-?[1-9][0-9]{0,9}")) throw invalid("Use canonical integers.");
                try { yield new JsonPrimitive(Integer.parseInt(text)); }
                catch (NumberFormatException e) { throw invalid("Integer outside supported range."); }
            }
            default -> throw invalid("Unexpected plan JSON value.");
        };
    }

    private static String hash(JsonObject parsed) {
        return WorldEditOperationAuth.digest(canonical(parsed).toString());
    }

    private static JsonElement canonical(JsonElement element) {
        if (element.isJsonObject()) {
            var result = new JsonObject();
            element.getAsJsonObject().entrySet().stream().sorted(Comparator.comparing(java.util.Map.Entry::getKey))
                    .forEach(entry -> result.add(entry.getKey(), canonical(entry.getValue())));
            return result;
        }
        if (element.isJsonArray()) {
            var result = new JsonArray();
            for (var item : element.getAsJsonArray()) result.add(canonical(item));
            return result;
        }
        return element;
    }

    static void fields(JsonObject input, String... names) {
        if (!input.keySet().equals(Set.of(names))) throw invalid("Unexpected or missing plan fields.");
    }
    static String string(JsonObject input, String key) { return string(input.get(key)); }
    private static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalid("Expected a text field.");
        }
        return value.getAsString();
    }
    static int integer(JsonElement value, int min, int max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw invalid("Expected an integer.");
        }
        int number = value.getAsInt();
        if (number < min || number > max) throw invalid("Integer outside supported range.");
        return number;
    }

    private static boolean bool(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw invalid("Expected a boolean.");
        }
        return value.getAsBoolean();
    }
    private static JsonObject object(JsonElement value) {
        if (value == null || !value.isJsonObject()) throw invalid("Expected a JSON object.");
        return value.getAsJsonObject();
    }
    private static JsonArray array(JsonElement value, int max) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().isEmpty() || value.getAsJsonArray().size() > max) {
            throw invalid("Expected a nonempty bounded array.");
        }
        return value.getAsJsonArray();
    }
    static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
