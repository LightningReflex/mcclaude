package com.mcclaude.plugin.worldedit;

import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.util.SideEffect;
import com.sk89q.worldedit.util.SideEffectSet;
import org.bukkit.World;

final class FaweAdapter implements WorldEditAdapter {
    @Override public boolean probe() { return WorldEditLinkage.probe(); }

    @Override public EditSession begin(World world, int maxBlocks) {
        // Force native access for small main-thread batches. FAWE's chunk queue is never used.
        return WorldEdit.getInstance().newEditSessionBuilder().world(BukkitAdapter.adapt(world))
                .maxBlocks(maxBlocks).forceWNA().fastMode(true)
                .setSideEffectSet(SideEffectSet.none().with(SideEffect.LIGHTING, SideEffect.State.ON)
                        .with(SideEffect.HEIGHTMAPS, SideEffect.State.ON))
                .build();
    }
}
