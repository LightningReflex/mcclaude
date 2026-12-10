package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.Plugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.mcclaude.plugin.handlers.WorldEditOperationRegistry.Evidence.*;
import static com.mcclaude.plugin.handlers.WorldEditPlan.*;

/** Main-thread coordinator. Only a claimed lease may enter the public edit adapter. */
final class WorldEditPlanService {
    static final int PREVIEW_LIMIT = 32;
    static final int PREVIEW_SECONDS = 120;
    static final int HISTORY_LIMIT = 16;
    static final int HISTORY_BLOCKS = 65_536;
    static final int BATCH = 64;
    static final int DEFAULT_TIMEOUT = 30_000;
    static final int MAX_TIMEOUT = 120_000;

    private record Preview(String owner, WorldEditPlan plan, Plugin backend, long policy, long expires) {}
    private record Change(Point point, String before, String after) {}
    private record Candidate(Point point, String before, BlockData target) {}
    private record History(String owner, World world, String action, String digest,
                           List<Change> changes, long captured) {}

    private final McClaudePlugin plugin;
    private final WorldEditOperationRegistry registry;
    private final Map<String, Preview> previews = new HashMap<>();
    private final Map<String, History> history = new LinkedHashMap<>();
    private volatile Set<String> historyIds = Set.of();
    private final Map<UUID, Job> jobs = new LinkedHashMap<>();
    private final Set<UUID> uncertainWorlds = new java.util.HashSet<>();
    private int historyBlocks;

    WorldEditPlanService(McClaudePlugin plugin, WorldEditOperationRegistry registry) {
        this.plugin = plugin;
        this.registry = registry;
    }

    int maxVolume() { return Math.min(MAX_VOLUME, plugin.getWorldEditMaxOperationVolume()); }

    JsonObject handle(String owner, String type, JsonObject input) {
        try {
            if (type.equals(WorldEditOperations.PREVIEW)) return preview(owner, input);
            return admit(owner, type, input);
        } catch (IllegalArgumentException ex) {
            return ToolResponse.error("worldedit_plan_invalid", ex.getMessage());
        } catch (RuntimeException | LinkageError ex) {
            return ToolResponse.error("worldedit_backend_unavailable", "Could not verify the editor or target world.");
        }
    }

    private JsonObject preview(String owner, JsonObject input) {
        var access = access();
        if (!access.canEdit()) return unavailable(access);
        cleanup();
        if (previews.size() >= PREVIEW_LIMIT) return busy();
        WorldEditPlan plan = parse(input, maxVolume());
        String id = registry.epoch() + "." + UUID.randomUUID();
        previews.put(id, new Preview(owner, plan, access.backend(), plugin.getWorldEditPolicyRevision(),
                System.nanoTime() + Duration.ofSeconds(PREVIEW_SECONDS).toNanos()));
        var result = success();
        result.addProperty("plan_id", id);
        result.addProperty("world_id", plan.world().getUID().toString());
        result.add("bounds", plan.bounds().json());
        result.addProperty("max_block_visits", plan.visits());
        result.addProperty("world_snapshot", false);
        result.addProperty("expires_in_seconds", PREVIEW_SECONDS);
        result.addProperty("history_available", false);
        result.addProperty("history", "bounded_verified_changes_only");
        return result;
    }

