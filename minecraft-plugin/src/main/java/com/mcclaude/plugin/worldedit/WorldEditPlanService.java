package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.ToolResponse;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import org.bukkit.Bukkit;
import org.bukkit.block.data.BlockData;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Function;

import static com.mcclaude.plugin.worldedit.WorldEditOperationRegistry.Evidence.*;
import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** Main-thread coordinator. Only a claimed lease may enter the public edit adapter. */
final class WorldEditPlanService {
    static final int PREVIEW_LIMIT = 32;
    static final int PREVIEW_SECONDS = 120;
    static final int HISTORY_LIMIT = 20;
    static final int HISTORY_BLOCKS = WorldEditTerrain.BULK_VISITS;
    static final Duration HISTORY_RETENTION = Duration.ofMinutes(30);
    static final int BATCH = 64;
    static final int DEFAULT_TIMEOUT = 30_000;
    static final int MAX_TIMEOUT = 120_000;

    private record Preview(String owner, WorldEditPlan plan, PlanResources resources, Object backend, long policy, long expires) {}
    private record RetiredPreview(String owner, String reason, long expires) {}
    private static final class PlanResources {
        private final WorldEditClipboards.Budget transforms;
        private final List<WorldEditClipboards.Pin> pins = new ArrayList<>();
        private int references = 1;

        PlanResources(WorldEditClipboards.Budget transforms) { this.transforms = transforms; }
        void retain() { references++; }
        void release() {
            if (--references != 0) return;
            pins.forEach(WorldEditClipboards.Pin::close);
            transforms.close();
        }
    }
    private record Change(Point point, String before, String after) {}
    record Candidate(Point point, String before, BlockData target) {}
    private record History(String owner, Target world, String action, String digest,
                           List<Change> changes, long captured, boolean terrain, Bounds bounds) {}
    record ViewFrame(Target world, Bounds bounds) {}

    ViewFrame viewFrame(String owner, String id) {
        var record = history.get(id);
        return record != null && record.owner.equals(owner) && historyAvailable(id)
                ? new ViewFrame(record.world, record.bounds) : null;
    }

    interface Session extends AutoCloseable {
        boolean set(Point point, BlockData target) throws Exception;
        @Override void close();
    }

    @FunctionalInterface interface Editor { Session begin(Target world, int maxBlocks); }
    record Receipt(int attempted, boolean failed) {}
    @FunctionalInterface interface Queue {
        CompletableFuture<Receipt> submit(Target world, List<Candidate> rows, BooleanSupplier cancelled);
    }
    record Backend(Object identity, Editor editor, String unavailableReason, Queue queue) {
        Backend(Object identity, Editor editor, String unavailableReason) {
            this(identity, editor, unavailableReason, null);
        }
    }
    interface Environment {
        Backend backend();
        default void stopQueue() {}
        long policy();
        int maxVolume();
        int maxConcurrent();
        WorldEditPlan prepare(JsonObject input, int maxVolume, Function<String, WorldEditClipboards.Clip> clips);
        BlockData blockData(String canonical);
    }

