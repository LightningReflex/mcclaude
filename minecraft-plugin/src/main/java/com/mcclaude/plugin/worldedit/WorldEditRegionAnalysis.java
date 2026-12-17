package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.ToolResponse;
import org.bukkit.Bukkit;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** At most one read-only analysis per server. Capture compact observations in bounded main-thread slices. */
final class WorldEditRegionAnalysis {
    static final int MAX_SAMPLES = 256;
    static final int MAX_READS = 32_768;
    static final int MAX_HEIGHT = 128;
    static final int MAX_SPACING = 32;
    static final int HISTOGRAM_LIMIT = 32;
    static final int BATCH = 256;
    static final int DEADLINE_SECONDS = 12;

    record Grid(Bounds bounds, int spacing, int columnsX, int columnsZ, int height) {
        int samples() { return columnsX * columnsZ; }
        int maxReads() { return samples() * height; }
        Point at(int column, int y) {
            return new Point(bounds.min().x() + column % columnsX * spacing, y,
                    bounds.min().z() + column / columnsX * spacing);
        }

        static Grid of(Bounds bounds, int spacing) {
            validateBounds(bounds, MAX_TILED_AXIS);
            int height = bounds.max().y() - bounds.min().y() + 1;
            if (spacing < 1 || spacing > MAX_SPACING) throw invalid("Sample spacing must be 1–32 blocks.");
            int xs = (bounds.max().x() - bounds.min().x()) / spacing + 1;
            int zs = (bounds.max().z() - bounds.min().z()) / spacing + 1;
            if ((long) xs * zs > MAX_SAMPLES || (long) xs * zs * height > MAX_READS) {
                throw invalid("Analysis exceeds the sample budget. Increase spacing or reduce the bounds.");
            }
            return new Grid(bounds, spacing, xs, zs, height);
        }
    }

    record SurfaceMaterial(String id, boolean buildingMaterial) {
        static final SurfaceMaterial AIR = new SurfaceMaterial(null, false);
    }

    private record Column(int y, SurfaceMaterial material) {}

    static final class Capture {
        private final Grid grid;
        private final Column[] columns;
        private int index;
        private int y;
        private int reads;

        Capture(Grid grid) {
            this.grid = grid;
            columns = new Column[grid.samples()];
            y = grid.bounds.max().y();
        }

        boolean advance(Function<Point, SurfaceMaterial> read, int batch, BooleanSupplier stopped) {
            for (int i = 0; i < batch && index < columns.length && !stopped.getAsBoolean(); i++) {
                var type = read.apply(grid.at(index, y));
                if (type == null) throw invalid("Analysis location became unavailable.");
                reads++;
                if (type.id != null) {
                    columns[index++] = new Column(y, type);
                    y = grid.bounds.max().y();
                } else if (y == grid.bounds.min().y()) {
                    index++;
                    y = grid.bounds.max().y();
                } else {
                    y--;
                }
            }
            return index == columns.length;
        }

        JsonObject result() {
            if (index != columns.length) throw new IllegalStateException("Analysis is incomplete.");
            var result = new JsonObject();
            result.addProperty("success", true);
            result.add("read_bounds", grid.bounds.json());
            result.add("last_sample_xz", pair(grid.at(columns.length - 1, 0).x(), grid.at(columns.length - 1, 0).z()));
            result.add("dimensions_xz", pair(grid.columnsX, grid.columnsZ));
            result.addProperty("spacing_blocks", grid.spacing);
            result.addProperty("height_units", "absolute_block_y");
            result.addProperty("sampled_columns", columns.length);
            result.addProperty("block_reads", reads);
            result.addProperty("max_block_reads", grid.maxReads());
            result.addProperty("world_snapshot", false);
            result.addProperty("observation", "bounded_non_atomic_surface_samples");
            result.addProperty("sampling_order", "x_fastest_then_z");
            result.addProperty("sparse_sampling", grid.spacing > 1);
            var heightmap = new JsonArray();
            var counts = new HashMap<String, Integer>();
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, nonAir = 0, unsupported = 0;
            long sum = 0;
            for (Column column : columns) {
                if (column == null) {
                    heightmap.add(JsonNull.INSTANCE);
                    continue;
                }
                heightmap.add(column.y);
                nonAir++;
                if (!column.material.buildingMaterial) unsupported++;
                min = Math.min(min, column.y);
                max = Math.max(max, column.y);
                sum += column.y;
                counts.merge(column.material.id, 1, Integer::sum);
            }
            result.add("heightmap", heightmap);
            var stats = new JsonObject();
            stats.addProperty("air_only_columns", columns.length - nonAir);
            stats.addProperty("non_air_columns", nonAir);
            stats.addProperty("outside_building_materials_columns", unsupported);
            stats.addProperty("min_y", nonAir == 0 ? null : min);
            stats.addProperty("max_y", nonAir == 0 ? null : max);
            stats.addProperty("mean_y", nonAir == 0 ? null : sum / (double) nonAir);
            stats.addProperty("relief_blocks", nonAir == 0 ? null : max - min);
            result.add("surface", stats);
            var entries = counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                    .thenComparing(Map.Entry.comparingByKey())).limit(HISTOGRAM_LIMIT).toList();
            var histogram = new JsonObject();
            for (var entry : entries) histogram.addProperty(entry.getKey(), entry.getValue());
            result.add("surface_material_histogram", histogram);
            result.addProperty("other_material_columns", nonAir - entries.stream().mapToInt(Map.Entry::getValue).sum());
            result.addProperty("histogram_truncated", counts.size() > HISTOGRAM_LIMIT);
            return result;
        }

