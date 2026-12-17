package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** Immutable snapshots and reservations shared by the main thread and schematic I/O settlement. */
final class WorldEditClipboards {
    static final int CAPACITY = 16;
    static final int MAX_OWNER = 4;
    static final int CELL_BUDGET = 65_536;
    static final int PALETTE_LIMIT = 256;
    static final int TRANSFORM_BUDGET = 4096;
    static final Duration LIFETIME = Duration.ofMinutes(5);

    record Dimensions(int width, int height, int length) {
        Dimensions {
            if (width < 1 || height < 1 || length < 1 || width > MAX_AXIS || height > MAX_AXIS || length > MAX_AXIS
                    || (long) width * height * length > MAX_VOLUME) {
                throw invalid("Clipboard dimensions exceed the supported bounds.");
            }
        }
        int volume() { return width * height * length; }
        static Dimensions of(Bounds bounds) {
            return new Dimensions(bounds.max().x() - bounds.min().x() + 1,
                    bounds.max().y() - bounds.min().y() + 1, bounds.max().z() - bounds.min().z() + 1);
        }
        int index(int x, int y, int z) { return x + z * width + y * width * length; }
        JsonArray json() { return new Point(width, height, length).json(); }
    }

    record Blocks(Dimensions size, List<String> palette, List<Integer> indices) {
        Blocks {
            palette = List.copyOf(palette);
            indices = List.copyOf(indices);
            int paletteSize = palette.size();
            if (paletteSize == 0 || paletteSize > PALETTE_LIMIT || indices.size() != size.volume()
                    || indices.stream().anyMatch(i -> i < 0 || i >= paletteSize)) {
                throw invalid("Clipboard palette or block data is out of bounds.");
            }
            if (new java.util.HashSet<>(indices).size() != paletteSize) {
                throw invalid("Clipboard palettes must describe exactly the occupied index set.");
            }
        }
    }

    static final class Builder {
        private final Dimensions dims;
        private final Map<String, Integer> ids = new LinkedHashMap<>();
        private final List<Integer> indices = new ArrayList<>();

        Builder(Dimensions dims) { this.dims = dims; }

        void add(BlockData block) {
            if (block == null || !building(block.getMaterial())) {
                throw invalid("Clipboard region contains an unsupported or unreadable block.");
            }
            String state = block.getAsString();
            Integer index = ids.get(state);
            if (index == null) {
                if (ids.size() >= PALETTE_LIMIT) throw invalid("Clipboard palette exceeds the limit.");
                index = ids.size();
                ids.put(state, index);
            }
            indices.add(index);
        }

        Blocks build() { return new Blocks(dims, List.copyOf(ids.keySet()), indices); }
    }

    record Clip(String id, String owner, Blocks blocks, long expires, String schematic) {}
    record Paste(Bounds bounds, Brush brush) {}

    private final String epoch;
    private final LongSupplier clock;
    private final Map<String, Clip> clips = new LinkedHashMap<>();
    private final Map<String, Integer> pins = new HashMap<>();
    private int cells;
    private int transforms;

    WorldEditClipboards(String epoch, LongSupplier clock) {
        this.epoch = epoch;
        this.clock = clock;
    }

    final class Budget implements AutoCloseable {
        private int reservedCells;
        private int reservedTransforms;
        private boolean closed;

        private Budget(int cells, int transforms) {
            this.reservedCells = cells;
            this.reservedTransforms = transforms;
        }

        @Override public void close() {
            synchronized (WorldEditClipboards.this) {
                if (closed) return;
                closed = true;
                cells -= reservedCells;
                transforms -= reservedTransforms;
                reservedCells = 0;
                reservedTransforms = 0;
            }
        }
    }

    final class Pin implements AutoCloseable {
        private final Clip clip;
        private boolean closed;

        private Pin(Clip clip) { this.clip = clip; }

        @Override public void close() {
            synchronized (WorldEditClipboards.this) {
                if (closed) return;
                closed = true;
                int remaining = pins.get(clip.id()) - 1;
                if (remaining == 0) {
                    pins.remove(clip.id());
                    if (!clips.containsKey(clip.id())) cells -= clip.blocks().size().volume();
                } else pins.put(clip.id(), remaining);
            }
        }
    }

    synchronized Budget reserve(int cellsRequested, int transformRequested) {
        sweep();
        if (cellsRequested < 0 || transformRequested < 0 || cellsRequested > CELL_BUDGET - cells
                || transformRequested > TRANSFORM_BUDGET - transforms) return null;
        cells += cellsRequested;
        transforms += transformRequested;
        return new Budget(cellsRequested, transformRequested);
    }

    synchronized Pin pin(Clip clip) {
        sweep();
        if (clips.get(clip.id()) != clip) return null;
        pins.merge(clip.id(), 1, Integer::sum);
        return new Pin(clip);
    }