    private JsonObject admit(String owner, String type, JsonObject input) {
        boolean execute = type.equals(WorldEditOperations.EXECUTE);
        String refField = execute ? "plan_id" : "operation_id";
        fields(input, refField, "idempotency_key", "timeout_ms");
        String ref = string(input, refField);
        String key = string(input, "idempotency_key");
        int timeoutMs = integer(input.get("timeout_ms"), 250, MAX_TIMEOUT);
        if (!WorldEditOperationRegistry.validId(ref) || !key.matches(WorldEditOperationRegistry.UUID_TEXT)) {
            throw invalid("Use a valid reference and idempotency UUID.");
        }
        if (!ref.startsWith(registry.epoch() + ".")) {
            return ToolResponse.error("worldedit_operation_epoch_unavailable", "The reference belongs to another server lifetime.");
        }
        var timeout = Duration.ofMillis(timeoutMs);
        String reference = type + ":" + ref;
        var retry = registry.retry(owner, key, reference, timeout);
        if (retry != null) return admission(retry);

        cleanup();
        var access = access();
        if (!access.canEdit()) return unavailable(access);
        WorldEditPlan plan = null;
        History prior = null;
        World world;
        String digest;
        if (execute) {
            var preview = previews.get(ref);
            if (preview == null || !preview.owner.equals(owner)) {
                return ToolResponse.error("worldedit_plan_not_found", "Preview is unavailable for this installation.");
            }
            if (preview.backend != access.backend() || preview.policy != plugin.getWorldEditPolicyRevision()) {
                return ToolResponse.error("worldedit_preview_stale", "Editor prerequisites changed. Preview the plan again.");
            }
            plan = preview.plan;
            if (plan.visits() > maxVolume()) throw invalid("Plan exceeds the current block visit limit.");
            plan.checkLoaded();
            world = plan.world();
            digest = plan.digest();
        } else {
            prior = history.get(ref);
            if (prior == null || !prior.owner.equals(owner)
                    || (type.equals(WorldEditOperations.REDO) != prior.action.equals(WorldEditOperations.UNDO))) {
                return ToolResponse.error("worldedit_history_unavailable", "No eligible retained history exists for this installation.");
            }
            world = prior.world;
            if (prior.changes.size() > maxVolume()) throw invalid("History exceeds the current block visit limit.");
            if (Bukkit.getWorld(world.getUID()) != world) throw invalid("History world was unloaded or replaced.");
            digest = prior.digest;
        }
        UUID worldId = world.getUID();
        if (uncertainWorlds.contains(worldId)) {
            return ToolResponse.error("worldedit_quiescence_unknown", "A prior session could not be verified closed. Restart before editing this world.");
        }
        if (jobs.containsKey(worldId)) return busy();
        long policy = plugin.getWorldEditPolicyRevision();
        var admitted = registry.admit(owner, key,
                WorldEditOperationAuth.digest(reference + "\n" + worldId + "\n" + policy + "\n" + digest),
                reference, timeout, plugin.getWorldEditMaxConcurrentOperations());
        if (admitted.lease() != null) {
            jobs.put(worldId, new Job(owner, type, ref, admitted, world, access.backend(), policy, plan, prior));
        }
        return admission(admitted);
    }

    private JsonObject admission(WorldEditOperationRegistry.Admission admission) {
        if (admission.error() != null) {
            return ToolResponse.error(admission.error(), "The operation could not be admitted with this idempotency key.");
        }
        return WorldEditOperations.result(new WorldEditOperationRegistry.Lookup(admission.operation(), null),
                historyAvailable(admission.operation().operationId()));
    }

    boolean historyAvailable(String id) { return historyIds.contains(id); }