    private record BukkitEnvironment(McClaudePlugin plugin, ExecutorService worker) implements Environment {
        BukkitEnvironment(McClaudePlugin plugin) {
            this(plugin, Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("McClaude-FAWE").factory()));
        }
        @Override public void stopQueue() { worker.shutdown(); }
        @Override public Backend backend() {
            var access = WorldEditAccess.inspect(plugin, plugin.getWorldEditInventory());
            return new Backend(access.backend(), access.canEdit() ? (world, maxBlocks) -> {
                var session = access.adapter().begin(((BukkitTarget) world).world(), maxBlocks);
                return new Session() {
                    @Override public boolean set(Point point, BlockData target) throws Exception {
                        return session.setBlock(BlockVector3.at(point.x(), point.y(), point.z()), BukkitAdapter.adapt(target));
                    }
                    @Override public void close() { session.close(); }
                };
            } : null, access.editUnavailableReason(),
                    access.adapter() instanceof FaweAdapter
                            ? (target, rows, cancel) -> FaweQueue.submit(worker, target, rows, cancel) : null);
        }
        @Override public long policy() { return plugin.getWorldEditPolicyRevision(); }
        @Override public int maxVolume() { return plugin.getWorldEditMaxOperationVolume(); }
        @Override public int maxConcurrent() { return plugin.getWorldEditMaxConcurrentOperations(); }
        @Override public WorldEditPlan prepare(JsonObject input, int maxVolume, Function<String, WorldEditClipboards.Clip> clips) {
            return parse(input, maxVolume, clips, backend().queue != null);
        }
        @Override public BlockData blockData(String canonical) { return Bukkit.createBlockData(canonical); }
    }

    private final Environment environment;
    private final LongSupplier clock;
    private final WorldEditOperationRegistry registry;
    final WorldEditClipboards clipboards;
    private final LinkedHashMap<String, Preview> previews = new LinkedHashMap<>();
    private final LinkedHashMap<String, RetiredPreview> retiredPreviews = new LinkedHashMap<>();
    private final Map<String, History> history = new LinkedHashMap<>();
    private volatile Map<String, Long> historyExpirations = Map.of();
    private final Map<UUID, Job> jobs = new LinkedHashMap<>();
    private int historyBlocks;
    private boolean ticking;
    private boolean stopping;

    WorldEditPlanService(McClaudePlugin plugin, WorldEditOperationRegistry registry) {
        this(new BukkitEnvironment(plugin), registry, System::nanoTime);
    }

    WorldEditPlanService(Environment environment, WorldEditOperationRegistry registry, LongSupplier clock) {
        this.environment = environment;
        this.registry = registry;
        this.clock = clock;
        this.clipboards = new WorldEditClipboards(registry.epoch(), clock);
    }

    int maxVolume() { return Math.min(MAX_VOLUME, environment.maxVolume()); }

    JsonObject handle(String owner, String type, JsonObject input) {
        if (stopping) return ToolResponse.error("worldedit_backend_unavailable", "The edit service is stopping.");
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
        var access = currentBackend();
        cleanup(access);
        if (access == null || access.editor == null) return unavailable(access);
        if (previews.size() >= PREVIEW_LIMIT) return busy();
        long policy = environment.policy();
        int pasteSteps = 0;
        if (input.has("steps") && input.get("steps").isJsonArray()) {
            for (var entry : input.getAsJsonArray("steps")) {
                if (!entry.isJsonObject()) continue;
                var step = entry.getAsJsonObject();
                String type = WorldEditOperationAuth.string(step, "type");
                if ("paste".equals(type)) pasteSteps++;
                if ("repeat".equals(type)) pasteSteps += integer(step.get("count"), 2, MAX_REPEAT);
            }
        }
        var transformBudget = clipboards.reserve(0, pasteSteps * WorldEditClipboards.PALETTE_LIMIT);
        if (transformBudget == null) return busy();
        var resources = new PlanResources(transformBudget);
        boolean stored = false;
        try {
            var plan = environment.prepare(input, maxVolume(), clipboardId -> {
                var clip = clipboards.owned(owner, clipboardId);
                var pin = clip == null ? null : clipboards.pin(clip);
                if (pin == null) return null;
                resources.pins.add(pin);
                return clip;
            });
            String id = registry.epoch() + "." + UUID.randomUUID();
            var result = success();
            result.addProperty("plan_id", id);
            result.addProperty("world_id", plan.world().id().toString());
            result.add("bounds", plan.bounds().json());
            result.addProperty("max_block_visits", plan.visits());
            result.add("read_bounds", plan.readBounds().json());
            result.addProperty("chunk_count", plan.chunkCount());
            result.addProperty("max_work_units", plan.work());
            result.addProperty("max_write_attempts", plan.steps().stream().mapToInt(Step::maxWrites).sum());
            result.addProperty("max_snapshot_reads", plan.steps().stream().map(Step::terrain)
                    .filter(java.util.Objects::nonNull).distinct().mapToLong(stage -> stage.bounds().volume()).sum());
            result.addProperty("undo_if_verified", !plan.copyOnly());
            var stages = new com.google.gson.JsonArray();
            for (var step : plan.steps()) {
                var stage = new JsonObject();
                stage.addProperty("type", step.type());
                stage.add("bounds", step.bounds().json());
                stage.addProperty("max_write_attempts", step.maxWrites());
                stages.add(stage);
            }
            result.add("steps", stages);
            result.addProperty("world_snapshot", false);
            result.addProperty("expires_in_seconds", PREVIEW_SECONDS);
            result.addProperty("history_available", false);
            result.addProperty("history", plan.copyOnly() ? "copy_read_only" : "bounded_verified_changes_only");
            previews.put(id, new Preview(owner, plan, resources, access.identity, policy,
                    clock.getAsLong() + Duration.ofSeconds(PREVIEW_SECONDS).toNanos()));
            stored = true;
            return result;
        } finally {
            if (!stored) resources.release();
        }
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

        var access = currentBackend();
        cleanup(access);
        Preview preview = null;
        WorldEditPlan plan = null;
        PlanResources resources = null;
        History prior = null;
        Target world;
        String digest;
        if (execute) {
            preview = previews.get(ref);
            if (preview == null || !preview.owner.equals(owner)) {
                var retired = retiredPreviews.get(ref);
                if ((access == null || access.editor == null) && (retired == null || !retired.owner.equals(owner))) {
                    return unavailable(access);
                }
                return unavailablePreview(owner, ref);
            }
            plan = preview.plan;
            resources = preview.resources;
            try {
                plan.checkLoaded();
            } catch (RuntimeException | LinkageError ex) {
                retirePreview(ref, preview, "worldedit_preview_stale");
                return unavailablePreview(owner, ref);
            }
            world = plan.world();
            digest = plan.digest();
        } else {
            if (access == null || access.editor == null) return unavailable(access);
            prior = history.get(ref);
            if (prior == null || !prior.owner.equals(owner)
                    || (type.equals(WorldEditOperations.REDO) != prior.action.equals(WorldEditOperations.UNDO))) {
                return ToolResponse.error("worldedit_history_unavailable", "No eligible retained history exists for this installation.");
            }
            world = prior.world;
            int limit = prior.terrain ? WorldEditTerrain.visitLimit(maxVolume(), access.queue != null) : maxVolume();
            if (prior.changes.size() > limit) throw invalid("History exceeds the current block visit limit.");
            if (!world.loaded()) throw invalid("History world was unloaded or replaced.");
            digest = prior.digest;
        }
        int historyCapacity = plan == null ? prior.changes.size() : plan.steps().stream().mapToInt(Step::maxWrites).sum();
        boolean advanced = plan != null && plan.steps().stream().anyMatch(step -> switch (step.type()) {
            case "shape", "repeat", "connect", "door", "terrain" -> true;
            default -> false;
        });
        if (advanced && historyCapacity + jobs.values().stream().mapToInt(job -> job.historyCapacity).sum() > HISTORY_BLOCKS) {
            return ToolResponse.error("worldedit_history_capacity", "Active plans have reserved the change evidence budget.");
        }
        int snapshotCells = plan == null ? 0 : plan.terrainSnapshotCells();
        if (snapshotCells > 0 && snapshotCells + jobs.values().stream().mapToInt(job -> job.snapshotCells).sum()
                > WorldEditTerrain.BULK_VISITS) {
            return ToolResponse.error("worldedit_terrain_snapshot_capacity", "Active terrain jobs have reserved the snapshot budget.");
        }
        UUID worldId = world.id();
        if (jobs.containsKey(worldId)) return busy();
        WorldEditProcessInterlock.Reservation reservation;
        try {
            reservation = WorldEditProcessInterlock.acquire(worldId);
        } catch (IllegalStateException ex) {
            return ToolResponse.error("worldedit_interlock_unavailable", "The server-process session interlock could not be acquired.");
        }
        if (reservation == null) {
            return ToolResponse.error("worldedit_quiescence_unknown",
                    "The server process still holds a session reservation for this world or is at its reservation limit. "
                    + "Wait for active work to quiesce. If closure remains unconfirmed, restart the server process.");
        }
        boolean transferred = false;
        try {
            long policy = environment.policy();
            var admitted = registry.admit(owner, key,
                    WorldEditOperationAuth.digest(reference + "\n" + worldId + "\n" + policy + "\n" + digest),
                    reference, timeout, environment.maxConcurrent());
            if (admitted.lease() != null) {
                if (resources != null) resources.retain();
                try {
                    jobs.put(worldId, new Job(owner, type, ref, admitted, reservation, world, access.identity,
                            policy, plan, prior, resources, historyCapacity, snapshotCells));
                    transferred = true;
                } finally {
                    if (!transferred) {
                        if (resources != null) resources.release();
                        if (admitted.lease().claim()) admitted.lease().settle(FAILED, 0, "job_initialization_failed");
                    }
                }
                if (preview != null) retirePreview(ref, preview, "worldedit_plan_consumed");
            }
            return admission(admitted);
        } finally {
            if (!transferred) reservation.release();
        }
    }

    private JsonObject admission(WorldEditOperationRegistry.Admission admission) {
        if (admission.error() != null) {
            return ToolResponse.error(admission.error(), "The operation could not be admitted with this idempotency key.");
        }
        return WorldEditOperations.result(new WorldEditOperationRegistry.Lookup(admission.operation(), null),
                historyAvailable(admission.operation().operationId()));
    }

    boolean historyAvailable(String id) {
        Long expiry = historyExpirations.get(id);
        return expiry != null && clock.getAsLong() - expiry < 0;
    }

    void tick() {
        if (stopping || ticking) return;
        ticking = true;
        try {
            cleanup(previews.isEmpty() ? null : currentBackend());
            var iterator = jobs.values().iterator();
            while (!stopping && iterator.hasNext()) {
                var job = iterator.next();
                if (job.advance()) {
                    iterator.remove();
                    job.releaseResources();
                }
            }
        } finally {
            ticking = false;
            if (stopping) drain();
        }
    }

    void shutdown() {
        stopping = true;
        registry.close();
        environment.stopQueue();
        // A backend hook may disable this plugin on the same thread while a session is open.
        // The current tick owns closure and settlement until that stack unwinds.
        if (!ticking) drain();
    }

    private void drain() {
        for (var job : jobs.values()) {
            if (job.claimed) job.finish(STOPPED, "plugin_disabled");
            else job.reservation.release();
            job.releaseResources();
        }
        jobs.clear();
        previews.values().forEach(preview -> preview.resources.release());
        previews.clear();
        retiredPreviews.clear();
        clipboards.clear();
        history.clear();
        historyExpirations = Map.of();
        historyBlocks = 0;
    }

    private Backend currentBackend() {
        try {
            return environment.backend();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private void cleanup(Backend access) {
        clipboards.sweep();
        long now = clock.getAsLong();
        retiredPreviews.values().removeIf(preview -> now - preview.expires >= 0);
        long policy = environment.policy();
        var live = previews.entrySet().iterator();
        while (live.hasNext()) {
            var entry = live.next();
            var preview = entry.getValue();
            if (now - preview.expires >= 0) {
                live.remove();
                preview.resources.release();
            } else {
                String reason = staleReason(preview, access, policy, now);
                if (reason != null) {
                    live.remove();
                    preview.resources.release();
                    rememberRetirement(entry.getKey(), preview, reason);
                }
            }
        }
        // Check a few surviving previews per pass. Even a full cache is swept
        // across a bounded number of ticks without rechecking all chunks at once.
        int checks = Math.min(4, previews.size());
        for (int i = 0; i < checks; i++) {
            var entry = previews.firstEntry();
            if (entry == null) break;
            String id = entry.getKey();
            var preview = entry.getValue();
            try {
                preview.plan.checkLoaded();
                previews.putLast(id, preview);
            } catch (RuntimeException | LinkageError ex) {
                retirePreview(id, preview, "worldedit_preview_stale");
            }
        }
        var iterator = history.values().iterator();
        boolean changed = false;
        while (iterator.hasNext()) {
            var record = iterator.next();
            if (now - record.captured >= HISTORY_RETENTION.toNanos()) {
                historyBlocks -= record.changes.size();
                iterator.remove();
                changed = true;
            }
        }
        if (changed) publishHistory();
    }

    private String staleReason(Preview preview, Backend access, long policy, long now) {
        if (access == null || access.editor == null || preview.backend != access.identity || preview.policy != policy
                || preview.plan.visits() > (preview.plan.terrainSnapshotCells() == 0 ? maxVolume()
                    : WorldEditTerrain.visitLimit(maxVolume(), access.queue != null))) return "worldedit_preview_stale";
        try {
            if (!preview.plan.world().loaded()) return "worldedit_preview_stale";
        } catch (RuntimeException | LinkageError ex) {
            return "worldedit_preview_stale";
        }
        for (var clip : preview.plan.clips()) {
            if (!clipboards.availableForPreview(clip, now)) return "worldedit_clipboard_unavailable";
        }
        return null;
    }

    private void retirePreview(String id, Preview preview, String reason) {
        if (previews.remove(id, preview)) {
            preview.resources.release();
            rememberRetirement(id, preview, reason);
        }
    }

    private void rememberRetirement(String id, Preview preview, String reason) {
        if (retiredPreviews.size() >= PREVIEW_LIMIT * 2) retiredPreviews.pollFirstEntry();
        retiredPreviews.put(id, new RetiredPreview(preview.owner, reason, preview.expires));
    }

    private JsonObject unavailablePreview(String owner, String id) {
        var retired = retiredPreviews.get(id);
        if (retired == null || !retired.owner.equals(owner)) {
            return ToolResponse.error("worldedit_plan_not_found", "Preview is unavailable for this installation.");
        }
        return ToolResponse.error(retired.reason, switch (retired.reason) {
            case "worldedit_plan_consumed" -> "Preview has already started an operation. Preview again for new work.";
            case "worldedit_clipboard_unavailable" -> "A preview clipboard has expired.";
            default -> "Editor or world prerequisites changed. Preview the plan again.";
        });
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
        publishHistory();
    }

    private void publishHistory() {
        var expirations = new HashMap<String, Long>();
        history.forEach((id, record) -> expirations.put(id, record.captured + HISTORY_RETENTION.toNanos()));
        historyExpirations = Map.copyOf(expirations);
    }

    private void discardHistory(String id) {
        var removed = history.remove(id);
        if (removed == null) return;
        historyBlocks -= removed.changes.size();
        publishHistory();
    }

    private static JsonObject unavailable(Backend access) {
        return ToolResponse.error(access == null ? "worldedit_backend_unavailable" : access.unavailableReason,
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
        final WorldEditProcessInterlock.Reservation reservation;
        final Target world;
        final Object backend;
        final long policy;
        final WorldEditPlan plan;
        final History inverse;
        final PlanResources resources;
        final int historyCapacity;
        final int snapshotCells;
        final MessageDigest historyDigest = WorldEditOperationAuth.newDigest();
        final Map<Point, Change> changes = new LinkedHashMap<>();
        // A single frozen stage consists of disjoint tiles. Inverse history is already unique.
        // Build their history in verification order so settlement needs no final full-volume scan.
        final List<Change> unique;
        Bounds uniqueBounds;
        int step;
        int cursor;
        int preflight;
        boolean claimed;
        boolean historyVerified = true;
        String unconfirmed;
        CompletableFuture<Receipt> pending;
        List<Candidate> submitted;
        boolean lastBatch;
        int batch = BATCH;
        static final int BULK_BATCH = 2048;
        long sliceStart;

        boolean yieldTick(int index) {
            return batch != BATCH && (index & 63) == 0 && clock.getAsLong() - sliceStart >= 4_000_000;
        }
        WorldEditClipboards.Builder copy;
        WorldEditClipboards.Budget copyBudget;
        String copiedId;
        WorldEditTerrain.Stage activeTerrain;
        WorldEditTerrain.Snapshot snapshot;

        Job(String owner, String action, String referenceId, WorldEditOperationRegistry.Admission admission,
            WorldEditProcessInterlock.Reservation reservation, Target world, Object backend,
            long policy, WorldEditPlan plan, History inverse, PlanResources resources, int historyCapacity, int snapshotCells) {
            this.owner = owner;
            this.action = action;
            this.referenceId = referenceId;
            this.lease = admission.lease();
            this.id = admission.operation().operationId();
            this.reservation = reservation;
            this.world = world;
            this.backend = backend;
            this.policy = policy;
            this.plan = plan;
            this.inverse = inverse;
            this.resources = resources;
            this.historyCapacity = historyCapacity;
            this.snapshotCells = snapshotCells;
            boolean distinct = inverse != null || (snapshotCells > 0 && plan.steps().stream()
                    .allMatch(s -> s.terrain() == plan.steps().getFirst().terrain()));
            unique = distinct && historyCapacity > 8192 ? new ArrayList<>(historyCapacity) : null;
        }

        void releaseResources() {
            if (resources != null) resources.release();
            if (copyBudget != null) copyBudget.close();
        }

        boolean advance() {
            if (pending != null) return pollQueue();
            if (unconfirmed != null) return true;
            if (!claimed) {
                if (!lease.claim()) {
                    reservation.release();
                    return true;
                }
                claimed = true;
                if (plan != null) lease.progress(0, plan.steps().size());
            }
            if (lease.stopRequested()) return finish(STOPPED, "stop_requested");
            try {
                var access = environment.backend();
                if (access.editor == null || access.identity != backend || environment.policy() != policy
                        || !world.loaded()) {
                    return finish(FAILED, "prerequisites_changed");
                }
                sliceStart = clock.getAsLong();
                boolean bulk = access.queue != null && (inverse != null ? inverse.terrain
                        : plan.steps().get(step).terrain() != null);
                batch = bulk ? BULK_BATCH : BATCH;
                if (inverse != null && preflight < inverse.changes.size()) {
                    int end = Math.min(preflight + batch, inverse.changes.size());
                    while (preflight < end) {
                        verifyExpected(inverse.changes.get(preflight++));
                        if (yieldTick(preflight)) break;
                    }
                    return false;
                }
                if (plan != null && plan.copyOnly()) return copyBatch();
                if (plan != null) {
                    plan.checkLoaded();
                    var terrain = plan.steps().get(step).terrain();
                    if (terrain != activeTerrain) {
                        activeTerrain = terrain;
                        snapshot = terrain == null ? null : new WorldEditTerrain.Snapshot(world, terrain.bounds());
                    }
                    if (snapshot != null) {
                        int remaining = 2 * batch;
                        while (!snapshot.capture(128)) {
                            remaining -= 128;
                            if (remaining <= 0 || yieldTick(0)) return false;
                        }
                        if (yieldTick(0)) return false;
                    }
                }
                var candidates = new ArrayList<Candidate>(batch);
                boolean done = plan != null ? collectPlan(candidates) : collectInverse(candidates);
                if (lease.stopRequested()) return finish(STOPPED, "stop_requested");
                if (bulk && !candidates.isEmpty()) {
                    submitted = List.copyOf(candidates);
                    lastBatch = done;
                    pending = access.queue.submit(world, submitted, lease::stopRequested);
                    unconfirmed = "fawe_queue_unconfirmed";
                    return false;
                }
                if (!candidates.isEmpty() && !apply(access.editor, candidates)) return true;
                if (stopping) return finish(STOPPED, "plugin_disabled");
                if (plan != null) lease.progress(step, plan.steps().size());
                return done && finish(COMPLETED, null);
            } catch (HistoryConflict ex) {
                return finish(FAILED, "history_conflict");
            } catch (DoorConflict ex) {
                return finish(FAILED, "door_precondition_failed");
            } catch (RuntimeException | LinkageError ex) {
                return finish(FAILED, "world_or_backend_unavailable");
            }
        }

        private boolean pollQueue() {
            if (!pending.isDone()) return false;
            Receipt receipt;
            try {
                receipt = pending.join(); // Already complete, never block the tick thread.
            } catch (RuntimeException failure) {
                lease.markUncertain(unconfirmed);
                return true; // Keep the process reservation when close cannot be proven.
            }
            pending = null;
            unconfirmed = null;
            var rows = submitted;
            submitted = null;
            if (!verify(rows, receipt.attempted, receipt.failed)) return true;
            if (plan != null) lease.progress(step, plan.steps().size());
            if (stopping || lease.stopRequested()) return finish(STOPPED, "stop_requested");
            return lastBatch && finish(COMPLETED, null);
        }

        private boolean copyBatch() {
            plan.checkLoaded();
            var bounds = plan.bounds();
            int volume = (int) bounds.volume();
            if (copy == null) {
                copyBudget = clipboards.reserve(volume, 0);
                if (copyBudget == null) return finish(FAILED, "clipboard_capacity");
                copy = new WorldEditClipboards.Builder(WorldEditClipboards.Dimensions.of(bounds));
            }
            int end = Math.min(cursor + BATCH, volume);
            try {
                while (cursor < end) copy.add(world.read(bounds.at(cursor++)));
            } catch (IllegalArgumentException ex) {
                return finish(FAILED, "copy_block_unavailable");
            }
            if (stopping || lease.stopRequested()) return finish(STOPPED, "stop_requested");
            if (cursor < volume) return false;
            var blocks = copy.build();
            if (!lease.beginPublication()) return finish(STOPPED, "stop_requested");
            var published = clipboards.publish(owner, blocks, null, copyBudget);
            if (published == null) return finish(FAILED, "clipboard_capacity");
            copiedId = published.id();
            lease.progress(1, 1);
            return finish(COMPLETED, null);
        }

        private boolean collectPlan(List<Candidate> candidates) {
            var current = plan.steps().get(step);
            var bounds = current.bounds();
            var sample = new Sample(snapshot == null ? world : snapshot, current.readBounds());
            if (!current.door().isEmpty()) {
                var base = current.door().getFirst();
                if (!WorldEditConnectivity.full(sample.read(base.offset(0, -1, 0)))) throw new DoorConflict();
                for (var point : current.door()) {
                    var state = sample.read(point);
                    if (!WorldEditConnectivity.air(state)) throw new DoorConflict();
                    candidates.add(new Candidate(point, state.getAsString(), current.pattern().get(sample, point)));
                }
                return ++step >= plan.steps().size();
            }
            boolean columns = batch != BATCH && current.terrain() != null;
            int height = columns ? bounds.max().y() - bounds.min().y() + 1 : 1;
            int end = (int) Math.min(cursor + batch / height * height, bounds.volume());
            int start = cursor;
            while (cursor < end) {
                if (cursor > start && cursor % height == 0 && yieldTick(0)) return false;
                int index = cursor++;
                if (!current.selected(index)) continue;
                var point = columns ? WorldEditTerrain.columnPoint(bounds, index) : bounds.at(index);
                var before = sample.read(point);
                if (before == null || WorldEditConnectivity.multipart(before) || !current.mask().test(sample, point)) continue;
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
            int end = Math.min(cursor + batch, inverse.changes.size());
            while (cursor < end) {
                if (yieldTick(cursor)) return false;
                var change = inverse.changes.get(cursor++);
                verifyExpected(change);
                candidates.add(new Candidate(change.point, change.after, environment.blockData(change.before)));
            }
            return cursor >= inverse.changes.size();
        }

        private void verifyExpected(Change change) {
            var data = world.read(change.point);
            if (data == null || !data.getAsString().equals(change.after)) throw new HistoryConflict();
        }

        private boolean apply(Editor editor, List<Candidate> candidates) {
            Session session = null;
            unconfirmed = "session_open_unconfirmed";
            try {
                session = editor.begin(world, candidates.size());
            } finally {
                if (session == null) lease.markUncertain(unconfirmed);
            }
            if (session == null) return false;
            unconfirmed = "session_close_unconfirmed";
            int attempted = 0;
            boolean placementFailed = false;
            try {
                for (var row : candidates) {
                    if (stopping) break;
                    var point = row.point;
                    var now = world.read(point);
                    if (now == null || !now.getAsString().equals(row.before)) {
                        placementFailed = true;
                        break;
                    }
                    attempted++;
                    if (!session.set(point, row.target)) {
                        placementFailed = true;
                        break;
                    }
                }
            } catch (Exception | LinkageError e) {
                placementFailed = true;
            } finally {
                try {
                    session.close();
                    unconfirmed = null;
                } catch (RuntimeException | LinkageError e) {
                    // No supported completion evidence is available after this exception.
                } finally {
                    if (unconfirmed != null) {
                        historyVerified = false;
                        if (inverse != null) discardHistory(referenceId);
                        lease.markUncertain(unconfirmed);
                    }
                }
            }
            if (unconfirmed != null) return false;
            return verify(candidates, attempted, placementFailed);
        }

        private boolean verify(List<Candidate> candidates, int attempted, boolean placementFailed) {
            try {
                for (int i = 0; i < attempted; i++) {
                    var row = candidates.get(i);
                    var after = world.read(row.point);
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
            if (unique != null) {
                unique.add(new Change(row.point, row.before, actual));
                var cell = new Bounds(row.point, row.point);
                uniqueBounds = uniqueBounds == null ? cell : uniqueBounds.merge(cell);
            } else {
                var first = changes.get(row.point);
                String before = first == null ? row.before : first.before;
                if (first != null && !first.after.equals(row.before)) historyVerified = false;
                if (before.equals(actual)) changes.remove(row.point);
                else changes.put(row.point, new Change(row.point, before, actual));
            }
            String evidence = row.point.x() + "," + row.point.y() + "," + row.point.z()
                    + "\n" + row.before + "\n" + actual + "\n";
            historyDigest.update(evidence.getBytes(StandardCharsets.UTF_8));
        }

        private Bounds netBounds() {
            var first = changes.keySet().iterator().next();
            int minX = first.x(), minY = first.y(), minZ = first.z(), maxX = minX, maxY = minY, maxZ = minZ;
            for (var point : changes.keySet()) {
                minX = Math.min(minX, point.x()); minY = Math.min(minY, point.y()); minZ = Math.min(minZ, point.z());
                maxX = Math.max(maxX, point.x()); maxY = Math.max(maxY, point.y()); maxZ = Math.max(maxZ, point.z());
            }
            return new Bounds(new Point(minX, minY, minZ), new Point(maxX, maxY, maxZ));
        }

        boolean finish(WorldEditOperationRegistry.Evidence evidence, String detail) {
            if (unconfirmed != null) {
                lease.markUncertain(unconfirmed);
                return true;
            }
            int count = unique == null ? changes.size() : unique.size();
            if (inverse != null && (count > 0 || !historyVerified)) discardHistory(referenceId);
            if (historyVerified && count > 0) {
                String digest = HexFormat.of().formatHex(historyDigest.digest());
                boolean terrain = plan == null ? inverse.terrain : snapshotCells > 0;
                var records = unique == null ? List.copyOf(changes.values()) : java.util.Collections.unmodifiableList(unique);
                var bounds = unique == null ? netBounds() : uniqueBounds;
                retain(id, new History(owner, world, action, digest, records, clock.getAsLong(), terrain, bounds));
            }
            if (lease.settle(evidence, historyVerified ? count : -1, detail, copiedId, null)) reservation.release();
            return true;
        }
    }

    private static final class HistoryConflict extends RuntimeException {}
    private static final class DoorConflict extends RuntimeException {}
}
