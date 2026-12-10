package com.mcclaude.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class WorldEditJarInventoryTest {
    @TempDir Path plugins;

    @Test void faweProvidesAliasButNeedsDistinctWorldEditJarForConflict() throws IOException {
        jar("fawe.jar", "FastAsyncWorldEdit", "provides: [WorldEdit]\n");
        assertFalse(WorldEditJarInventory.hasBoth(plugins));
        jar("renamed.jar", "WorldEdit", "");
        assertTrue(WorldEditJarInventory.hasBoth(plugins));
    }

    private void jar(String file, String name, String extra) throws IOException {
        try (var jar = new JarOutputStream(java.nio.file.Files.newOutputStream(plugins.resolve(file)))) {
            jar.putNextEntry(new JarEntry("plugin.yml"));
            jar.write(("name: " + name + "\nmain: example.Plugin\nversion: 1\n" + extra).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }
}
