package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static com.mcclaude.plugin.handlers.SkriptManager.Operation.DISABLE;
import static com.mcclaude.plugin.handlers.SkriptManager.Operation.ENABLE;
import static com.mcclaude.plugin.handlers.SkriptManager.Operation.RELOAD;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SkriptManagerTest {
    @TempDir
    Path temp;

    @Test
    void reconcilesFullTreeWithLiveRegistryIncludingMissingFiles() throws IOException {
        FakeRuntime runtime = new FakeRuntime(temp);
        Path live = write("quests/live.sk");
        write("quests/unloaded.SK");
        Path disabled = write("-disabled.sk");
        write("-archived/nested.sk");
        write("active-with-stale-index.sk");
        write(".git/never.sk");
        write(".vscode/never.sk");
        write("quests/#scratch.sk");
        write("quests/backup.sk~");
        write("quests/readme.md");
        Path missing = write("deleted/orphan.sk");
        runtime.loaded.put(live, new Object());
        runtime.loaded.put(missing, new Object());
        runtime.disabled.add(disabled);
        runtime.disabled.add(temp.resolve("-active-with-stale-index.sk"));
        Files.delete(missing);
        Files.delete(missing.getParent());

        JsonObject list = manager(runtime).list();
        assertEquals(6, list.getAsJsonArray("scripts").size());
        JsonObject registered = script(list, "quests/live.sk");
        assertEquals("in_sync", field(registered, "drift"));
        assertTrue(registered.getAsJsonObject("runtime").get("loaded").getAsBoolean());
        assertEquals("unknown", observed(registered));
        assertFalse(registered.has("source"));

        JsonObject unloaded = script(list, "quests/unloaded.SK");
        assertEquals("filesystem_only", field(unloaded, "drift"));
        assertEquals("unknown", observed(unloaded));

        JsonObject disabledEntry = script(list, "disabled.sk");
        assertEquals("in_sync", field(disabledEntry, "drift"));
        assertEquals("disabled", field(disabledEntry.getAsJsonObject("filesystem"), "state"));
        assertEquals("-disabled.sk", disabledEntry.getAsJsonObject("filesystem").getAsJsonArray("paths").get(0).getAsString());
        assertEquals("disabled", field(script(list, "-archived/nested.sk").getAsJsonObject("filesystem"), "state"));
        assertEquals("state_mismatch", field(script(list, "active-with-stale-index.sk"), "drift"));

        JsonObject orphan = script(list, "deleted/orphan.sk");
        assertEquals("runtime_only", field(orphan, "drift"));
        assertEquals("missing", field(orphan.getAsJsonObject("filesystem"), "state"));
        assertTrue(orphan.getAsJsonObject("runtime").get("loaded").getAsBoolean());
    }

    @Test
    void resolvesSymlinkedRootAndRejectsNestedEscapes() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Path rootLink = temp.resolve("configured");
        linkDirectory(rootLink, repo);
        linkDirectory(repo.resolve("escape"), outside);
        linkDirectory(repo.resolve("alias"), repo);
        Path outsideFile = write("outside/secret.sk");
        Path script = write("repo/quests/live.sk");
        write("repo/-off.sk");
        FakeRuntime runtime = new FakeRuntime(rootLink);
        runtime.loaded.put(script, new Object());
        runtime.loaded.put(outsideFile, new Object());
        runtime.disabled.add(rootLink.resolve("-off.sk"));
        SkriptManager manager = manager(runtime);

        JsonObject list = manager.list();
        assertEquals(2, list.getAsJsonArray("scripts").size());
        assertEquals("in_sync", field(script(list, "quests/live.sk"), "drift"));
        assertEquals("in_sync", field(script(list, "off.sk"), "drift"));
        assertTrue(manager.mutate(RELOAD, "quests/live.sk").join().get("success").getAsBoolean());
        assertEquals(repo.resolve("quests/live.sk").toRealPath(), runtime.lastLoad);
        assertEquals("unsafe_path", code(SkriptManager.failure(
                assertThrows(SkriptFiles.UnsafePath.class, () -> manager.mutate(DISABLE, "escape/secret.sk")))));
        assertEquals("unsafe_path", code(SkriptManager.failure(
                assertThrows(SkriptFiles.UnsafePath.class, () -> manager.mutate(RELOAD, "alias/quests/live.sk")))));
        assertTrue(Files.exists(outsideFile));
    }

    @Test
    void reconcilesSkriptRegistryWhenItsRecordedFileIsWrongForALinkedRoot() throws Exception {
        Path target = Files.createDirectories(temp.resolve("repo/scripts"));
        Path linkedRoot = Files.createDirectories(temp.resolve("plugins/Skript")).resolve("scripts");
        linkDirectory(linkedRoot, target);
        Path script = write("repo/scripts/quests/orphan.sk");
        var paths = new SkriptFiles(linkedRoot);
        String recordedName = linkedRoot.toAbsolutePath().relativize(script.toRealPath()).toString();
        Path incorrect = temp.resolve("wrong/quests/orphan.sk");
        assertEquals(Path.of("quests/orphan.sk"), paths.runtimePath(incorrect, recordedName, null));
        Files.delete(script);
        assertEquals(Path.of("quests/orphan.sk"), paths.runtimePath(incorrect, recordedName, null));
        assertNull(paths.runtimePath(incorrect, "../../../wrong/quests/orphan.sk", null));
    }

    @Test
    void reportsPartialLoadAsFailedEvenWhenSkriptRegistersIt() throws IOException {
        Path file = write("broken.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.nextLoad = new SkriptRuntime.Load(1, true, null, false,
                List.of(new SkriptRuntime.Diagnostic("error", "Can't understand this effect", 4)));
        SkriptManager manager = manager(runtime);

        JsonObject failed = manager.mutate(RELOAD, "broken.sk").join();
        assertEquals("load_failed", code(failed));
        JsonObject diagnostic = failed.getAsJsonArray("diagnostics").get(0).getAsJsonObject();
        assertEquals("error", field(diagnostic, "severity"));
        assertEquals("Can't understand this effect", field(diagnostic, "message"));
        assertEquals(4, diagnostic.get("line").getAsInt());
        assertTrue(failed.getAsJsonObject("script").getAsJsonObject("runtime").get("loaded").getAsBoolean());
        assertEquals("failed", observed(script(manager.list(), "broken.sk")));

        runtime.loaded.put(file, new Object());
        assertEquals("unknown", observed(script(manager.list(), "broken.sk")));
        runtime.nextLoad = new SkriptRuntime.Load(1, true, null, false,
                List.of(new SkriptRuntime.Diagnostic("warning", "Unreachable code", 3)));
        JsonObject loaded = manager.mutate(RELOAD, "broken.sk").join();
        assertTrue(loaded.get("success").getAsBoolean());
        assertTrue(loaded.get("registration_verified").getAsBoolean());
        assertEquals("unknown", field(loaded, "load_outcome"));
        assertEquals("unknown", observed(script(manager.list(), "broken.sk")));
    }

    @Test
    void rejectsZeroFileLoadsAndTracksOnlyTheAttemptedScript() throws IOException {
        write("refused.sk");
        write("untouched.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.nextLoad = new SkriptRuntime.Load(0, true, null, false, List.of());
        SkriptManager manager = manager(runtime);
        assertEquals("load_failed", code(manager.mutate(RELOAD, "refused.sk").join()));
        assertEquals("failed", observed(script(manager.list(), "refused.sk")));
        assertEquals("unknown", observed(script(manager.list(), "untouched.sk")));
    }

    @Test
    void failedEnableReportsTheFilenameChangeAndPartialRuntimeState() throws IOException {
        assumeSecureProvider();
        Path disabled = write("-broken.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.nextLoad = new SkriptRuntime.Load(1, true, null, false,
                List.of(new SkriptRuntime.Diagnostic("error", "Can't understand this effect", 2)));
        JsonObject failed = manager(runtime).mutate(ENABLE, "broken.sk").join();
        assertEquals("load_failed", code(failed));
        assertTrue(failed.get("changed").getAsBoolean());
        assertFalse(Files.exists(disabled));
        JsonObject script = failed.getAsJsonObject("script");
        assertEquals("enabled", field(script.getAsJsonObject("filesystem"), "state"));
        assertTrue(script.getAsJsonObject("runtime").get("loaded").getAsBoolean());
        assertEquals("failed", observed(script));
    }

    @Test
    void togglesFilenameAndSupportsCleaningUpARuntimeOnlyScript() throws IOException {
        assumeSecureProvider();
        Path disabled = write("quests/-daily.sk");
        Path active = disabled.resolveSibling("daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.disabled.add(disabled);
        SkriptManager manager = manager(runtime);
        assertEquals("script_disabled", code(manager.mutate(RELOAD, "quests/daily.sk").join()));

        JsonObject enabled = manager.mutate(ENABLE, "quests\\-daily.sk").join();
        assertTrue(enabled.get("success").getAsBoolean());
        assertTrue(enabled.get("changed").getAsBoolean());
        assertTrue(Files.exists(active));
        assertFalse(Files.exists(disabled));
        assertFalse(manager.mutate(ENABLE, "quests/daily.sk").join().get("changed").getAsBoolean());

        JsonObject unloaded = manager.mutate(DISABLE, "quests/daily.sk").join();
        assertTrue(unloaded.get("success").getAsBoolean());
        assertEquals("in_sync", field(unloaded.getAsJsonObject("script"), "drift"));
        assertFalse(Files.exists(active));
        assertTrue(Files.exists(disabled));
        assertFalse(manager.mutate(DISABLE, "quests/daily.sk").join().get("changed").getAsBoolean());

        manager.mutate(ENABLE, "quests/daily.sk").join();
        Files.delete(active);
        assertEquals("script_not_found", code(manager.mutate(RELOAD, "quests/daily.sk").join()));
        assertTrue(runtime.loaded.containsKey(active));
        JsonObject removed = manager.mutate(DISABLE, "quests/daily.sk").join();
        assertTrue(removed.get("success").getAsBoolean());
        assertFalse(removed.getAsJsonObject("script").getAsJsonObject("runtime").get("loaded").getAsBoolean());
        assertFalse(Files.exists(disabled));
    }

    @Test
    void returnsStructuredErrorsForConflictsInvalidPathsAndUnloadFailure() throws IOException {
        Path file = write("active.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.loaded.put(file, new Object());
        runtime.failUnload = true;
        SkriptManager manager = manager(runtime);
        if (new SkriptFiles(temp).supportsSecureChanges()) {
            JsonObject failed = manager.mutate(DISABLE, "active.sk").join();
            assertEquals("unload_failed", code(failed));
            assertFalse(failed.get("changed").getAsBoolean());
            assertTrue(failed.get("file_rename_rolled_back").getAsBoolean());
            assertTrue(Files.exists(file));
            assertFalse(Files.exists(temp.resolve("-active.sk")));
        }

        Path conflicting = write("-active.sk");
        if (new SkriptFiles(temp).supportsSecureChanges()) {
            assertEquals("rename_destination_exists", code(manager.mutate(DISABLE, "active.sk").join()));
        }
        assertEquals("conflict", field(script(manager.list(), "active.sk"), "drift"));
        assertTrue(Files.exists(file));
        assertTrue(Files.exists(conflicting));
        for (String invalid : List.of("../active.sk", "folder/../active.sk", "C:/active.sk", "/active.sk", ".git/active.sk", "readme.md")) {
            IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> manager.mutate(RELOAD, invalid));
            assertEquals("invalid_path", code(SkriptManager.failure(bad)));
        }
    }

    @Test
    void rejectsWaitingCallsWithoutReleasingTheActiveLoad() throws Exception {
        Path file = write("pending.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        var pending = new CompletableFuture<SkriptRuntime.Load>();
        runtime.pendingLoad = pending;
        SkriptManager manager = manager(runtime);
        SkriptOperations queue = new SkriptOperations(Runnable::run);
        var reload = queue.submit("reload", ignored -> mutate(manager, RELOAD, "pending.sk"),
                name -> fail(), deadline -> fail());
        try (var caller = Executors.newSingleThreadExecutor()) {
            var read = caller.submit(() -> queue.submit("list", ignored -> CompletableFuture.completedFuture("started"),
                    active -> "busy " + active, deadline -> fail())).get();
            assertFalse(reload.isDone());
            assertEquals("busy reload", read.join());
            assertEquals("reload", queue.active());
            assertEquals(List.of("load"), runtime.calls);
            assertTrue(Files.exists(file));

            pending.complete(new SkriptRuntime.Load(1, true, null, false, List.of()));
            assertTrue(reload.join().get("success").getAsBoolean());
            assertNull(queue.active());
        }
        queue.submit("failed", ignored -> CompletableFuture.failedFuture(new IllegalStateException("test failure")),
                name -> fail(), deadline -> fail());
        assertEquals("next", queue.submit("next", ignored -> CompletableFuture.completedFuture("next"),
                name -> fail(), deadline -> fail()).join());
    }

    @Test
    void acceptedDeadlineKeepsTheLaneUntilTheNativeOperationSettles() throws Exception {
        SkriptOperations queue = new SkriptOperations(Runnable::run, Duration.ofMillis(50));
        var nativeResult = new CompletableFuture<String>();
        var accepted = queue.submit("reload", ignored -> nativeResult, name -> fail(),
                deadline -> deadline.started() ? "pending" : "not started");
        assertEquals("pending", accepted.get(2, TimeUnit.SECONDS));
        assertTrue(queue.overdue());
        assertEquals("reload", queue.active());
        assertEquals("busy", queue.submit("disable", ignored -> fail(), name -> "busy",
                deadline -> fail()).join());
        nativeResult.complete("settled");
        assertNull(queue.active());
        assertEquals("pending", accepted.join());
    }

    @Test
    void shutdownSettlesTheCallerAndRetiresVerificationWithoutCancellingNativeLoad() throws Exception {
        Path path = write("shutdown.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.loaded.put(path, new Object());
        var nativeResult = new CompletableFuture<SkriptRuntime.Load>();
        runtime.pendingLoad = nativeResult;
        List<Runnable> scheduled = new ArrayList<>();
        var manager = new SkriptManager(runtime, scheduled::add);
        var queue = new SkriptOperations(Runnable::run);
        var source = new SkriptFiles(temp);

        var response = queue.submit("reload", attempt -> {
            try {
                return manager.mutate(source, RELOAD, "shutdown.sk", attempt);
            } catch (IOException e) {
                return CompletableFuture.failedFuture(e);
            }
        }, name -> fail(), deadline -> {
            assertTrue(deadline.disabled() && deadline.started());
            assertTrue(deadline.attempt().retired());
            return deadline.attempt().pendingResult();
        });
        queue.shutdown();
        var interrupted = response.get(2, TimeUnit.SECONDS);
        assertNull(queue.active());
        assertFalse(interrupted.get("state_known").getAsBoolean());
        assertTrue(interrupted.get("unload_completed").getAsBoolean());
        assertFalse(nativeResult.isDone());
        assertTrue(nativeResult.complete(new SkriptRuntime.Load(1, true, null, false, List.of())));
        assertTrue(scheduled.isEmpty());
        assertSame(interrupted, response.join());
    }

    @Test
    void shutdownMarksQueuedWorkAsNeverStarted() {
        List<Runnable> scheduled = new ArrayList<>();
        var queue = new SkriptOperations(scheduled::add);
        var response = queue.<String>submit("reload", attempt -> fail(), name -> fail(),
                deadline -> deadline.disabled() && !deadline.started() ? "not started" : fail());
        queue.shutdown();
        scheduled.getFirst().run();
        assertEquals("not started", response.join());
        assertNull(queue.active());
    }

    @Test
    void aQueuedDeadlinePreventsLateStart() throws Exception {
        List<Runnable> scheduled = new ArrayList<>();
        SkriptOperations queue = new SkriptOperations(scheduled::add, Duration.ofMillis(50));
        var expired = queue.<String>submit("reload", ignored -> fail(), name -> fail(),
                deadline -> deadline.started() ? "pending" : "not started");
        assertEquals("not started", expired.get(2, TimeUnit.SECONDS));
        scheduled.getFirst().run();
        assertNull(queue.active());
    }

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
    void secureMutationProbeFailureLeavesAnExecuteOnlyAncestorListable() throws Exception {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path script = write("locked/scripts/daily.sk");
        Path ancestor = temp.resolve("locked");
        var original = Files.getPosixFilePermissions(ancestor);
        try {
            Files.setPosixFilePermissions(ancestor, PosixFilePermissions.fromString("--x------"));
            assumeTrue(!Files.isReadable(ancestor));
            SkriptFiles scripts = new SkriptFiles(script.getParent());
            assertEquals(List.of(Path.of("daily.sk")), scripts.list());
            assertFalse(scripts.supportsSecureChanges());
        } finally {
            Files.setPosixFilePermissions(ancestor, original);
        }
    }

    @Test
    void reloadIgnoresAnUnusedSiblingAndRenameReportsItsOccupiedDestination() throws Exception {
        Path active = write("daily.sk");
        Path occupied = Files.createDirectory(temp.resolve("-daily.sk"));
        SkriptManager manager = manager(new FakeRuntime(temp));
        assertEquals("daily.sk", field(script(manager.list(), "daily.sk"), "path"));
        assertTrue(manager.mutate(RELOAD, "daily.sk").join().get("success").getAsBoolean());
        if (new SkriptFiles(temp).supportsSecureChanges()) {
            assertEquals("rename_destination_exists", code(manager.mutate(DISABLE, "daily.sk").join()));
            assertTrue(Files.exists(active));
        }
        Files.delete(occupied);
        Path target = Files.createDirectory(temp.resolve("other"));
        linkDirectory(occupied, target);
        try {
            assertTrue(manager.mutate(RELOAD, "daily.sk").join().get("success").getAsBoolean());
            if (new SkriptFiles(temp).supportsSecureChanges()) {
                assertEquals("rename_destination_exists", code(manager.mutate(DISABLE, "daily.sk").join()));
            }
        } finally {
            Files.delete(occupied);
        }
    }

    @Test
    void reloadRejectsTwoAuthorizedRegularNamesBeforeCallingTheLoader() throws Exception {
        write("daily.sk");
        write("-daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        SkriptManager manager = manager(runtime);
        JsonObject reload = manager.mutate(RELOAD, "daily.sk").join();
        assertEquals("path_conflict", code(reload));
        assertEquals("conflict", field(reload.getAsJsonObject("script"), "drift"));
        assertTrue(runtime.calls.isEmpty());

        var access = fileAccess(temp, List.of(""), List.of("-daily.sk"), null);
        var authorized = new SkriptFiles(temp, access);
        assertTrue(manager.mutate(authorized, RELOAD, "daily.sk").join().get("success").getAsBoolean());
    }

    @Test
    void failedLoadRecordsAnUnattributedRegistryChangeAndAttempt() throws Exception {
        write("daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.failBeforeLoadCallback = true;
        var manager = manager(runtime);
        JsonObject result = manager.mutate(RELOAD, "daily.sk").join();
        assertEquals("load_failed", code(result));
        assertFalse(result.get("registration_verified").getAsBoolean());
        assertTrue(result.get("state_known").getAsBoolean());
        assertTrue(result.get("runtime_state_changed").getAsBoolean());
        assertTrue(result.get("changed").isJsonNull());
        JsonObject script = result.getAsJsonObject("script");
        assertTrue(script.getAsJsonObject("runtime").get("loaded").getAsBoolean());
        assertEquals("failed", observed(script));
        assertFalse(script.getAsJsonObject("last_observed_load").get("generation_verified").getAsBoolean());
        assertEquals(script.get("last_observed_load"), script(manager.list(), "daily.sk").get("last_observed_load"));

        runtime.failBeforeLoadCallback = false;
        JsonObject retried = manager.mutate(RELOAD, "daily.sk").join();
        assertTrue(retried.get("changed").getAsBoolean());
        assertTrue(retried.get("registration_verified").getAsBoolean());
        assertTrue(retried.getAsJsonObject("script").getAsJsonObject("last_observed_load")
                .get("generation_verified").getAsBoolean());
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
    void physicalScriptsDirectoryKeepsOrdinaryMountLinksAndSkipsThemInSkript() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world")).toRealPath();
        Path scripts = Files.createDirectories(world.resolve("plugins/Skript/scripts"));
        Path source = Files.createDirectory(scripts.resolve("source"));
        Path target = write("world/shared/daily.sk");
        linkDirectory(source.resolve("link"), target.getParent());
        var access = fileAccess(world, List.of(""), List.of(), null);
        assertEquals(List.of(new FileAccess.VisibleChild("link", target.getParent())),
                access.visibleChildren("plugins/Skript/scripts/source"));
        assertEquals(target, access.mountPath("plugins/Skript/scripts/source/link/daily.sk").toRealPath());
        assertTrue(new SkriptFiles(scripts, access).list().isEmpty());
        var restricted = fileAccess(world, List.of("plugins/Skript/scripts"), List.of(), null);
        assertTrue(restricted.visibleChildren("plugins/Skript/scripts/source").isEmpty());
        assertThrows(AccessDeniedException.class, () -> restricted.mountPath("plugins/Skript/scripts/source/link/daily.sk"));

        FileAccess.Rename rename = access.preflightRename("plugins/Skript/scripts/source", "plugins/Skript/scripts/moved");
        Files.move(rename.source(), rename.destination());
        assertEquals(target, access.mountPath("plugins/Skript/scripts/moved/link/daily.sk").toRealPath());
        assertTrue(new SkriptFiles(scripts, access).list().isEmpty());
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
    void schedulerRejectionAndMountLockPreserveSettledNativeProgress() throws Exception {
        Path path = write("daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.loaded.put(path, new Object());
        runtime.nextLoad = new SkriptRuntime.Load(1, true, null, false,
                List.of(new SkriptRuntime.Diagnostic("warning", "fixture diagnostic", 2)));
        var rejected = new SkriptManager(runtime, ignored -> { throw new RejectedExecutionException(); });
        JsonObject first = rejected.mutate(RELOAD, "daily.sk").join();
        assertEquals("runtime_error", code(first));
        assertSettled(first);
        write("other.sk");
        var noObservedChange = new FakeRuntime(temp);
        noObservedChange.nextLoad = new SkriptRuntime.Load(0, false, null, false, List.of());
        var unverified = new SkriptManager(noObservedChange, ignored -> { throw new RejectedExecutionException(); });
        JsonObject unknown = unverified.mutate(RELOAD, "other.sk").join();
        assertTrue(unknown.get("changed").isJsonNull());
        assertFalse(unknown.get("state_known").getAsBoolean());

        var lock = new ReentrantLock();
        var manager = new SkriptManager(runtime, Runnable::run, lock);
        runtime.pendingLoad = new CompletableFuture<>();
        var response = manager.mutate(RELOAD, "daily.sk");
        lock.lock();
        try (var thread = Executors.newSingleThreadExecutor()) {
            thread.submit(() -> runtime.pendingLoad.complete(runtime.nextLoad)).get();
            JsonObject second = response.get(2, TimeUnit.SECONDS);
            assertEquals("filesystem_busy", code(second));
            assertSettled(second);
        } finally {
            lock.unlock();
        }
    }

    @Test
    void disableCancelsOnlyVerificationAfterTheNativeFutureSettles() throws Exception {
        Path path = write("daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.loaded.put(path, new Object());
        runtime.pendingLoad = new CompletableFuture<>();
        List<Runnable> scheduled = new ArrayList<>();
        var manager = new SkriptManager(runtime, scheduled::add);
        var attempt = new SkriptOperations.Attempt();
        var result = manager.mutate(new SkriptFiles(temp), RELOAD, "daily.sk", attempt);
        attempt.pause();
        assertFalse(result.isDone());
        runtime.pendingLoad.complete(new SkriptRuntime.Load(1, true, null, false,
                List.of(new SkriptRuntime.Diagnostic("warning", "fixture diagnostic", 2))));
        JsonObject interrupted = result.get(2, TimeUnit.SECONDS);
        assertEquals("skript_verification_interrupted", code(interrupted));
        assertSettled(interrupted);
        assertTrue(scheduled.isEmpty());
    }

    private static void assertSettled(JsonObject result) {
        assertTrue(result.get("changed").getAsBoolean());
        assertTrue(result.get("unload_completed").getAsBoolean());
        assertTrue(result.get("loader_completed").getAsBoolean());
        assertEquals(1, result.get("loader_reported_files").getAsInt());
        assertEquals(1, result.getAsJsonArray("diagnostics").size());
        assertFalse(result.get("state_known").getAsBoolean());
        assertFalse(result.get("registration_verified").getAsBoolean());
    }

    @Test
    void finalizationRequiresIndependentIdentityInBothPublicViews() throws IOException {
        write("daily.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        var manager = manager(runtime);
        runtime.onlyInNameIndex = true;
        assertEquals("load_unverified", code(manager.mutate(RELOAD, "daily.sk").join()));
        runtime.onlyInNameIndex = false;
        runtime.wrongNameIndex = true;
        assertEquals("load_unverified", code(manager.mutate(RELOAD, "daily.sk").join()));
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
            assertThrows(AccessDeniedException.class, () -> new SkriptFiles(root, denied));
            FileAccess access = fileAccess(world, List.of(mount + "/public.sk", mount + "/blocked.sk"),
                    List.of("blocked.sk"), external);
            var scripts = new SkriptFiles(root, access);
            assertEquals(external.resolve("public.sk"), access.mountPath(mount + "/public.sk"));
            assertEquals(List.of(Path.of("public.sk")), scripts.list());
            assertThrows(AccessDeniedException.class, () -> access.mountPath(mount + "/blocked.sk"));
            assertThrows(AccessDeniedException.class, () -> scripts.require(Path.of("blocked.sk")));
            assertThrows(AccessDeniedException.class, () -> scripts.move(Path.of("public.sk"), Path.of("-public.sk"), () -> fail()));
            FileAccess wrongTarget = fileAccess(world, List.of(""), List.of(), external.getParent());
            assertThrows(AccessDeniedException.class, () -> new SkriptFiles(root, wrongTarget));
        } finally {
            Files.delete(root);
        }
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
    void reportsCommittedRenameEvenWhenLoadingOrReadingFinalStateThrows() throws IOException {
        assumeSecureProvider();
        write("-ready.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.failLoadSetup = true;
        JsonObject enable = manager(runtime).mutate(ENABLE, "ready.sk").join();
        assertEquals("io_error", code(enable));
        assertTrue(enable.get("changed").getAsBoolean());
        assertTrue(enable.get("file_renamed").getAsBoolean());
        assertTrue(enable.get("state_known").getAsBoolean());
        assertEquals("enabled", field(enable.getAsJsonObject("script").getAsJsonObject("filesystem"), "state"));

        Path path = write("live.sk");
        runtime.loaded.put(path, new Object());
        runtime.failSnapshotAfterUnload = true;
        JsonObject disable = manager(runtime).mutate(DISABLE, "live.sk").join();
        assertEquals("runtime_error", code(disable));
        assertTrue(disable.get("changed").getAsBoolean());
        assertTrue(disable.get("file_renamed").getAsBoolean());
        assertFalse(disable.get("state_known").getAsBoolean());
        assertTrue(disable.get("script").isJsonNull());
        assertTrue(Files.exists(path.resolveSibling("-live.sk")));
    }

    @Test
    void flagsDistinctRegistryIdentitiesAtTheSamePathAndRejectsAnUnverifiedLoad() throws IOException {
        Path path = write("same.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.loaded.put(path, new Object());
        runtime.extra = new SkriptRuntime.RegisteredScript(path, "same.sk", new Object());
        var manager = manager(runtime);
        assertEquals("conflict", field(script(manager.list(), "same.sk"), "drift"));
        assertEquals("runtime_path_conflict", code(manager.mutate(RELOAD, "same.sk").join()));

        runtime.extra = null;
        runtime.reportWrongIdentity = true;
        JsonObject result = manager.mutate(RELOAD, "same.sk").join();
        assertEquals("load_unverified", code(result));
        assertFalse(result.get("registration_verified").getAsBoolean());
        assertEquals("unknown", observed(result.getAsJsonObject("script")));
    }

    @Test
    void discoveryAndMutationUseTheSamePlatformComponentPolicy() throws IOException {
        FakeRuntime runtime = new FakeRuntime(temp);
        SkriptManager manager = manager(runtime);
        if (System.getProperty("os.name").startsWith("Windows")) {
            Path file = write("hidden/daily.sk");
            Files.getFileAttributeView(file.getParent(), DosFileAttributeView.class).setHidden(true);
            assertTrue(manager.list().getAsJsonArray("scripts").isEmpty());
            assertThrows(SkriptFiles.UnsafePath.class, () -> manager.mutate(RELOAD, "hidden/daily.sk"));
        } else {
            write("archive./daily.sk");
            assertEquals("archive./daily.sk", field(script(manager.list(), "archive./daily.sk"), "path"));
            assertTrue(manager.mutate(RELOAD, "archive./daily.sk").join().get("success").getAsBoolean());
        }
    }

    @Test
    void rejectsRootReplacementAndNeverFollowsALinkDuringSecureReadOrMove() throws Exception {
        assumeSecureProvider();
        Path original = Files.createDirectory(temp.resolve("scripts"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Path secret = write("outside/secret.sk");
        var secured = new SecureScriptDirectory(original.toRealPath());
        Files.move(original, temp.resolve("original"));
        linkDirectory(original, outside);
        assertThrows(IOException.class, () -> secured.read(Path.of("secret.sk"), source -> fail()));
        assertThrows(IOException.class, () -> secured.move(Path.of("secret.sk"), Path.of("-secret.sk"), () -> fail()));
        assertTrue(Files.exists(secret));
    }

    private void assumeSecureProvider() throws IOException {
        assumeTrue(new SkriptFiles(temp).supportsSecureChanges());
    }

    @Test
    void advertisesOnlyTheExactSupportedVersionAndExplainsUnavailableStates() {
        for (String version : List.of("2.17.1", "2.17.3", "2.17.2-nightly", "2.17")) {
            SkriptSupport support = SkriptSupport.detect(version, true);
            assertEquals("unsupported_skript_version", code(support.error()));
            assertFalse(support.capabilities().getAsJsonObject("skript").get("available").getAsBoolean());
            assertTrue(support.capabilities().getAsJsonObject("skript").getAsJsonArray("tools").isEmpty());
        }
        assertEquals("skript_not_installed", code(SkriptSupport.detect(null, false).error()));
        assertEquals("skript_not_enabled", code(SkriptSupport.detect("2.17.2", false).error()));
        JsonObject support = SkriptSupport.detect("2.17.2", true).capabilities().getAsJsonObject("skript");
        assertTrue(support.get("available").getAsBoolean());
        assertEquals(4, support.getAsJsonArray("tools").size());
        JsonObject limited = SkriptSupport.detect("2.17.2", true)
                .capabilities(Map.of("reload_skript", "skript_root_unsupported"), "list_skripts").getAsJsonObject("skript");
        assertEquals(3, limited.getAsJsonArray("tools").size());
        assertEquals("list_skripts", field(limited, "active_operation"));
        assertEquals("skript_root_unsupported", field(
                limited.getAsJsonObject("per_tool").getAsJsonObject("reload_skript"), "unavailable_reason"));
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

    private static SkriptManager manager(FakeRuntime runtime) {
        return new SkriptManager(runtime, Runnable::run);
    }

    private static CompletableFuture<JsonObject> mutate(SkriptManager manager, SkriptManager.Operation operation, String path) {
        try {
            return manager.mutate(operation, path);
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static JsonObject script(JsonObject result, String path) {
        for (var item : result.getAsJsonArray("scripts")) {
            JsonObject entry = item.getAsJsonObject();
            if (path.equals(field(entry, "path"))) {
                return entry;
            }
        }
        return fail("Missing script " + path + " in " + result);
    }

    private static String observed(JsonObject script) {
        return field(script.getAsJsonObject("last_observed_load"), "status");
    }

    private static String code(JsonObject result) {
        assertFalse(result.get("success").getAsBoolean());
        return field(result.getAsJsonObject("error"), "code");
    }

    private static String field(JsonObject object, String field) {
        return object.get(field).getAsString();
    }

    private static final class FakeRuntime implements SkriptRuntime {
        final Path root;
        final Map<Path, Object> loaded = new HashMap<>();
        final Set<Path> disabled = new HashSet<>();
        final List<String> calls = new ArrayList<>();
        Load nextLoad = new Load(1, true, null, false, List.of());
        CompletableFuture<Load> pendingLoad;
        Path lastLoad;
        boolean failUnload;
        boolean failLoadSetup;
        boolean failBeforeLoadCallback;
        boolean failSnapshotAfterUnload;
        boolean unloading;
        boolean reportWrongIdentity;
        boolean onlyInNameIndex;
        boolean wrongNameIndex;
        RegisteredScript extra;

        FakeRuntime(Path root) {
            this.root = root;
        }

        @Override public Path scriptsRoot() {
            return root;
        }

        @Override public Snapshot snapshot(Path lookup) {
            if (unloading && failSnapshotAfterUnload) {
                throw new IllegalStateException("fixture");
            }
            List<RegisteredScript> scripts = new ArrayList<>(loaded.entrySet().stream()
                    .map(entry -> new RegisteredScript(entry.getKey(), null, entry.getValue()))
                    .toList());
            if (extra != null) {
                scripts.add(extra);
            }
            Object name = lookup == null ? null : loaded.entrySet().stream()
                    .filter(entry -> entry.getKey().endsWith(lookup))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            return new Snapshot(scripts, Set.copyOf(disabled), onlyInNameIndex ? List.of() : List.copyOf(loaded.values()),
                    wrongNameIndex ? new Object() : name);
        }

        @Override public CompletableFuture<Load> load(SkriptFiles files, Path path, Object previous, Runnable unloaded) throws IOException {
            Path file = files.regularFile(path);
            if (failLoadSetup) {
                throw new IOException("fixture");
            }
            calls.add("load");
            lastLoad = file;
            if (previous != null) {
                unloaded.run();
            }
            CompletableFuture<Load> loading = pendingLoad == null ? CompletableFuture.completedFuture(nextLoad) : pendingLoad;
            return loading.thenApply(result -> {
                if (previous != null) {
                    loaded.remove(file);
                }
                if (failBeforeLoadCallback) {
                    loaded.put(file, new Object());
                    return new Load(0, false, null, previous != null,
                            List.of(new Diagnostic("error", "A preceding global load callback failed", null)));
                }
                Object identity = null;
                if (result.reportedFiles() == 1) {
                    identity = new Object();
                    loaded.put(file, identity);
                    disabled.remove(SkriptFiles.disabledName(file));
                }
                return new Load(result.reportedFiles(), result.completed(),
                        reportWrongIdentity ? new Object() : identity, previous != null, result.diagnostics());
            });
        }

        @Override public Unload unload(Object previous) {
            calls.add("unload");
            unloading = true;
            if (!failUnload) {
                Path file = loaded.entrySet().stream().filter(entry -> entry.getValue() == previous).findFirst().orElseThrow().getKey();
                loaded.remove(file);
                disabled.add(SkriptFiles.disabledName(file));
            }
            return new Unload(!failUnload, List.of());
        }
    }
}
