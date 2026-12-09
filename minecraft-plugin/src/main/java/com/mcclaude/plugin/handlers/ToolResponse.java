package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;

final class ToolResponse {
    private ToolResponse() {}

    static JsonObject error(String code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.add("error", error);
        return result;
    }
}
