package com.mcclaude.plugin.worldedit;

import com.sk89q.worldedit.EditSession;
import org.bukkit.World;

interface WorldEditAdapter {
    boolean probe();
    EditSession begin(World world, int maxBlocks);
}
