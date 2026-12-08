package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

record SkriptSupport(String version, boolean enabled, String unavailableReason) {
    static final String SUPPORTED_VERSION = "2.17.2";

    static SkriptSupport detect(String version, boolean enabled) {
        String reason = version == null ? "skript_not_installed"
                : !enabled ? "skript_not_enabled"
                : !SUPPORTED_VERSION.equals(version) ? "unsupported_skript_version" : null;
        return new SkriptSupport(version, enabled, reason);
    }

    JsonObject capabilities() {
        JsonObject skript = new JsonObject();
        skript.addProperty("installed", version != null);
        skript.addProperty("enabled", enabled);
        skript.addProperty("version", version);
        skript.addProperty("supported_version", SUPPORTED_VERSION);
        skript.addProperty("available", unavailableReason == null);
        if (unavailableReason == null) {
            skript.add("unavailable_reason", JsonNull.INSTANCE);
        } else {
            skript.addProperty("unavailable_reason", unavailableReason);
        }
        JsonArray tools = new JsonArray();
        if (unavailableReason == null) {
            tools.add("list_skripts");
            tools.add("reload_skript");
            tools.add("enable_skript");
            tools.add("disable_skript");
        }
        skript.add("tools", tools);
        JsonObject result = SkriptManager.success();
        result.add("skript", skript);
        return result;
    }

    JsonObject error() {
        String message = switch (unavailableReason) {
            case "skript_not_installed" -> "Skript is not installed";
            case "skript_not_enabled" -> "Skript is installed but disabled";
            case "unsupported_skript_version" -> "Skript " + version + " is unsupported. These tools require " + SUPPORTED_VERSION;
            default -> "The installed Skript API could not be linked";
        };
        return SkriptManager.error(unavailableReason, message);
    }
}
