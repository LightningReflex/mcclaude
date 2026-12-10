package com.mcclaude.plugin;

import org.bukkit.plugin.InvalidDescriptionException;
import org.bukkit.plugin.PluginDescriptionFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarFile;

/** Read-only inventory of physical top-level plugin jars; Bukkit may hide a duplicate provider. */
final class WorldEditJarInventory {
    private static final int MAX_DIRECTORY_ENTRIES = 4096;
    private static final int MAX_JAR_CANDIDATES = 512;
    private static final long MAX_JAR_BYTES = 256L * 1024 * 1024;
    private static final int MAX_DESCRIPTION_BYTES = 64 * 1024;

    enum Result { CLEAR, CONFLICT, UNAVAILABLE }

    private WorldEditJarInventory() {}

    static Result inspect(Path plugins) {
        Set<String> names = new HashSet<>();
        try (var entries = Files.newDirectoryStream(plugins)) {
            int entryCount = 0;
            int jarCount = 0;
            for (Path path : entries) {
                if (++entryCount > MAX_DIRECTORY_ENTRIES) return Result.UNAVAILABLE;
                if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    if (++jarCount > MAX_JAR_CANDIDATES) return Result.UNAVAILABLE;
                    inspectCandidate(path, names);
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException | InvalidDescriptionException e) {
            return Result.UNAVAILABLE;
        }
        return names.contains("fastasyncworldedit") && names.contains("worldedit") ? Result.CONFLICT : Result.CLEAR;
    }

    private static void inspectCandidate(Path path, Set<String> names) throws IOException, InvalidDescriptionException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isDirectory()) return;
        if (attributes.isSymbolicLink()) {
            path = path.toRealPath();
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        }
        if (!attributes.isRegularFile() || attributes.size() > MAX_JAR_BYTES) {
            throw new IOException("Cannot verify plugin jar");
        }
        try (JarFile jar = new JarFile(path.toFile(), false)) {
            // Paper prefers its own descriptor when a jar ships both.
            var description = jar.getJarEntry("paper-plugin.yml");
            if (description == null) description = jar.getJarEntry("plugin.yml");
            if (description == null) return;
            try (var input = jar.getInputStream(description)) {
                byte[] data = input.readNBytes(MAX_DESCRIPTION_BYTES + 1);
                if (data.length > MAX_DESCRIPTION_BYTES) throw new IOException("Plugin description exceeds inventory limit");
                String name = new PluginDescriptionFile(new ByteArrayInputStream(data)).getName().toLowerCase(Locale.ROOT);
                if (name.equals("fastasyncworldedit") || name.equals("worldedit")) names.add(name);
            }
        }
    }
}
