package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.regex.Pattern;

final class WorldEditSupport {
    static final String FAWE_VERSION = "2.16.3";
    static final String WE_VERSION = "7.4.6";
    private static final String NUMBER = "(0|[1-9][0-9]{0,9})";
    private static final String RELEASE = NUMBER + "\\." + NUMBER + "\\." + NUMBER;
    // Bukkit release descriptors use +<short git hash> for FAWE and +<build>-<short git hash> for WE.
    private static final Pattern FAWE_RELEASE = Pattern.compile(RELEASE + "(?:\\+[0-9a-f]{7})?");
    private static final Pattern WE_RELEASE = Pattern.compile(RELEASE + "(?:\\+[0-9]{1,10}-[0-9a-f]{7})?");
    private static final Release TESTED_FAWE = Release.parse(FAWE_VERSION, FAWE_RELEASE);
    private static final Release TESTED_WE = Release.parse(WE_VERSION, WE_RELEASE);

    private record Release(int major, int minor, int patch) {
        static Release parse(String version, Pattern grammar) {
            if (version == null) return null;
            var match = grammar.matcher(version);
            if (!match.matches()) return null;
            try {
                return new Release(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                        Integer.parseInt(match.group(3)));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        boolean isNewerPatchOf(Release tested) {
            return major == tested.major && minor == tested.minor && patch > tested.patch;
        }
    }
    static final List<String> PLANNED_TOOLS = List.of("get_worldedit_selection", "get_worldedit_clipboard",
            "worldedit_set_region", "worldedit_replace_region", "worldedit_copy_region", "worldedit_paste",
            "worldedit_list_schematics", "worldedit_load_schematic", "worldedit_save_schematic",
            "worldedit_operation_status", "worldedit_cancel_operation", "worldedit_undo_operation",
            "worldedit_redo_operation");

    record PluginState(String version, boolean enabled) {}
    record Detection(boolean enabled, String implementation, String version, String supportStatus,
                     String reason, boolean available) {
        JsonObject json(String policy, JsonArray worlds, boolean worldsTruncated, int maxVolume, int maxConcurrent) {
            JsonObject result = new JsonObject();
            result.addProperty("enabled", enabled);
            result.addProperty("available", available);
            result.addProperty("implementation", implementation);
            result.addProperty("plugin", implementation == null ? null : implementation.equals("fawe")
                    ? "FastAsyncWorldEdit" : "WorldEdit");
            result.addProperty("version", version);
            result.addProperty("api_family", implementation == null ? null : "worldedit-7");
            result.addProperty("support_status", supportStatus);
            result.addProperty("unavailable_reason", reason);
            result.addProperty("version_policy", policy);
            result.addProperty("tested_fawe_version", FAWE_VERSION);
            result.addProperty("tested_worldedit_version", WE_VERSION);
            result.add("loaded_worlds", worlds);
            result.addProperty("worlds_truncated", worldsTruncated);
            result.addProperty("active_operations", 0);
            JsonObject limits = new JsonObject();
            limits.addProperty("max_operation_volume", maxVolume);
            limits.addProperty("max_concurrent_operations", maxConcurrent);
            result.add("resource_limits", limits);
            JsonObject history = new JsonObject();
            history.addProperty("available", false);
            history.addProperty("reason", "phase_1_read_only");
            result.add("history", history);
            JsonObject planned = new JsonObject();
            for (String tool : PLANNED_TOOLS) {
                JsonObject status = new JsonObject();
                status.addProperty("available", false);
                status.addProperty("unavailable_reason", "phase_1_read_only");
                planned.add(tool, status);
            }
            result.add("per_tool", planned);
            for (String group : List.of("patterns", "masks", "shapes")) {
                JsonObject status = new JsonObject();
                status.addProperty("available", false);
                status.addProperty("unavailable_reason", "phase_1_read_only");
                result.add(group, status);
            }
            return result;
        }
    }

    static Detection detect(boolean enabled, String policy, PluginState fawe, PluginState we,
                            boolean linkagePassed, boolean jarConflict, boolean inventoryUnavailable) {
        if (inventoryUnavailable)
            return new Detection(enabled, null, null, "unsupported", "worldedit_jar_inventory_unavailable", false);
        if (jarConflict || fawe != null && we != null)
            return new Detection(enabled, null, null, "unsupported", "worldedit_conflicting_plugins", false);
        String impl = fawe != null ? "fawe" : we != null ? "worldedit" : null;
        PluginState installed = fawe != null ? fawe : we;
        if (installed == null)
            return new Detection(enabled, null, null, "unsupported", "worldedit_not_installed", false);
        if (!installed.enabled())
            return new Detection(enabled, impl, installed.version(), "unsupported", "worldedit_plugin_disabled", false);
        Release tested = fawe != null ? TESTED_FAWE : TESTED_WE;
        Release installedRelease = Release.parse(installed.version(), fawe != null ? FAWE_RELEASE : WE_RELEASE);
        boolean exact = tested.equals(installedRelease);
        boolean compatible = "compatible-api".equals(policy) && installedRelease != null
                && installedRelease.isNewerPatchOf(tested);
        if (!exact && !compatible)
            return new Detection(enabled, impl, installed.version(), "unsupported", "worldedit_version_unsupported", false);
        if (!linkagePassed)
            return new Detection(enabled, impl, installed.version(), exact ? "tested" : "untested",
                    "worldedit_api_unavailable", false);
        return new Detection(enabled, impl, installed.version(), exact ? "tested" : "untested",
                enabled ? null : "worldedit_disabled", enabled);
    }

}
