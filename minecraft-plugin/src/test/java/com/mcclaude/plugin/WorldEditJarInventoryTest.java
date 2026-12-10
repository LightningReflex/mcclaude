package com.mcclaude.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static com.mcclaude.plugin.WorldEditJarInventory.Result.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorldEditJarInventoryTest {
    @TempDir Path plugins;

    @Test void faweProvidesAliasButNeedsDistinctWorldEditJarForConflict() throws IOException {
        jar("fawe.jar", "FastAsyncWorldEdit", "provides: [WorldEdit]\n");
        assertEquals(CLEAR, WorldEditJarInventory.inspect(plugins));
        jar("renamed.jar", "WorldEdit", "");
        assertEquals(CONFLICT, WorldEditJarInventory.inspect(plugins));
    }

    @Test void followsVerifiableLinksAndDeniesDanglingJars() throws IOException {
        jar("editor.payload", "WorldEdit", "");
        jar("fawe.jar", "FastAsyncWorldEdit", "");
        var link = plugins.resolve("renamed.JAR");
        try {
            Files.createSymbolicLink(link, Path.of("editor.payload"));
        } catch (FileSystemException | UnsupportedOperationException e) {
            assumeTrue(false, "Cannot create a symlink on this test filesystem");
        }
        assertEquals(CONFLICT, WorldEditJarInventory.inspect(plugins));
        Files.delete(plugins.resolve("editor.payload"));
        assertEquals(UNAVAILABLE, WorldEditJarInventory.inspect(plugins));
    }

    @Test void deniesUnreadableJar() throws IOException {
        assumeTrue(Files.getFileStore(plugins).supportsFileAttributeView("posix"));
        jar("editor.jar", "WorldEdit", "");
        var candidate = plugins.resolve("editor.jar");
        var permissions = Files.getPosixFilePermissions(candidate);
        Files.setPosixFilePermissions(candidate, Set.of());
        try {
            try (var ignored = Files.newInputStream(candidate)) {
                assumeFalse(true, "Test user can still read the file");
            } catch (AccessDeniedException expected) {
                assertEquals(UNAVAILABLE, WorldEditJarInventory.inspect(plugins));
            }
        } finally {
            Files.setPosixFilePermissions(candidate, permissions);
        }
    }

    @Test void onlySkipsVerifiedNonPluginEntries() throws IOException {
        Files.createDirectory(plugins.resolve("directory.jar"));
        try (var ignored = new JarOutputStream(Files.newOutputStream(plugins.resolve("library.jar")))) {
            // A valid archive with no plugin descriptor.
        }
        assertEquals(CLEAR, WorldEditJarInventory.inspect(plugins));
        Files.writeString(plugins.resolve("corrupt.jar"), "not a jar");
        assertEquals(UNAVAILABLE, WorldEditJarInventory.inspect(plugins));
    }

    @Test void deniesOversizedPluginDescriptor() throws IOException {
        jar("oversized.jar", "WorldEdit", "# " + "x".repeat(64 * 1024));
        assertEquals(UNAVAILABLE, WorldEditJarInventory.inspect(plugins));
    }

    @Test void paperDescriptorTakesPrecedenceWhenAJarShipsBoth() throws IOException {
        try (var jar = new JarOutputStream(Files.newOutputStream(plugins.resolve("dual.jar")))) {
            writeDescription(jar, "paper-plugin.yml", "FastAsyncWorldEdit", "");
            writeDescription(jar, "plugin.yml", "WorldEdit", "");
        }
        assertEquals(CLEAR, WorldEditJarInventory.inspect(plugins));
        jar("editor.jar", "WorldEdit", "");
        assertEquals(CONFLICT, WorldEditJarInventory.inspect(plugins));
    }

    private void jar(String file, String name, String extra) throws IOException {
        try (var jar = new JarOutputStream(Files.newOutputStream(plugins.resolve(file)))) {
            writeDescription(jar, "plugin.yml", name, extra);
        }
    }

    private static void writeDescription(JarOutputStream jar, String entry, String name, String extra) throws IOException {
        jar.putNextEntry(new JarEntry(entry));
        jar.write(("name: " + name + "\nmain: example.Plugin\nversion: 1\n" + extra).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jar.closeEntry();
    }
}