    synchronized Clip publish(String owner, Blocks blocks, String schematic, Budget budget) {
        sweep();
        int volume = blocks.size().volume();
        if (budget.closed || budget.reservedCells < volume || clips.size() >= CAPACITY
                || clips.values().stream().filter(clip -> clip.owner().equals(owner)).count() >= MAX_OWNER) {
            return null;
        }
        String id = epoch + "." + UUID.randomUUID();
        var clip = new Clip(id, owner, blocks, clock.getAsLong() + LIFETIME.toNanos(), schematic);
        clips.put(id, clip);
        budget.reservedCells -= volume; // Transfer the charge to the live snapshot.
        return clip;
    }

    synchronized int chargedCells() { return cells; }
    synchronized int chargedTransforms() { return transforms; }

    synchronized Clip owned(String owner, String id) {
        sweep();
        var clip = clips.get(id);
        return clip != null && clip.owner().equals(owner) ? clip : null;
    }

    synchronized boolean availableForPreview(Clip clip, long now) {
        return clips.get(clip.id()) == clip && now - clip.expires() < 0;
    }

    synchronized JsonArray list(String owner) {
        sweep();
        var result = new JsonArray();
        for (var clip : clips.values()) {
            if (clip.owner().equals(owner)) {
                var meta = new JsonObject();
                meta.addProperty("clipboard_id", clip.id());
                meta.add("dimensions", clip.blocks().size().json());
                meta.addProperty("volume", clip.blocks().size().volume());
                meta.addProperty("schematic", clip.schematic());
                meta.addProperty("expires_in_ms", Math.max(0, (clip.expires() - clock.getAsLong()) / 1_000_000));
                result.add(meta);
            }
        }
        return result;
    }

    synchronized void sweep() {
        long now = clock.getAsLong();
        var iterator = clips.values().iterator();
        while (iterator.hasNext()) {
            var clip = iterator.next();
            if (now - clip.expires() >= 0) {
                if (!pins.containsKey(clip.id())) cells -= clip.blocks().size().volume();
                iterator.remove();
            }
        }
    }

    synchronized void clear() {
        for (var clip : clips.values()) {
            if (!pins.containsKey(clip.id())) cells -= clip.blocks().size().volume();
        }
        clips.clear();
    }

    static boolean validId(String id) { return WorldEditOperationRegistry.validId(id); }

    static List<BlockData> validatePalette(List<String> states) {
        var result = new ArrayList<BlockData>(states.size());
        for (String state : states) {
            if (!state.matches("minecraft:[a-z0-9_]{1,63}(?:\\[[a-z0-9_=,]{1,384}\\])?")) {
                throw invalid("Schematic block state is unsupported.");
            }
            var data = Bukkit.createBlockData(state);
            if (!building(data.getMaterial())) throw invalid("Schematic contains an unsupported building material.");
            result.add(data);
        }
        return result;
    }

    static Paste paste(Clip clip, Point destination, int rotation, String mirror, boolean ignoreAir) {
        var size = clip.blocks().size();
        StructureRotation blockRotation = switch (rotation) {
            case 0 -> StructureRotation.NONE;
            case 90 -> StructureRotation.CLOCKWISE_90;
            case 180 -> StructureRotation.CLOCKWISE_180;
            case 270 -> StructureRotation.COUNTERCLOCKWISE_90;
            default -> throw invalid("Rotation must be 0, 90, 180 or 270 degrees.");
        };
        Mirror blockMirror = switch (mirror) {
            case "none" -> Mirror.NONE;
            case "x" -> Mirror.FRONT_BACK;
            case "z" -> Mirror.LEFT_RIGHT;
            default -> throw invalid("Mirror must be none, x or z.");
        };
        var palette = validatePalette(clip.blocks().palette());
        for (var data : palette) {
            data.mirror(blockMirror);
            data.rotate(blockRotation);
        }
        boolean quarter = rotation == 90 || rotation == 270;
        int dx = quarter ? size.length() : size.width();
        int dz = quarter ? size.width() : size.length();
        var end = destination.offset(dx - 1, size.height() - 1, dz - 1);
        if (end.x() > 30_000_000 || end.z() > 30_000_000) throw invalid("Translated bounds exceed coordinate limits.");
        var bounds = new Bounds(destination, end);
        Brush brush = (sample, point) -> {
            int x = point.x() - destination.x();
            int y = point.y() - destination.y();
            int z = point.z() - destination.z();
            int sx = switch (rotation) { case 90 -> z; case 180 -> size.width() - 1 - x;
                case 270 -> size.width() - 1 - z; default -> x; };
            int sz = switch (rotation) { case 90 -> size.length() - 1 - x; case 180 -> size.length() - 1 - z;
                case 270 -> x; default -> z; };
            if (mirror.equals("x")) sx = size.width() - 1 - sx;
            if (mirror.equals("z")) sz = size.length() - 1 - sz;
            var data = palette.get(clip.blocks().indices().get(size.index(sx, y, sz)));
            return ignoreAir && data.getMaterial().isAir() ? null : data;
        };
        return new Paste(bounds, brush);
    }
}
