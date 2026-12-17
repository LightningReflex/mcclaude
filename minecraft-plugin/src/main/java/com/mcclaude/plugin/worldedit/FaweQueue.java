package com.mcclaude.plugin.worldedit;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.block.BlockState;
import org.bukkit.Bukkit;
import org.bukkit.block.data.BlockData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

import static com.mcclaude.plugin.worldedit.WorldEditPlanService.*;

/** Only loaded for the tested FAWE backend. Never wait for a queue flush on the tick thread. */
final class FaweQueue {
    private record Write(BlockVector3 position, BlockState before, BlockState after) {}

    static CompletableFuture<Receipt> submit(Executor executor, WorldEditPlan.Target target, List<Candidate> rows,
                                             BooleanSupplier cancelled) {
        var world = BukkitAdapter.adapt(((WorldEditPlan.BukkitTarget) target).world());
        var writes = new ArrayList<Write>(rows.size());
        var previous = new HashMap<String, BlockState>();
        var next = new HashMap<BlockData, BlockState>();
        for (var row : rows) {
            var p = row.point();
            writes.add(new Write(BlockVector3.at(p.x(), p.y(), p.z()),
                    previous.computeIfAbsent(row.before(), s -> BukkitAdapter.adapt(Bukkit.createBlockData(s))),
                    next.computeIfAbsent(row.target(), data -> BukkitAdapter.adapt(data))));
        }
        // A single outstanding batch per world. No Bukkit blocks or mutable Bukkit states cross threads.
        return CompletableFuture.supplyAsync(() -> {
            if (cancelled.getAsBoolean()) return new Receipt(0, false);
            int attempted = 0;
            boolean failed = false;
            try (var session = WorldEdit.getInstance().newEditSessionBuilder().world(world)
                    .maxBlocks(writes.size()).fastMode(true).changeSetNull().build()) {
                try {
                    for (var write : writes) {
                        if ((attempted & 31) == 0 && cancelled.getAsBoolean()) break;
                        var current = session.getFullBlock(write.position);
                        if (current.getNbtReference() != null || !current.toImmutableState().equals(write.before)) {
                            failed = true;
                            break;
                        }
                        attempted++;
                        if (!session.setBlock(write.position, write.after)) {
                            failed = true;
                            break;
                        }
                    }
                } catch (Exception | LinkageError failure) {
                    failed = true;
                }
            }
            // An exception opening or closing the session completes the future exceptionally.
            return new Receipt(attempted, failed);
        }, executor);
    }
}
