package com.mcclaude.plugin.rpc;

import com.google.gson.JsonObject;

public final class ToolResponse {
    private ToolResponse() {}

    public static JsonObject error(String code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.add("error", error);
        return result;
    }
}
