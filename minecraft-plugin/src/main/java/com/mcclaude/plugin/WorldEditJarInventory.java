package com.mcclaude.plugin;

import org.bukkit.plugin.InvalidDescriptionException;
import org.bukkit.plugin.PluginDescriptionFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarFile;

/** Read-only inventory of physical top-level plugin jars; Bukkit may hide a duplicate provider. */
final class WorldEditJarInventory {
    private WorldEditJarInventory() {}

    static boolean hasBoth(Path plugins) throws IOException {
        Set<String> names = new HashSet<>();
        try (var entries = Files.newDirectoryStream(plugins)) {
            for (Path path : entries) {
                if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                        || !Files.isRegularFile(path)) continue;
                try (JarFile jar = new JarFile(path.toFile())) {
                    var description = jar.getJarEntry("plugin.yml");
                    if (description == null) continue;
                    try (var input = jar.getInputStream(description)) {
                        String name = new PluginDescriptionFile(input).getName().toLowerCase(Locale.ROOT);
                        if (name.equals("fastasyncworldedit") || name.equals("worldedit")) names.add(name);
                    } catch (InvalidDescriptionException ignored) {
                        // Bukkit cannot load this as a conventional plugin.
                    }
                } catch (java.util.zip.ZipException ignored) {
                    // Invalid jars cannot be loaded by Bukkit either.
                }
            }
        }
        return names.contains("fastasyncworldedit") && names.contains("worldedit");
    }
}
