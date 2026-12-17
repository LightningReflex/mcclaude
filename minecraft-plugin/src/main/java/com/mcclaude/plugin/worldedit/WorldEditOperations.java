package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.ToolResponse;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class WorldEditOperations {
    public static final String STATUS = "worldedit_operation_status";
    public static final String CANCEL = "worldedit_cancel_operation";
    public static final String PREVIEW = "worldedit_preview_plan";
    public static final String EXECUTE = "worldedit_execute_plan";
    public static final String UNDO = "worldedit_undo_operation";
    public static final String REDO = "worldedit_redo_operation";
    public static final String CONTEXT = "worldedit_get_context";
    public static final String LIST = "worldedit_list_schematics";
    public static final String LOAD = "worldedit_load_schematic";
    public static final String SAVE = "worldedit_save_schematic";
    public static final String ANALYZE = "worldedit_analyze_region";
    public static final String VIEW = "capture_world_view";
    private static final String[] PLAN_TOOLS = {PREVIEW, EXECUTE, UNDO, REDO};

    private final WorldEditOperationRegistry operations;
    private final WorldEditOperationAuth auth;
    private final McClaudePlugin plugin;
    private final WorldEditPlanService plans;
    private final WorldEditSchematicService schematics;
    private final WorldEditRegionAnalysis analysis;
    private final AtomicInteger pendingPlans = new AtomicInteger();

    public WorldEditOperations() {
        this(new WorldEditOperationRegistry(), new WorldEditOperationAuth());
    }

    public WorldEditOperations(McClaudePlugin plugin) {
        this(plugin, new WorldEditOperationRegistry(), new WorldEditOperationAuth());
    }

    WorldEditOperations(WorldEditOperationRegistry operations, WorldEditOperationAuth auth) {
        this(null, operations, auth);
    }

    private WorldEditOperations(McClaudePlugin plugin, WorldEditOperationRegistry operations, WorldEditOperationAuth auth) {
        this.operations = operations;
        this.auth = auth;
        this.plugin = plugin;
        this.plans = plugin == null ? null : new WorldEditPlanService(plugin, operations);
        this.schematics = plans == null ? null : new WorldEditSchematicService(plugin, operations, plans);
        this.analysis = plans == null ? null : new WorldEditRegionAnalysis(plugin);
    }

    public static boolean handles(String type) {
        return switch (type) {
            case STATUS, CANCEL, PREVIEW, EXECUTE, UNDO, REDO, CONTEXT, LIST, LOAD, SAVE, ANALYZE, VIEW -> true;
            default -> false;
        };
    }

    public static String serverId(String tokenHash, String displayName) {
        return WorldEditOperationAuth.serverId(tokenHash, displayName);
    }

    public void dispatch(String server, String type, JsonObject request, int requestBytes,
                         Object connection, String id, Consumer<JsonObject> reply) {
        if (STATUS.equals(type) || CANCEL.equals(type)) {
            reply.accept(handle(server, type, request, requestBytes));
            return;
        }
        JsonElement envelope = request.get("operation_auth");
        String nonce = WorldEditOperationAuth.nonce(envelope);
        String payload = WorldEditOperationAuth.string(request, "payload");
        if (request.size() != 3 || payload == null || requestBytes > 36_000) {
            reply.accept(withNonce(ToolResponse.error("worldedit_plan_invalid", "Invalid signed plan envelope."), nonce));
            return;
        }
        var proof = auth.verify(server, type, WorldEditOperationAuth.digest(payload), envelope, 2);
        if (proof.error() != null) {
            reply.accept(withNonce(ToolResponse.error(proof.error(), "The plan request identity could not be verified."), nonce));
            return;
        }
        JsonObject validated;
        try {
            validated = WorldEditPlan.parsePayload(payload);
        } catch (IllegalArgumentException e) {
            reply.accept(withNonce(ToolResponse.error("worldedit_plan_invalid", e.getMessage()), nonce));
            return;
        }
        if (ANALYZE.equals(type)) {
            analysis.submit(connection, id, validated, result -> reply.accept(withNonce(result, nonce)));
            return;
        }
        if (pendingPlans.incrementAndGet() > 16) {
            pendingPlans.decrementAndGet();
            reply.accept(withNonce(ToolResponse.error("worldedit_operation_busy", "Too many pending WorldEdit requests."), nonce));
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                try {
                    if (LIST.equals(type)) schematics.list(validated, result -> reply.accept(withNonce(result, nonce)));
                    else {
                        JsonObject result = switch (type) {
                            case CONTEXT -> context(proof.owner(), validated);
                            case LOAD, SAVE -> schematics.start(proof.owner(), type, validated);
                            case VIEW -> resolveView(proof.owner(), validated);
                            default -> plans.handle(proof.owner(), type, validated);
                        };
                        reply.accept(withNonce(result, nonce));
                    }
                } finally {
                    pendingPlans.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingPlans.decrementAndGet();
            reply.accept(withNonce(ToolResponse.error("worldedit_backend_unavailable", "WorldEdit scheduling is unavailable."), nonce));
        }
    }

    public void cancelAnalysis(Object connection, String id) { analysis.cancel(connection, id); }

    public void retireAnalysisConnection(Object connection) { analysis.retire(connection); }

    private JsonObject resolveView(String owner, JsonObject input) {
        var result = BlueMapViews.resolve(plans, owner, input);
        if (result.get("success").getAsBoolean()) {
            result.addProperty("server_epoch", operations.epoch());
            result.addProperty("policy_revision", Long.toString(plugin.getWorldEditPolicyRevision()));
        }
        return result;
    }

    private JsonObject context(String owner, JsonObject request) {
        if (request.size() != 0) return ToolResponse.error("worldedit_context_invalid", "Unexpected context parameters.");
        var response = new JsonObject();
        response.addProperty("success", true);
        response.addProperty("epoch", operations.epoch());
        response.add("clipboards", plans.clipboards.list(owner));
        var recent = new com.google.gson.JsonArray();
        for (var entry : operations.recent(owner)) {
            recent.add(result(new WorldEditOperationRegistry.Lookup(entry, null), plans.historyAvailable(entry.operationId())));
        }
        response.add("recent_operations", recent);
        return response;
    }

    private static JsonObject withNonce(JsonObject result, String nonce) {
        result.addProperty("request_nonce", nonce);
        return result;
    }

    public JsonObject handle(String server, String type, JsonObject request, int requestBytes) {
        JsonElement envelope = request.get("operation_auth");
        var data = request.get("data");
        JsonObject result;
        if (envelope == null) {
            result = ToolResponse.error("worldedit_identity_required", "An installation signature is required.");
        } else if (requestBytes > WorldEditOperationAuth.MAX_REQUEST_BYTES || request.size() != 3
                || data == null || !data.isJsonObject() || data.getAsJsonObject().size() != 1) {
            result = ToolResponse.error("worldedit_operation_invalid", "Invalid WorldEdit operation request.");
        } else {
            String id = WorldEditOperationAuth.string(data.getAsJsonObject(), "operation_id");
            if (!WorldEditOperationRegistry.validId(id)) {
                result = ToolResponse.error("worldedit_operation_invalid", "Invalid WorldEdit operation ID.");
            } else {
                var proof = auth.verify(server, type, id, envelope);
                result = proof.error() == null
                        ? result(operations.lookup(proof.owner(), id, CANCEL.equals(type)), plans != null && plans.historyAvailable(id))
                        : ToolResponse.error(proof.error(), "The operation request identity could not be verified.");
            }
        }
        return withNonce(result, WorldEditOperationAuth.nonce(envelope));
    }

    static JsonObject result(WorldEditOperationRegistry.Lookup lookup, boolean historyAvailable) {
        if (lookup.error() != null) {
            String message = lookup.error().equals("worldedit_operation_epoch_unavailable")
                    ? "The operation is from another server lifetime. Its outcome is unavailable."
                    : "No retained operation was found for this installation.";
            return ToolResponse.error(lookup.error(), message);
        }
        var operation = lookup.operation();
        JsonObject response = new JsonObject();
        response.addProperty("success", true);
        response.addProperty("operation_id", operation.operationId());
        response.addProperty("state", operation.state().name().toLowerCase(Locale.ROOT));
        response.addProperty("started", operation.started());
        response.addProperty("stop_requested", operation.stopRequested());
        response.addProperty("timed_out", operation.timedOut());
        response.addProperty("quiesced", operation.quiesced());
        response.addProperty("publication_admitted", operation.publicationAdmitted());
        if (!operation.quiesced() || operation.changed() < 0) response.add("changed_blocks", null);
        else response.addProperty("changed_blocks", operation.changed());
        response.addProperty("detail", operation.detail());
        response.addProperty("history_available", historyAvailable);
        if (operation.stepsTotal() > 0) {
            response.addProperty("steps_completed", operation.stepsCompleted());
            response.addProperty("steps_total", operation.stepsTotal());
        }
        if (operation.clipboardId() != null) response.addProperty("clipboard_id", operation.clipboardId());
        if (operation.schematicName() != null) response.addProperty("schematic", operation.schematicName());
        return response;
    }

    void describe(JsonObject worldEdit, boolean canEdit, String unavailableReason) {
        worldEdit.addProperty("active_operations", operations.activeCount());
        var tools = worldEdit.getAsJsonObject("per_tool");
        for (String type : new String[]{STATUS, CANCEL, CONTEXT}) {
            var status = tools.getAsJsonObject(type);
            if (status == null) {
                status = new JsonObject();
                tools.add(type, status);
            }
            status.addProperty("available", true);
            status.add("unavailable_reason", null);
            status.addProperty("requires_installation_identity", true);
        }
        var registry = new JsonObject();
        registry.addProperty("epoch", operations.epoch());
        registry.addProperty("identity_protocol", 1);
        registry.addProperty("plan_identity_protocol", 2);
        registry.addProperty("retention_seconds", WorldEditOperationRegistry.RETENTION.toSeconds());
        registry.addProperty("record_limit", WorldEditOperationRegistry.CAPACITY);
        registry.addProperty("start_available", canEdit);
        var stepTypes = new com.google.gson.JsonArray();
        if (canEdit) for (String step : new String[]{"set", "replace", "copy", "paste", "shape", "repeat", "connect", "door", "terrain"}) stepTypes.add(step);
        registry.add("step_types", stepTypes);
        worldEdit.add("operation_registry", registry);
        var limits = worldEdit.getAsJsonObject("resource_limits");
        limits.addProperty("max_operation_volume", plans.maxVolume());
        limits.addProperty("max_axis", WorldEditPlan.MAX_AXIS);
        limits.addProperty("max_chunks", WorldEditPlan.MAX_CHUNKS);
        limits.addProperty("max_plan_steps", WorldEditPlan.MAX_STEPS);
        limits.addProperty("max_expanded_steps", WorldEditPlan.MAX_TILES);
        limits.addProperty("max_repeat_count", WorldEditPlan.MAX_REPEAT);
        limits.addProperty("max_geometry_vertices", WorldEditGeometry.MAX_VERTICES);
        limits.addProperty("max_tiled_envelope_axis", WorldEditPlan.MAX_TILED_AXIS);
        limits.addProperty("max_tiled_envelope_volume", WorldEditPlan.MAX_TILED_ENVELOPE);
        limits.addProperty("max_plan_work_units", WorldEditPlan.MAX_WORK);
        limits.addProperty("max_geometry_raster_units", WorldEditGeometry.MAX_RASTER_WORK);
        boolean queued = canEdit && new com.google.gson.JsonPrimitive("fawe").equals(worldEdit.get("implementation"));
        limits.addProperty("max_terrain_plan_volume", WorldEditTerrain.visitLimit(plans.maxVolume(), queued));
        limits.addProperty("max_terrain_work_units", queued ? WorldEditTerrain.BULK_WORK : WorldEditTerrain.MAX_WORK);
        limits.addProperty("max_terrain_snapshot_cells", queued ? WorldEditTerrain.BULK_VISITS : WorldEditTerrain.MAX_VISITS);
        limits.addProperty("max_timeout_ms", WorldEditPlanService.MAX_TIMEOUT);
        limits.addProperty("preview_seconds", WorldEditPlanService.PREVIEW_SECONDS);
        for (String type : PLAN_TOOLS) {
            var status = tools.getAsJsonObject(type);
            if (status == null) {
                status = new JsonObject();
                tools.add(type, status);
            }
            status.addProperty("available", canEdit);
            status.addProperty("unavailable_reason", canEdit ? null : unavailableReason);
            status.addProperty("requires_installation_identity", true);
        }
        var clipboard = new JsonObject();
        clipboard.addProperty("retention_seconds", WorldEditClipboards.LIFETIME.toSeconds());
        clipboard.addProperty("max_per_installation", WorldEditClipboards.MAX_OWNER);
        clipboard.addProperty("max_server_clipboards", WorldEditClipboards.CAPACITY);
        clipboard.addProperty("max_retained_and_reserved_cells", WorldEditClipboards.CELL_BUDGET);
        clipboard.addProperty("retained_and_reserved_cells", plans.clipboards.chargedCells());
        clipboard.addProperty("max_reserved_transform_palette_entries", WorldEditClipboards.TRANSFORM_BUDGET);
        clipboard.addProperty("reserved_transform_palette_entries", plans.clipboards.chargedTransforms());
        clipboard.addProperty("native_player_context_available", false);
        worldEdit.add("clipboards", clipboard);
        var files = new JsonObject();
        files.addProperty("format", "sponge_v3_blocks_current_data_version");
        files.addProperty("max_compressed_bytes", SpongeSchematic.MAX_COMPRESSED);
        files.addProperty("max_decoded_bytes", SpongeSchematic.MAX_DECODED);
        files.addProperty("overwrite_available", false);
        schematics.describe(tools, files, canEdit);
        worldEdit.add("schematics", files);
        describeGroup(worldEdit, "patterns", canEdit, unavailableReason, "block", "weighted", "existing", "simplex",
                "linear_2d", "linear_3d", "conditional", "offset", "spread", "surface_spread");
        describeGroup(worldEdit, "masks", canEdit, unavailableReason, "material", "air", "existing", "solid", "surface",
                "y_range", "simplex_threshold", "not", "all", "any");
        describeGroup(worldEdit, "shapes", canEdit, unavailableReason, WorldEditGeometry.TYPES.toArray(String[]::new));
        var terrain = new JsonObject();
        worldEdit.add("terrain", terrain);
        describeGroup(worldEdit, "terrain", canEdit, unavailableReason, "fractal_simplex_heightfield");
        var profiles = new com.google.gson.JsonArray();
        var modes = new com.google.gson.JsonArray();
        if (canEdit) {
            WorldEditTerrain.PROFILES.forEach(profiles::add);
            WorldEditTerrain.MODES.forEach(modes::add);
        }
        terrain.add("profiles", profiles);
        terrain.add("modes", modes);
        terrain.addProperty("async_queue", queued);
        terrain.addProperty("max_columns_per_stage", queued ? WorldEditTerrain.BULK_COLUMNS : WorldEditTerrain.MAX_COLUMNS);
        terrain.addProperty("max_columns_per_plan", queued ? WorldEditTerrain.BULK_COLUMNS : WorldEditTerrain.MAX_PLAN_COLUMNS);
        terrain.addProperty("max_height", WorldEditTerrain.MAX_HEIGHT);
        terrain.addProperty("max_smoothing_passes", WorldEditTerrain.MAX_SMOOTH);
        terrain.addProperty("max_layers", WorldEditTerrain.MAX_LAYERS);
        terrain.addProperty("tile_width_blocks", WorldEditTerrain.TILE);
        var analysisStatus = new JsonObject();
        analysisStatus.addProperty("available", canEdit);
        analysisStatus.addProperty("unavailable_reason", canEdit ? null : unavailableReason);
        analysisStatus.addProperty("requires_installation_identity", true);
        tools.add(ANALYZE, analysisStatus);
        var sampleLimits = new JsonObject();
        sampleLimits.addProperty("max_samples", WorldEditRegionAnalysis.MAX_SAMPLES);
        sampleLimits.addProperty("max_reads", WorldEditRegionAnalysis.MAX_READS);
        sampleLimits.addProperty("max_axis", WorldEditPlan.MAX_TILED_AXIS);
        sampleLimits.addProperty("max_height", WorldEditRegionAnalysis.MAX_HEIGHT);
        sampleLimits.addProperty("max_spacing", WorldEditRegionAnalysis.MAX_SPACING);
        sampleLimits.addProperty("max_histogram_entries", WorldEditRegionAnalysis.HISTOGRAM_LIMIT);
        sampleLimits.addProperty("concurrent_limit", 1);
        sampleLimits.addProperty("deadline_seconds", WorldEditRegionAnalysis.DEADLINE_SECONDS);
        worldEdit.add("analysis", sampleLimits);
        var connectivity = new JsonObject();
        worldEdit.add("connectivity", connectivity);
        describeGroup(worldEdit, "connectivity", canEdit, unavailableReason, WorldEditConnectivity.FAMILIES.toArray(String[]::new));
        connectivity.addProperty("neighbor_policy", "bounded_supported_neighborhoods");
        connectivity.addProperty("wall_policy", "low_sides_when_air_above");
        connectivity.addProperty("paired_doors", canEdit);
        connectivity.addProperty("paired_beds_unavailable_reason", "bed_block_entities_are_protected");
        connectivity.addProperty("general_physics_available", false);
        var unsupportedMasks = new com.google.gson.JsonArray();
        unsupportedMasks.add("block_state");
        unsupportedMasks.add("conditional");
        worldEdit.getAsJsonObject("masks").add("unsupported_nodes", unsupportedMasks);
        var history = worldEdit.getAsJsonObject("history");
        history.addProperty("available", canEdit);
        history.addProperty("reason", canEdit ? null : unavailableReason);
        history.addProperty("max_records", WorldEditPlanService.HISTORY_LIMIT);
        history.addProperty("max_blocks", WorldEditPlanService.HISTORY_BLOCKS);
        history.addProperty("retention_seconds", WorldEditPlanService.HISTORY_RETENTION.toSeconds());
    }

    private static void describeGroup(JsonObject worldEdit, String group, boolean canEdit, String unavailableReason,
                                      String... names) {
        var result = worldEdit.getAsJsonObject(group);
        result.addProperty("available", canEdit);
        result.addProperty("unavailable_reason", canEdit ? null : unavailableReason);
        var nodes = new com.google.gson.JsonArray();
        if (canEdit) for (String name : names) nodes.add(name);
        result.add("nodes", nodes);
    }

    public void tick() { operations.activeCount(); }

    public void runBatches() {
        plans.tick();
        schematics.tick();
        analysis.tick();
    }

    public void shutdown() {
        operations.close(); // Atomically order shutdown against any pending publication admission.
        if (schematics != null) schematics.shutdown();
        if (plans != null) plans.shutdown();
        if (analysis != null) analysis.shutdown();
    }
}
