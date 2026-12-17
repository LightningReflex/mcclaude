package com.mcclaude.plugin.worldedit;

import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.util.SideEffect;
import com.sk89q.worldedit.util.SideEffectSet;
import org.bukkit.World;

final class StandaloneWorldEditAdapter implements WorldEditAdapter {
    @Override public boolean probe() { return WorldEditLinkage.probe(); }

    @Override public EditSession begin(World world, int maxBlocks) {
        var edit = WorldEdit.getInstance().newEditSessionBuilder().world(BukkitAdapter.adapt(world))
                .maxBlocks(maxBlocks).build();
        edit.setSideEffectApplier(SideEffectSet.none().with(SideEffect.LIGHTING, SideEffect.State.ON));
        return edit;
    }
}
