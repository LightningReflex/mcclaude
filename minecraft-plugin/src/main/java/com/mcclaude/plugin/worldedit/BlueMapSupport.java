package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;

final class BlueMapSupport {
    static JsonObject detect(String version, boolean enabled, boolean apiReady, boolean apiLinked, String apiVersion) {
        String reason = version == null ? "bluemap_not_installed" : !enabled ? "bluemap_plugin_disabled"
                : !apiLinked ? "bluemap_api_unavailable" : !apiReady ? "bluemap_api_not_ready" : null;
        JsonObject result = new JsonObject();
        result.addProperty("implementation", "bluemap");
        result.addProperty("detected", version != null);
        result.addProperty("enabled", enabled);
        result.addProperty("version", version);
        result.addProperty("api_version", apiVersion);
        result.addProperty("available", reason == null);
        result.addProperty("api_available", reason == null);
        result.addProperty("api_health", reason == null ? "ready" : "unavailable");
        result.addProperty("unavailable_reason", reason);
        JsonObject renderer = new JsonObject();
        renderer.addProperty("available", false);
        renderer.addProperty("private", true);
        renderer.addProperty("unavailable_reason", reason != null ? reason : !BlueMapViews.VERSION.equals(version)
                ? "bluemap_capture_version_unsupported" : "bluemap_private_provider_not_configured");
        result.addProperty("capture_protocol", 1);
        result.add("private_renderer", renderer);
        if (version == null) {
            JsonObject recommendation = new JsonObject();
            recommendation.addProperty("plugin", "BlueMap");
            recommendation.addProperty("optional", true);
            recommendation.addProperty("installed_automatically", false);
            recommendation.addProperty("url", "https://bluemap.bluecolored.de/");
            result.add("recommendation", recommendation);
        }
        return result;
    }
}