    void tick() {
        cleanup();
        var iterator = jobs.values().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().advance()) iterator.remove();
        }
    }

    void shutdown() {
        for (var job : jobs.values()) {
            if (job.claimed) job.finish(STOPPED, "plugin_disabled");
        }
        jobs.clear();
        previews.clear();
        history.clear();
        historyIds = Set.of();
        historyBlocks = 0;
    }

    private void cleanup() {
        long now = System.nanoTime();
        previews.values().removeIf(preview -> now - preview.expires >= 0);
        var iterator = history.values().iterator();
        boolean changed = false;
        while (iterator.hasNext()) {
            var record = iterator.next();
            if (now - record.captured >= WorldEditOperationRegistry.RETENTION.toNanos()) {
                historyBlocks -= record.changes.size();
                iterator.remove();
                changed = true;
            }
        }
        if (changed) historyIds = Set.copyOf(history.keySet());
    }

    private void retain(String id, History record) {
        // Expiration and history pressure can make undo unavailable independently of status retention.
        while (history.size() >= HISTORY_LIMIT || historyBlocks + record.changes.size() > HISTORY_BLOCKS) {
            var iterator = history.values().iterator();
            historyBlocks -= iterator.next().changes.size();
            iterator.remove();
        }
        history.put(id, record);
        historyBlocks += record.changes.size();
        historyIds = Set.copyOf(history.keySet());
    }

    private WorldEditAccess access() { return WorldEditAccess.inspect(plugin, plugin.getWorldEditInventory()); }

    private static JsonObject unavailable(WorldEditAccess access) {
        return ToolResponse.error(access.editUnavailableReason(),
                "A verified WorldEdit backend is required.");
    }

    private static JsonObject busy() { return ToolResponse.error("worldedit_operation_busy", "WorldEdit capacity is occupied."); }
    private static JsonObject success() {
        var response = new JsonObject();
        response.addProperty("success", true);
        return response;
    }

    private final class Job {
        final String owner;
        final String action;
        final String referenceId;
        final WorldEditOperationRegistry.Lease lease;
        final String id;
        final World world;
        final Plugin backend;
        final long policy;
        final WorldEditPlan plan;
        final History inverse;
        final MessageDigest historyDigest = WorldEditOperationAuth.newDigest();
        final Map<Point, Change> changes = new LinkedHashMap<>();
        int step;
        int cursor;
        int preflight;
        boolean claimed;
        boolean historyVerified = true;

        Job(String owner, String action, String referenceId, WorldEditOperationRegistry.Admission admission, World world,
            Plugin backend, long policy, WorldEditPlan plan, History inverse) {
            this.owner = owner;
            this.action = action;
            this.referenceId = referenceId;
            this.lease = admission.lease();
            this.id = admission.operation().operationId();
            this.world = world;
            this.backend = backend;
            this.policy = policy;
            this.plan = plan;
            this.inverse = inverse;
        }

        boolean advance() {
            if (!claimed) {
                if (!lease.claim()) return true;
                claimed = true;
            }
            if (lease.stopRequested()) return finish(STOPPED, "stop_requested");
            try {
                var access = access();
                if (!access.canEdit() || access.backend() != backend || plugin.getWorldEditPolicyRevision() != policy
                        || Bukkit.getWorld(world.getUID()) != world) {
                    return finish(FAILED, "prerequisites_changed");
                }
                if (inverse != null && preflight < inverse.changes.size()) {
                    int end = Math.min(preflight + BATCH, inverse.changes.size());
                    while (preflight < end) verifyExpected(inverse.changes.get(preflight++));
                    return false;
                }
                var candidates = new ArrayList<Candidate>(BATCH);
                boolean done = plan != null ? collectPlan(candidates) : collectInverse(candidates);
                if (lease.stopRequested()) return finish(STOPPED, "stop_requested");
                if (!candidates.isEmpty() && !apply(access.adapter(), candidates)) return true;
                return done && finish(COMPLETED, null);
            } catch (HistoryConflict ex) {
                return finish(FAILED, "history_conflict");
            } catch (RuntimeException | LinkageError ex) {
                return finish(FAILED, "world_or_backend_unavailable");
            }
        }

        private boolean collectPlan(List<Candidate> candidates) {
            plan.checkLoaded();
            var current = plan.steps().get(step);
            var bounds = current.bounds();
            var sample = new Sample(world, bounds);
            int end = (int) Math.min(cursor + BATCH, bounds.volume());
            while (cursor < end) {
                var point = bounds.at(cursor++);
                var before = sample.read(point);
                if (before == null || !current.mask().test(sample, point)) continue;
                var target = current.pattern().get(sample, point);
                if (target != null && !before.equals(target)) {
                    candidates.add(new Candidate(point, before.getAsString(), target));
                }
            }
            if (cursor >= bounds.volume()) {
                step++;
                cursor = 0;
            }
            return step >= plan.steps().size();
        }

        private boolean collectInverse(List<Candidate> candidates) {
            int end = Math.min(cursor + BATCH, inverse.changes.size());
            while (cursor < end) {
                var change = inverse.changes.get(cursor++);
                verifyExpected(change);
                candidates.add(new Candidate(change.point, change.after, Bukkit.createBlockData(change.before)));
            }
            return cursor >= inverse.changes.size();
        }

        private void verifyExpected(Change change) {
            var data = read(change.point);
            if (data == null || !data.getAsString().equals(change.after)) throw new HistoryConflict();
        }

        private BlockData read(Point point) {
            if (!world.isChunkLoaded(point.x() >> 4, point.z() >> 4)
                    || point.y() < world.getMinHeight() || point.y() >= world.getMaxHeight()
                    || !insideBorder(world, point)) return null;
            var block = world.getBlockAt(point.x(), point.y(), point.z());
            return block.getState(false) instanceof TileState ? null : block.getBlockData();
        }

        private boolean apply(WorldEditAdapter adapter, List<Candidate> candidates) {
            var session = adapter.begin(world, candidates.size());
            int attempted = 0;
            boolean placementFailed = false;
            try {
                for (var row : candidates) {
                    var point = row.point;
                    var now = read(point);
                    if (now == null || !now.getAsString().equals(row.before)) {
                        placementFailed = true;
                        break;
                    }
                    attempted++;
                    if (!session.setBlock(BlockVector3.at(point.x(), point.y(), point.z()), BukkitAdapter.adapt(row.target))) {
                        placementFailed = true;
                        break;
                    }
                }
            } catch (Exception | LinkageError e) {
                placementFailed = true;
            } finally {
                try {
                    session.close();
                } catch (RuntimeException | LinkageError e) {
                    historyVerified = false;
                    uncertainWorlds.add(world.getUID());
                    lease.markUncertain("session_close_unconfirmed");
                }
            }
            if (uncertainWorlds.contains(world.getUID())) return false;
            try {
                for (int i = 0; i < attempted; i++) {
                    var row = candidates.get(i);
                    var after = read(row.point);
                    if (after == null) {
                        historyVerified = false;
                        continue;
                    }
                    String actual = after.getAsString();
                    if (actual.equals(row.before)) {
                        placementFailed = true;
                    } else if (actual.equals(row.target.getAsString())) {
                        remember(row, actual);
                    } else {
                        historyVerified = false;
                    }
                }
            } catch (RuntimeException | LinkageError ex) {
                historyVerified = false;
            }
            if (!historyVerified || placementFailed) {
                finish(FAILED, historyVerified ? "placement_failed" : "changes_unverified");
                return false;
            }
            return true;
        }

        private void remember(Candidate row, String actual) {
            var first = changes.get(row.point);
            String before = first == null ? row.before : first.before;
            if (first != null && !first.after.equals(row.before)) historyVerified = false;
            if (before.equals(actual)) changes.remove(row.point);
            else changes.put(row.point, new Change(row.point, before, actual));
            String evidence = row.point.x() + "," + row.point.y() + "," + row.point.z()
                    + "\n" + row.before + "\n" + actual + "\n";
            historyDigest.update(evidence.getBytes(StandardCharsets.UTF_8));
        }

        boolean finish(WorldEditOperationRegistry.Evidence evidence, String detail) {
            if (inverse != null && (!changes.isEmpty() || !historyVerified)) {
                var removed = history.remove(referenceId);
                if (removed != null) historyBlocks -= removed.changes.size();
                historyIds = Set.copyOf(history.keySet());
            }
            if (historyVerified && !changes.isEmpty()) {
                String digest = HexFormat.of().formatHex(historyDigest.digest());
                retain(id, new History(owner, world, action, digest, List.copyOf(changes.values()), System.nanoTime()));
            }
            lease.settle(evidence, historyVerified ? changes.size() : -1, detail);
            return true;
        }
    }

    private static final class HistoryConflict extends RuntimeException {}
}
