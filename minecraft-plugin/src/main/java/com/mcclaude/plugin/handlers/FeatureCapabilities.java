package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import de.bluecolored.bluemap.api.BlueMapAPI;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/** Adds optional feature sections without changing legacy capability fields. Main-thread only. */
public final class FeatureCapabilities {
    private final McClaudePlugin plugin;

    public FeatureCapabilities(McClaudePlugin plugin) { this.plugin = plugin; }

    public void addTo(JsonObject result) {
        JsonObject features = new JsonObject();
        Plugin fawe = Bukkit.getPluginManager().getPlugin("FastAsyncWorldEdit");
        Plugin we = Bukkit.getPluginManager().getPlugin("WorldEdit");
        // FAWE's plugin.yml declares `provides: [WorldEdit]`; Bukkit resolves that
        // alias to the same plugin instance. Only distinct jars conflict.
        if (fawe != null && fawe == we) we = null;
        WorldEditSupport.PluginState f = state(fawe);
        WorldEditSupport.PluginState w = state(we);
        var inventory = plugin.getWorldEditInventory();
        boolean linked = false;
        if (!inventory.conflict() && !inventory.unavailable()
                && (f == null) != (w == null) && (f != null ? f.enabled() : w.enabled())) {
            try {
                WorldEditAdapter adapter = f != null ? new FaweAdapter() : new StandaloneWorldEditAdapter();
                linked = adapter.probe();
            } catch (LinkageError | RuntimeException e) {
                linked = false;
            }
        }
        JsonArray worlds = new JsonArray();
        var loaded = Bukkit.getWorlds();
        for (int i = 0; i < Math.min(loaded.size(), 16); i++) {
            World world = loaded.get(i);
            JsonObject item = new JsonObject();
            item.addProperty("name", world.getName());
            item.addProperty("id", world.getUID().toString());
            item.addProperty("min_y", world.getMinHeight());
            item.addProperty("max_y_exclusive", world.getMaxHeight());
            worlds.add(item);
        }
        var detection = WorldEditSupport.detect(plugin.isWorldEditEnabled(), plugin.getWorldEditVersionPolicy(),
                f, w, linked, inventory.conflict(), inventory.unavailable());
        var worldEdit = detection.json(plugin.getWorldEditVersionPolicy(), worlds, loaded.size() > 16,
                plugin.getWorldEditMaxOperationVolume(), plugin.getWorldEditMaxConcurrentOperations());
        worldEdit.addProperty("inventory_refreshed_at",
                inventory.refreshedAt() == null ? null : inventory.refreshedAt().toString());
        plugin.getWorldEditOperations().describe(worldEdit);
        features.add("worldedit", worldEdit);

        Plugin blueMap = Bukkit.getPluginManager().getPlugin("BlueMap");
        boolean apiReady = false;
        boolean apiLinked = true;
        String apiVersion = null;
        if (blueMap != null && blueMap.isEnabled()) {
            try {
                var instance = BlueMapAPI.getInstance();
                if (instance.isPresent()) {
                    var api = instance.get();
                    apiVersion = api.getAPIVersion();
                    apiReady = api.getRenderManager() != null;
                }
            } catch (LinkageError | RuntimeException e) {
                apiLinked = false;
            }
        }
        features.add("rendering", BlueMapSupport.detect(blueMap == null ? null : blueMap.getDescription().getVersion(),
                blueMap != null && blueMap.isEnabled(), apiReady, apiLinked, apiVersion));
        result.addProperty("schema_version", 2);
        result.add("features", features);
    }

    private static WorldEditSupport.PluginState state(Plugin plugin) {
        return plugin == null ? null : new WorldEditSupport.PluginState(plugin.getDescription().getVersion(),
                plugin.isEnabled());
    }
}
