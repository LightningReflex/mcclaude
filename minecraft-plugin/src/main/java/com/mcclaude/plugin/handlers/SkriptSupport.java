package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;

record SkriptSupport(String version, boolean enabled, String unavailableReason) {
    static final String SUPPORTED_VERSION = "2.17.2";
    static final List<String> TOOLS = List.of("list_skripts", "reload_skript", "enable_skript", "disable_skript");

    static SkriptSupport detect(String version, boolean enabled) {
        String reason = version == null ? "skript_not_installed"
                : !enabled ? "skript_not_enabled"
                : !SUPPORTED_VERSION.equals(version) ? "unsupported_skript_version" : null;
        return new SkriptSupport(version, enabled, reason);
    }

    JsonObject capabilities() {
        return capabilities(Map.of(), null);
    }

    JsonObject capabilities(Map<String, String> unavailable, String active) {
        JsonObject skript = new JsonObject();
        skript.addProperty("installed", version != null);
        skript.addProperty("enabled", enabled);
        skript.addProperty("version", version);
        skript.addProperty("supported_version", SUPPORTED_VERSION);
        JsonArray tools = new JsonArray();
        JsonObject byTool = new JsonObject();
        for (String tool : TOOLS) {
            String reason = unavailableReason != null ? unavailableReason : unavailable.get(tool);
            JsonObject status = new JsonObject();
            status.addProperty("available", reason == null);
            status.addProperty("unavailable_reason", reason);
            byTool.add(tool, status);
            if (reason == null) {
                tools.add(tool);
            }
        }
        skript.addProperty("available", !tools.isEmpty());
        skript.addProperty("unavailable_reason", tools.isEmpty()
                ? (unavailableReason != null ? unavailableReason : unavailable.get("list_skripts")) : null);
        skript.add("tools", tools);
        skript.add("per_tool", byTool);
        skript.addProperty("active_operation", active);
        JsonObject result = SkriptManager.success();
        result.add("skript", skript);
        return result;
    }

    JsonObject error() {
        return error(unavailableReason);
    }

    JsonObject error(String reason) {
        String message = switch (reason) {
            case "skript_not_installed" -> "Skript is not installed";
            case "skript_not_enabled" -> "Skript is installed but disabled";
            case "unsupported_skript_version" -> "Skript " + version + " is unsupported. These tools require " + SUPPORTED_VERSION;
            case "skript_initializing" -> "Skript is still initializing its scripts. Retry when startup finishes";
            case "skript_startup_unknown" -> "Skript has not signaled startup completion. The initial batch may still be running or may have failed";
            case "skript_startup_unobserved" -> "McClaude did not observe Skript's async startup. Restart the server to enable these tools";
            case "skript_access_denied" -> "The scripts path is denied by McClaude file access policy";
            case "skript_root_missing" -> "The Skript scripts root is missing";
            case "skript_root_unavailable" -> "The Skript scripts root could not be verified";
            case "skript_root_unsupported" -> "Skript cannot load from another volume";
            case "skript_secure_directory_unavailable" -> "This filesystem does not provide secure directory handles for Skript mutations";
            case "skript_secure_loader_unavailable" -> "No private loader directory is available outside the mounted paths";
            case "filesystem_busy" -> "A mounted file request is in progress";
            default -> "The installed Skript API could not be linked";
        };
        return SkriptManager.error(reason, message);
    }
}
