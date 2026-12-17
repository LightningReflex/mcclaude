package com.mcclaude.plugin.worldedit;

import com.mcclaude.plugin.McClaudePlugin;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/** Rechecks the same prerequisites for capability reporting and each write batch. */
record WorldEditAccess(WorldEditSupport.Detection detection, Plugin backend, WorldEditAdapter adapter) {
    boolean canEdit() {
        return detection.available() && "tested".equals(detection.supportStatus())
                && "26.3".equals(Bukkit.getMinecraftVersion());
    }

    String editUnavailableReason() {
        return detection.reason() == null ? "worldedit_edit_backend_untested" : detection.reason();
    }

    static WorldEditAccess inspect(McClaudePlugin plugin, McClaudePlugin.WorldEditInventorySnapshot inventory) {
        Plugin fawe = Bukkit.getPluginManager().getPlugin("FastAsyncWorldEdit");
        Plugin we = Bukkit.getPluginManager().getPlugin("WorldEdit");
        if (fawe != null && fawe == we) we = null;
        var f = state(fawe);
        var w = state(we);
        WorldEditAdapter adapter = null;
        if (!inventory.conflict() && !inventory.unavailable()
                && (f == null) != (w == null) && (f != null ? f.enabled() : w.enabled())) {
            try {
                var candidate = f != null ? new FaweAdapter() : new StandaloneWorldEditAdapter();
                if (candidate.probe()) adapter = candidate;
            } catch (LinkageError | RuntimeException ignored) {
                // Optional backend did not link.
            }
        }
        var detection = WorldEditSupport.detect(plugin.isWorldEditEnabled(), plugin.getWorldEditVersionPolicy(),
                f, w, adapter != null, inventory.conflict(), inventory.unavailable());
        return new WorldEditAccess(detection, fawe != null ? fawe : we, adapter);
    }

    private static WorldEditSupport.PluginState state(Plugin plugin) {
        return plugin == null ? null : new WorldEditSupport.PluginState(plugin.getDescription().getVersion(), plugin.isEnabled());
    }
}
