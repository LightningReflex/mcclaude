package com.mcclaude.smoke;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.sk89q.worldedit.world.block.BlockTypes;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.logging.Level;

/** Test-only plugin. Uses the loaded editor's codecs and its configured root, without a player session. */
public final class WorldEditSmokeHooks extends JavaPlugin {
    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender) || args.length != 0) return false;
        try {
            var editor = WorldEdit.getInstance();
            var directory = editor.getWorkingDirectoryPath(editor.getConfiguration().saveDir);
            var format = BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC;
            try (var reader = format.getReader(Files.newInputStream(directory.resolve("fixture.schem")))) {
                var clipboard = reader.read();
                var min = clipboard.getMinimumPoint();
                var dimensions = clipboard.getDimensions();
                if (dimensions.x() != 2 || dimensions.y() != 1 || dimensions.z() != 3
                        || !clipboard.getBlock(min).getAsString().contains("facing=east")
                        || !clipboard.getBlock(min.add(0, 0, 2)).getBlockType().equals(BlockTypes.ORANGE_WOOL)
                        || !clipboard.getBlock(min.add(1, 0, 2)).getBlockType().equals(BlockTypes.AIR)) {
                    throw new IllegalStateException("Native reader did not decode the expected dimensions and states.");
                }
            }
            var start = BlockVector3.at(0, 0, 0);
            var end = BlockVector3.at(2, 0, 0);
            var nativeClipboard = new BlockArrayClipboard(new CuboidRegion(start, end));
            nativeClipboard.setBlock(start, BlockTypes.LIME_WOOL.getDefaultState());
            nativeClipboard.setBlock(start.add(1, 0, 0), BlockTypes.AIR.getDefaultState());
            nativeClipboard.setBlock(end, BukkitAdapter.adapt(Bukkit.createBlockData("minecraft:oak_stairs[facing=west]")));
            try (var writer = format.getWriter(Files.newOutputStream(directory.resolve("editor.schem"), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE))) {
                writer.write(nativeClipboard);
            }
            sender.sendMessage("McClaude native Sponge v3 interchange fixture ready");
        } catch (Exception | LinkageError failure) {
            getLogger().log(Level.SEVERE, "Native Sponge v3 interchange fixture failed", failure);
            sender.sendMessage("McClaude native Sponge v3 interchange fixture failed");
        }
        return true;
    }
}
