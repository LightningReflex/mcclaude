package com.mcclaude.plugin.worldedit;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import org.bukkit.Bukkit;

final class WorldEditLinkage {
    private WorldEditLinkage() {}

    static boolean probe() {
        // No session or edit allocation. Bukkit state is inspected only on the server thread.
        if (WorldEdit.getInstance().getPlatformManager() == null) return false;
        var worlds = Bukkit.getWorlds();
        return worlds.isEmpty() || BukkitAdapter.adapt(worlds.getFirst()) != null;
    }
}
