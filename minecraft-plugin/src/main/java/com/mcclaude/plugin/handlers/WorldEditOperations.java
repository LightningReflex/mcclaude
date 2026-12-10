package com.mcclaude.plugin.handlers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;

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
    private static final String[] PLAN_TOOLS = {PREVIEW, EXECUTE, UNDO, REDO};

    private final WorldEditOperationRegistry operations;
    private final WorldEditOperationAuth auth;
    private final McClaudePlugin plugin;
    private final WorldEditPlanService plans;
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
    }

    public static boolean handles(String type) {
        return switch (type) {
            case STATUS, CANCEL, PREVIEW, EXECUTE, UNDO, REDO -> true;
            default -> false;
        };
    }

    public static String serverId(String tokenHash, String displayName) {
        return WorldEditOperationAuth.serverId(tokenHash, displayName);
    }

    public void dispatch(String server, String type, JsonObject request, int requestBytes, Consumer<JsonObject> reply) {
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
        if (pendingPlans.incrementAndGet() > 16) {
            pendingPlans.decrementAndGet();
            reply.accept(withNonce(ToolResponse.error("worldedit_operation_busy", "Too many pending WorldEdit requests."), nonce));
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                try {
                    reply.accept(withNonce(plans.handle(proof.owner(), type, validated), nonce));
                } finally {
                    pendingPlans.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingPlans.decrementAndGet();
            reply.accept(withNonce(ToolResponse.error("worldedit_backend_unavailable", "WorldEdit scheduling is unavailable."), nonce));
        }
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
        if (!operation.quiesced() || operation.changed() < 0) response.add("changed_blocks", null);
        else response.addProperty("changed_blocks", operation.changed());
        response.addProperty("detail", operation.detail());
        response.addProperty("history_available", historyAvailable);
        return response;
    }

    void describe(JsonObject worldEdit, boolean canEdit, String unavailableReason) {
        worldEdit.addProperty("active_operations", operations.activeCount());
        var tools = worldEdit.getAsJsonObject("per_tool");
        for (String type : new String[]{STATUS, CANCEL}) {
            var status = tools.getAsJsonObject(type);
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
        worldEdit.add("operation_registry", registry);
        var limits = worldEdit.getAsJsonObject("resource_limits");
        limits.addProperty("max_operation_volume", plans.maxVolume());
        limits.addProperty("max_axis", WorldEditPlan.MAX_AXIS);
        limits.addProperty("max_chunks", WorldEditPlan.MAX_CHUNKS);
        limits.addProperty("max_plan_steps", WorldEditPlan.MAX_STEPS);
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
        describeGroup(worldEdit, "patterns", canEdit, unavailableReason, "block", "weighted", "existing", "simplex",
                "linear_2d", "linear_3d", "conditional", "offset", "spread", "surface_spread");
        describeGroup(worldEdit, "masks", canEdit, unavailableReason, "material", "air", "existing", "solid", "surface",
                "y_range", "simplex_threshold", "not", "all", "any");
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

    public void runBatches() { plans.tick(); }

    public void shutdown() {
        if (plans != null) plans.shutdown();
        else operations.close();
    }
}
