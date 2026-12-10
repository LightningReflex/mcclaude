package com.mcclaude.plugin.handlers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/** RPCs can observe or request a stop. Production does not expose operation admission. */
public final class WorldEditOperations {
    public static final String STATUS = "worldedit_operation_status";
    public static final String CANCEL = "worldedit_cancel_operation";

    private final WorldEditOperationRegistry operations;
    private final WorldEditOperationAuth auth;

    public WorldEditOperations() {
        this(new WorldEditOperationRegistry(), new WorldEditOperationAuth());
    }

    WorldEditOperations(WorldEditOperationRegistry operations, WorldEditOperationAuth auth) {
        this.operations = operations;
        this.auth = auth;
    }

    public static boolean handles(String type) { return STATUS.equals(type) || CANCEL.equals(type); }

    public static String serverId(String tokenHash, String displayName) {
        return WorldEditOperationAuth.serverId(tokenHash, displayName);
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
                        ? result(operations.lookup(proof.owner(), id, CANCEL.equals(type)))
                        : ToolResponse.error(proof.error(), "The operation request identity could not be verified.");
            }
        }
        result.addProperty("request_nonce", WorldEditOperationAuth.nonce(envelope));
        return result;
    }

    private static JsonObject result(WorldEditOperationRegistry.Lookup lookup) {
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
        return response;
    }

    void describe(JsonObject worldEdit) {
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
        registry.addProperty("retention_seconds", WorldEditOperationRegistry.RETENTION.toSeconds());
        registry.addProperty("record_limit", WorldEditOperationRegistry.CAPACITY);
        registry.addProperty("start_available", false);
        worldEdit.add("operation_registry", registry);
    }

    public void tick() { operations.activeCount(); }

    public void shutdown() { operations.close(); }
}
