package com.mcclaude.plugin.worldedit;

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
        var inventory = plugin.getWorldEditInventory();
        var access = WorldEditAccess.inspect(plugin, inventory);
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
        var detection = access.detection();
        var worldEdit = detection.json(plugin.getWorldEditVersionPolicy(), worlds, loaded.size() > 16,
                plugin.getWorldEditMaxOperationVolume(), plugin.getWorldEditMaxConcurrentOperations());
        worldEdit.addProperty("inventory_refreshed_at",
                inventory.refreshedAt() == null ? null : inventory.refreshedAt().toString());
        plugin.getWorldEditOperations().describe(worldEdit, access.canEdit(), access.editUnavailableReason());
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

}