        private static JsonArray pair(int a, int b) {
            var result = new JsonArray();
            result.add(a);
            result.add(b);
            return result;
        }
    }

    /** Cancellation and completion compete for the same ticket. The capture itself stays on Bukkit's thread. */
    static final class Requests {
        static final class Ticket {
            private final Object connection;
            private final String id;
            private volatile boolean stopped;

            private Ticket(Object connection, String id) {
                this.connection = connection;
                this.id = id;
            }

            boolean stopped() { return stopped; }
        }

        private Ticket active;
        private boolean closed;

        synchronized Ticket reserve(Object connection, String id) {
            if (closed || active != null) return null;
            active = new Ticket(connection, id);
            return active;
        }

        synchronized void cancel(Object connection, String id) {
            if (active != null && active.connection == connection && active.id.equals(id)) stop();
        }

        synchronized void retire(Object connection) {
            if (active != null && active.connection == connection) stop();
        }

        synchronized boolean complete(Ticket ticket) {
            if (active != ticket || ticket.stopped) return false;
            active = null;
            return true;
        }

        synchronized void discardStopped() {
            if (active != null && active.stopped) active = null;
        }

        synchronized void close() {
            closed = true;
            stop();
            active = null;
        }

        private void stop() {
            if (active != null) active.stopped = true;
        }
    }

    private record Request(Requests.Ticket ticket, BukkitTarget target, Bounds bounds, Object backend, long policy, long deadline,
                           Capture capture, Consumer<JsonObject> reply, int chunks) {}

    private final McClaudePlugin plugin;
    private final Requests requests = new Requests();
    private Request pending;

    WorldEditRegionAnalysis(McClaudePlugin plugin) { this.plugin = plugin; }

    void submit(Object connection, String id, JsonObject input, Consumer<JsonObject> reply) {
        var ticket = requests.reserve(connection, id);
        if (ticket == null) {
            reply.accept(ToolResponse.error("worldedit_analysis_busy", "One region analysis is already running on this server."));
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> start(ticket, input, reply));
        } catch (RuntimeException ex) {
            respond(ticket, reply, ToolResponse.error("worldedit_analysis_unavailable", "Could not schedule region analysis."));
        }
    }

    void cancel(Object connection, String id) { requests.cancel(connection, id); }

    void retire(Object connection) { requests.retire(connection); }

    private void start(Requests.Ticket ticket, JsonObject input, Consumer<JsonObject> reply) {
        discardStopped();
        if (ticket.stopped()) return;
        try {
            fields(input, "world_id", "bounds", "spacing");
            String id = string(input, "world_id");
            if (!id.matches(WorldEditOperationRegistry.UUID_TEXT)) throw invalid("Use an explicit world UUID.");
            var world = Bukkit.getWorld(UUID.fromString(id));
            if (world == null) throw invalid("World is not loaded.");
            var backend = WorldEditAccess.inspect(plugin, plugin.getWorldEditInventory());
            if (!backend.canEdit()) {
                respond(ticket, reply, ToolResponse.error(backend.editUnavailableReason(), "A verified WorldEdit backend is required."));
                return;
            }
            var grid = Grid.of(rawBounds(input.get("bounds")), integer(input.get("spacing"), 1, MAX_SPACING));
            var target = new BukkitTarget(world);
            var chunks = new HashSet<Long>();
            target.check(grid.bounds, chunks);
            if (ticket.stopped()) return;
            pending = new Request(ticket, target, grid.bounds, backend.backend(), plugin.getWorldEditPolicyRevision(),
                    System.nanoTime() + Duration.ofSeconds(DEADLINE_SECONDS).toNanos(),
                    new Capture(grid), reply, chunks.size());
        } catch (IllegalArgumentException ex) {
            respond(ticket, reply, ToolResponse.error("worldedit_analysis_invalid", ex.getMessage()));
        } catch (RuntimeException | LinkageError ex) {
            respond(ticket, reply, ToolResponse.error("worldedit_analysis_unavailable", "Could not verify the analysis prerequisites."));
        }
    }

    void tick() {
        discardStopped();
        var job = pending;
        if (job == null) return;
        if (System.nanoTime() - job.deadline >= 0) {
            finish(job, ToolResponse.error("worldedit_analysis_timeout", "Read deadline expired. No samples were returned."));
            return;
        }
        JsonObject result;
        try {
            var editor = WorldEditAccess.inspect(plugin, plugin.getWorldEditInventory());
            if (!editor.canEdit() || editor.backend() != job.backend || plugin.getWorldEditPolicyRevision() != job.policy
                    || !job.target.loaded()) throw invalid("Analysis prerequisites changed.");
            job.target.check(job.bounds, new HashSet<>());
            if (!job.capture.advance(p -> {
                var material = job.target.observedMaterial(p);
                return material.isAir() ? SurfaceMaterial.AIR : new SurfaceMaterial(material.getKey().toString(), building(material));
            }, BATCH, job.ticket::stopped)) {
                discardStopped();
                return;
            }
            if (job.ticket.stopped()) {
                discardStopped();
                return;
            }
            result = job.capture.result();
            result.addProperty("world_id", job.target.id().toString());
            result.addProperty("chunk_count", job.chunks);
        } catch (RuntimeException | LinkageError ex) {
            result = ToolResponse.error("worldedit_analysis_invalidated", "World, chunks or policy changed. No samples were returned.");
        }
        finish(job, result);
    }

    void shutdown() {
        requests.close();
        pending = null;
    }

    private void discardStopped() {
        if (pending != null && pending.ticket.stopped()) pending = null;
        requests.discardStopped();
    }

    private void finish(Request job, JsonObject result) {
        if (pending == job) pending = null;
        respond(job.ticket, job.reply, result);
    }

    private void respond(Requests.Ticket ticket, Consumer<JsonObject> reply, JsonObject result) {
        if (requests.complete(ticket)) reply.accept(result);
    }
}
