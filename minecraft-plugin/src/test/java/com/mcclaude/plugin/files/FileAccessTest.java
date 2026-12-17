package com.mcclaude.plugin.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileAccessTest {
    @TempDir
    Path temp;

    @Test
    void allRootCollapsingAllowlistVariantsDenyUnlessTheLiteralEmptyEntryWasPresent() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world"));
        for (String invalid : List.of(".", "./", ".//.", "plugins/..", "./plugins/../.",
                "plugins\\..\\.", "a/b/../..", "a/../allowed", "../world", "/", "  ")) {
            FileAccess access = fileAccess(world, List.of(invalid), List.of(), null);
            assertThrows(AccessDeniedException.class, () -> access.mountPath("daily.sk"), invalid);
            assertThrows(AccessDeniedException.class, () -> access.mountPath("/"), invalid);
        }
        FileAccess all = fileAccess(world, List.of("", "plugins/.."), List.of(), null);
        assertEquals(world.resolve("daily.sk"), all.mountPath("daily.sk"));
    }

    @Test
    void mountedTreePreflightProtectsDescendantsAndBothSidesOfARename() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path good = write("world/group/good.sk");
        Path secret = write("world/group/blocked.sk");
        FileAccess access = fileAccess(world, List.of(""), List.of("blocked.sk"), null);
        assertEquals(List.of(new FileAccess.VisibleChild("good.sk", good)), access.visibleChildren("group"));
        assertThrows(AccessDeniedException.class, () -> access.deletionPlan("group"));
        assertThrows(AccessDeniedException.class, () -> access.preflightRename("group", "other"));
        assertTrue(Files.exists(good));
        assertTrue(Files.exists(secret));
        FileAccess limited = fileAccess(world, List.of("group", "other/good.sk"), List.of(), null);
        assertThrows(AccessDeniedException.class, () -> limited.preflightRename("group", "other"));
        Path open = write("world/open/regular.sk");
        assertEquals(List.of(open, open.getParent()), access.deletionPlan("open"));
        assertEquals(new FileAccess.Rename(open.getParent(), world.resolve("new")),
                access.preflightRename("open", "new"));
    }

    @Test
    void mountedListingKeepsTheLogicalAliasAndUsesItsAuthorizedStatPath() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path script = write("external-scripts/test.sk").toRealPath();
        Path external = script.getParent();
        Path alias = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(alias, external);
        try {
            FileAccess access = fileAccess(world, List.of(""), List.of(), external);
            assertEquals(List.of(new FileAccess.VisibleChild("scripts", external)), access.visibleChildren("plugins/Skript"));
            assertEquals(List.of(new FileAccess.VisibleChild("test.sk", script)), access.visibleChildren("plugins/Skript/scripts"));
            assertEquals(script, access.mountPath("plugins/Skript/scripts/test.sk"));
            assertThrows(NoSuchFileException.class, () -> access.visibleChildren("plugins/Skript/external-scripts"));

            var unapproved = fileAccess(world, List.of(""), List.of(), null);
            assertTrue(unapproved.visibleChildren("plugins/Skript").isEmpty());
            assertThrows(AccessDeniedException.class, () -> unapproved.visibleChildren("plugins/Skript/scripts"));
        } finally {
            Files.delete(alias);
        }
    }

    @Test
    void externalAliasRejectsLinksBackIntoTheWorldAndProtectsItsAncestors() throws Exception {
        Path world = Files.createDirectory(temp.resolve("server"));
        Path external = Files.createDirectory(temp.resolve("external")).toRealPath();
        Path alias = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        Path internal = Files.createDirectory(world.resolve("internal")).toRealPath();
        linkDirectory(alias, external);
        Path back = external.resolve("back");
        linkDirectory(back, internal);
        try {
            FileAccess access = new FileAccess(world, List.of(""), List.of(), external, temp.resolve("config.yml"));
            assertTrue(access.visibleChildren("plugins/Skript/scripts").isEmpty());
            assertThrows(AccessDeniedException.class, () -> access.mountPath("plugins/Skript/scripts/back"));
            for (String protectedPath : List.of("", "plugins", "plugins/Skript", "plugins/Skript/scripts")) {
                assertThrows(AccessDeniedException.class, () -> access.deletionPlan(protectedPath), protectedPath);
                assertThrows(AccessDeniedException.class, () -> access.preflightRename(protectedPath, "renamed"), protectedPath);
            }
        } finally {
            Files.delete(back);
            Files.delete(alias);
        }
    }

    @Test
    void configuredExternalAliasCannotBecomeAFile() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path world = Files.createDirectory(temp.resolve("world"));
        Path external = Files.createDirectory(temp.resolve("external")).toRealPath();
        Path alias = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(alias, external);
        FileAccess access = fileAccess(world, List.of(""), List.of(), external);
        assertEquals(external, access.mountPath("plugins/Skript/scripts"));

        Files.delete(external);
        Files.writeString(external, "an ordinary file");
        assertThrows(AccessDeniedException.class, () -> access.mountPath("plugins/Skript/scripts"));
        Files.delete(alias);
    }

    @Test
    void mountProtectsOnlyMcClaudeConfigurationAndAncestorChanges() throws Exception {
        Path config = write("world/plugins/McClaude/config.yml");
        Path ordinary = write("world/plugins/McClaude/notes.txt");
        Path otherConfig = write("world/plugins/Other/config.yml");
        Path world = temp.resolve("world").toRealPath();
        Path hardLink = Files.createLink(world.resolve("config-copy.yml"), config);
        FileAccess access = fileAccess(world, List.of(""), List.of(), null);

        assertEquals(List.of(new FileAccess.VisibleChild("notes.txt", ordinary)), access.visibleChildren("plugins/McClaude"));
        for (String secret : List.of("plugins/McClaude/config.yml", "config-copy.yml")) {
            assertThrows(AccessDeniedException.class, () -> access.mountPath(secret), secret);
            assertThrows(AccessDeniedException.class, () -> access.mountWritePath(secret), secret);
            assertThrows(AccessDeniedException.class, () -> access.deletionPlan(secret), secret);
            assertThrows(AccessDeniedException.class, () -> access.preflightRename(secret, "moved"), secret);
            assertThrows(AccessDeniedException.class, () -> access.preflightRename("plugins/McClaude/notes.txt", secret),
                    secret);
        }
        for (String ancestor : List.of("", "plugins", "plugins/McClaude")) {
            assertThrows(AccessDeniedException.class, () -> access.mountWritePath(ancestor), ancestor);
            assertThrows(AccessDeniedException.class, () -> access.deletionPlan(ancestor), ancestor);
            assertThrows(AccessDeniedException.class, () -> access.preflightRename(ancestor, "moved"), ancestor);
            assertThrows(AccessDeniedException.class, () -> access.preflightRename("plugins/Other", ancestor), ancestor);
        }
        assertEquals(ordinary, access.mountWritePath("plugins/McClaude/notes.txt"));
        assertEquals(List.of(ordinary), access.deletionPlan("plugins/McClaude/notes.txt"));
        assertEquals(world.resolve("plugins/McClaude/moved.txt"),
                access.preflightRename("plugins/McClaude/notes.txt", "plugins/McClaude/moved.txt").destination());
        assertEquals(otherConfig, access.mountPath("plugins/Other/config.yml"));
        assertEquals(List.of(otherConfig, otherConfig.getParent()), access.deletionPlan("plugins/Other"));
        assertTrue(Files.isSameFile(config, hardLink));
    }

    @Test
    void mountProtectsAConfigLinkAndItsCanonicalTargetIncludingAfterARename() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path credentials = write("world/credentials/private.yml");
        Path visible = write("world/working/credentials/private.yml");
        Path world = temp.resolve("world").toRealPath();
        Path config = Files.createDirectories(world.resolve("plugins/McClaude")).resolve("config.yml");
        Files.createSymbolicLink(config, credentials);
        Path tree = Files.createDirectory(world.resolve("working/tree"));
        Files.createSymbolicLink(tree.resolve("link.yml"), Path.of("../credentials/private.yml"));
        FileAccess access = fileAccess(world, List.of(""), List.of(), null);

        assertThrows(AccessDeniedException.class, () -> access.mountPath("plugins/McClaude/config.yml"));
        assertThrows(AccessDeniedException.class, () -> access.mountPath("credentials/private.yml"));
        assertThrows(AccessDeniedException.class, () -> access.deletionPlan("credentials"));
        assertThrows(AccessDeniedException.class, () -> access.preflightRename("credentials", "relocated"));
        assertEquals(visible, access.mountPath("working/tree/link.yml").toRealPath());
        assertThrows(AccessDeniedException.class, () -> access.preflightRename("working/tree", "tree"));
    }

    @Test
    void windowsMountDeniesAmbiguousAbsentDestinationsInsideAndOutsideTheAlias() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path external = Files.createDirectory(temp.resolve("external")).toRealPath();
        Path alias = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(alias, external);
        try {
            Path source = write("world/source.txt");
            Path externalSource = write("external/source.txt");
            var access = fileAccess(world, List.of(""), List.of("reserved.txt", "locked"), external);
            for (String base : List.of("", "plugins/Skript/scripts/")) {
                for (String name : List.of("reserved.txt", "reserved.txt.", "RESERVED.TXT...", "reserved.txt ",
                        "reserved.txt. ", "locked./child.txt", "locked /child.txt", ".. /other.txt",
                        "NUL.txt", "COM¹.txt", "LPT2 .txt", "folder/reserved.txt:stream", "C:relative.txt")) {
                    String target = base + name;
                    assertThrows(AccessDeniedException.class, () -> access.mountWritePath(target), target);
                    assertThrows(AccessDeniedException.class, () -> access.preflightRename(base + "source.txt", target), target);
                }
                assertDoesNotThrow(() -> access.mountWritePath(base + "normal.name.txt"));
            }
            assertTrue(Files.isRegularFile(source));
            assertTrue(Files.isRegularFile(externalSource));
            for (Path parent : List.of(world, external)) {
                assertFalse(Files.exists(parent.resolve("reserved.txt")));
                assertFalse(Files.exists(parent.resolve("locked")));
            }
        } finally {
            Files.delete(alias);
        }
    }

    @Test
    void directoryMoveRejectsCyclesThroughAnAncestorAndThroughOtherLinks() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path source = Files.createDirectory(world.resolve("source"));
        Path parent = Files.createDirectory(world.resolve("parent"));
        Path outside = Files.createDirectory(world.resolve("outside"));
        Path link = source.resolve("link");
        Path back = outside.resolve("back");
        var access = fileAccess(world, List.of(""), List.of(), null);

        try {
            linkDirectory(link, parent);
            assertThrows(FileSystemLoopException.class, () -> access.preflightRename("source", "parent/moved"));
            Files.delete(link);

            linkDirectory(back, parent);
            linkDirectory(link, outside);
            assertThrows(FileSystemLoopException.class, () -> access.preflightRename("source", "parent/moved"));
            assertTrue(Files.isDirectory(source));
            assertFalse(Files.exists(parent.resolve("moved")));
            assertDoesNotThrow(() -> access.preflightRename("source", "moved"));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(back);
        }
    }

    @Test
    void prospectiveDirectoryMoveModelsOnlyParentsThatWillBeCreated() throws Exception {
        Path target = write("world/old/staging/tree/target.txt").toRealPath();
        Path destination = temp.resolve("world").toRealPath().resolve("new/staging/tree");
        var move = new FileAccess.DirectoryMove(target.getParent(), destination);

        assertEquals(destination.resolve("target.txt"),
                move.resolveLink(destination, Path.of("../../staging/tree/target.txt")));
        assertThrows(NoSuchFileException.class,
                () -> move.resolveLink(destination, Path.of("../../missing/tree/target.txt")));
        assertFalse(Files.exists(destination.getParent()));
    }

    @Test
    void relativeLinkCanCrossParentsCreatedForTheRename() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path target = write("world/old/staging/tree/target.txt");
        Path world = temp.resolve("world").toRealPath();
        Path link = Path.of("../../staging/tree/target.txt");
        Files.createSymbolicLink(target.resolveSibling("link.txt"), link);
        var access = fileAccess(world, List.of(""), List.of(), null);

        FileAccess.Rename rename = access.preflightRename("old/staging/tree", "new/staging/tree");
        assertFalse(Files.exists(world.resolve("new")));
        Files.createDirectories(rename.destination().getParent());
        Files.move(rename.source(), rename.destination());
        assertEquals(rename.destination().resolve("target.txt"), rename.destination().resolve("link.txt").toRealPath());
    }

    @Test
    void directoryMoveRejectsCycleThroughAnOutsideLinkThatBecomesValid() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path source = Files.createDirectory(world.resolve("source"));
        Path outside = Files.createDirectory(world.resolve("outside"));
        Path link = source.resolve("link");
        Path back = outside.resolve("back");
        var access = fileAccess(world, List.of(""), List.of(), null);

        try {
            linkDirectory(link, outside);
            linkDirectory(back, world.resolve("new/parent/moved"));
            assertThrows(FileSystemLoopException.class, () -> access.preflightRename("source", "new/parent/moved"));
            assertFalse(Files.exists(world.resolve("new")));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(back);
        }
    }

    @Test
    void linkFreeDirectoryMoveRejectsAnActivatedStationaryAncestryCycle() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path source = Files.createDirectory(world.resolve("source"));
        Path parent = Files.createDirectory(world.resolve("parent"));
        Path back = Files.createSymbolicLink(parent.resolve("back"), Path.of("moved/.."));
        var access = fileAccess(world, List.of(""), List.of(), null);

        assertFalse(Files.exists(back));
        assertThrows(FileSystemLoopException.class, () -> access.preflightRename("source", "parent/moved"));
        assertTrue(Files.isDirectory(source));
        assertFalse(Files.exists(parent.resolve("moved")));
    }

    @Test
    void externalDirectoryMoveRejectsAnActivatedStationaryCycleBackInsideTheServer() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path external = Files.createDirectory(temp.resolve("external")).toRealPath();
        Path source = Files.createDirectory(external.resolve("source"));
        Path alias = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(alias, external);
        Path parent = Files.createDirectory(world.resolve("parent"));
        Path back = Files.createSymbolicLink(parent.resolve("back"), alias.resolve("moved/../../world/parent"));
        var access = fileAccess(world, List.of(""), List.of(), external);

        assertFalse(Files.exists(back));
        assertThrows(FileSystemLoopException.class,
                () -> access.preflightRename("plugins/Skript/scripts/source", "plugins/Skript/scripts/moved"));
        assertTrue(Files.isDirectory(source));
        assertFalse(Files.exists(external.resolve("moved")));
    }

    @Test
    void directoryMoveFailsClosedWhenStationaryJunctionMetadataCannotBeRead() throws Exception {
        assumeTrue(temp.getFileSystem().getSeparator().equals("\\"));
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path source = Files.createDirectory(world.resolve("source"));
        Path junction = world.resolve("junction");
        createWindowsJunction(junction, world.resolve("missing"));
        try {
            var access = fileAccess(world, List.of(""), List.of(), null);
            assertDoesNotThrow(() -> access.preflightRename("source", "new/moved"));

            var denied = new AccessDeniedException(junction.toString());
            IOException failure = assertThrows(IOException.class, () ->
                    access.preflightRename("source", "new/moved", path -> {
                        assertEquals(junction, path);
                        throw denied;
                    }));
            assertSame(denied, failure.getCause());
            assertTrue(Files.isDirectory(source));
            assertFalse(Files.exists(world.resolve("new")));
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void directoryMoveAllowsUnrelatedBrokenLinkAndAcyclicStationaryActivation() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path source = Files.createDirectory(world.resolve("source"));
        Path outside = Files.createDirectory(world.resolve("outside"));
        Path link = source.resolve("link");
        Path broken = outside.resolve("broken");
        Path stationary = world.resolve("stationary");
        boolean windows = world.getFileSystem().getSeparator().equals("\\");
        Path missing = windows ? world.resolve("missing") : write("world/regular").resolve("missing");
        var access = fileAccess(world, List.of(""), List.of(), null);

        try {
            linkDirectory(link, outside);
            linkDirectory(broken, missing);
            linkDirectory(stationary, world.resolve("new"));
            assertFalse(Files.exists(stationary));
            FileAccess.Rename rename = access.preflightRename("source", "new/parent/moved");
            assertFalse(Files.exists(world.resolve("new")));
            Files.createDirectories(rename.destination().getParent());
            Files.move(rename.source(), rename.destination());
            assertEquals(outside, access.mountPath("stationary/parent/moved/link").toRealPath());
            assertFalse(Files.exists(broken));
        } finally {
            Files.deleteIfExists(stationary);
            Files.deleteIfExists(broken);
            Files.deleteIfExists(world.resolve("new/parent/moved/link"));
            Files.deleteIfExists(link);
        }
    }

    @Test
    void posixRenameResolvesAuthorizedInTreeLinksAtTheirProspectiveLocations() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        write("world/tree/target.txt");
        Path nested = Files.createDirectory(world.resolve("tree/nested"));
        Files.createSymbolicLink(nested.resolve("direct.txt"), Path.of("../target.txt"));
        Files.createSymbolicLink(world.resolve("tree/chain.txt"), Path.of("nested/direct.txt"));
        Files.createSymbolicLink(world.resolve("tree/directory"), Path.of("nested"));
        Files.createSymbolicLink(world.resolve("tree/parent.txt"), Path.of("directory/../target.txt"));
        var access = fileAccess(world, List.of("tree", "moved"), List.of(), null);
        FileAccess.Rename rename = access.preflightRename("tree", "moved");
        Files.move(rename.source(), rename.destination());
        Path prospectiveTarget = world.resolve("moved/target.txt");
        for (String link : List.of("nested/direct.txt", "chain.txt", "parent.txt")) {
            assertEquals(prospectiveTarget, world.resolve("moved").resolve(link).toRealPath());
        }
    }

    @Test
    void posixRenameRejectsALinkThatWouldEscapeOnlyAfterMoving() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path existing = write("world/inside.txt");
        write("inside.txt");
        Path world = existing.getParent().toRealPath();
        Path source = Files.createDirectories(world.resolve("nested/tree"));
        Files.createSymbolicLink(source.resolve("relative.txt"), Path.of("../../inside.txt"));
        var access = fileAccess(world, List.of(""), List.of(), null);
        assertEquals(existing, access.mountPath("nested/tree/relative.txt").toRealPath());
        assertThrows(AccessDeniedException.class, () -> access.preflightRename("nested/tree", "moved"));
        assertFalse(Files.exists(world.resolve("moved")));
        assertTrue(Files.exists(source));
    }

    @Test
    void preservesTheMountedPathForAnAllowedInternalAlias() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path target = Files.createDirectory(world.resolve("real"));
        Path alias = world.resolve("alias");
        linkDirectory(alias, target);
        try {
            FileAccess access = fileAccess(world, List.of(""), List.of(), null);
            assertEquals(alias, access.mountPath("alias"));
            FileAccess limited = fileAccess(world, List.of("alias"), List.of(), null);
            assertThrows(AccessDeniedException.class, () -> limited.mountPath("alias"));
        } finally {
            Files.delete(alias);
        }
    }

    @Test
    void physicalScriptsDirectoryKeepsOrdinaryMountLinks() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path scripts = Files.createDirectories(world.resolve("plugins/Skript/scripts"));
        Path source = Files.createDirectory(scripts.resolve("source"));
        Path target = write("world/shared/daily.sk");
        linkDirectory(source.resolve("link"), target.getParent());
        var access = fileAccess(world, List.of(""), List.of(), null);
        assertEquals(List.of(new FileAccess.VisibleChild("link", target.getParent())),
                access.visibleChildren("plugins/Skript/scripts/source"));
        assertEquals(target, access.mountPath("plugins/Skript/scripts/source/link/daily.sk").toRealPath());
        var restricted = fileAccess(world, List.of("plugins/Skript/scripts"), List.of(), null);
        assertTrue(restricted.visibleChildren("plugins/Skript/scripts/source").isEmpty());
        assertThrows(AccessDeniedException.class, () -> restricted.mountPath("plugins/Skript/scripts/source/link/daily.sk"));

        FileAccess.Rename rename = access.preflightRename("plugins/Skript/scripts/source", "plugins/Skript/scripts/moved");
        Files.move(rename.source(), rename.destination());
        assertEquals(target, access.mountPath("plugins/Skript/scripts/moved/link/daily.sk").toRealPath());
    }

    @Test
    void requiresAnExactExternalRootAndAppliesTheMountPolicyToBothNames() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world"));
        Path external = Files.createDirectory(temp.resolve("repository")).toRealPath();
        Path root = Files.createDirectories(world.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(root, external);
        try {
            write("repository/public.sk");
            write("repository/blocked.sk");
            write("repository/excluded/other.sk");
            String mount = "plugins/Skript/scripts";
            FileAccess denied = fileAccess(world, List.of(""), List.of(), null);
            assertThrows(AccessDeniedException.class, () -> denied.mountPath(mount + "/public.sk"));
            FileAccess access = fileAccess(world, List.of(mount + "/public.sk", mount + "/blocked.sk"),
                    List.of("blocked.sk"), external);
            assertEquals(external.resolve("public.sk"), access.mountPath(mount + "/public.sk"));
            assertThrows(AccessDeniedException.class, () -> access.mountPath(mount + "/blocked.sk"));
            FileAccess wrongTarget = fileAccess(world, List.of(""), List.of(), external.getParent());
            assertThrows(AccessDeniedException.class, () -> wrongTarget.mountPath(mount + "/public.sk"));
        } finally {
            Files.delete(root);
        }
    }

    private static FileAccess fileAccess(Path world, List<String> allowed, List<String> blocked, Path external)
            throws IOException {
        return new FileAccess(world, allowed, blocked, external, world.resolve("plugins/McClaude/config.yml"));
    }

    private Path write(String relative) throws IOException {
        Path path = temp.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "# fixture");
    }

    private static void linkDirectory(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException e) {
            if (!System.getProperty("os.name").startsWith("Windows")) {
                throw e;
            }
            // Junctions exercise canonicalization on Windows even without symlink privileges.
            createWindowsJunction(link, target);
        }
    }

    private static void createWindowsJunction(Path link, Path target) throws Exception {
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
