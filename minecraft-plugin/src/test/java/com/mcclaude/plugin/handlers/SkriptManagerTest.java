package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static com.mcclaude.plugin.handlers.SkriptManager.Operation.DISABLE;
import static com.mcclaude.plugin.handlers.SkriptManager.Operation.ENABLE;
import static com.mcclaude.plugin.handlers.SkriptManager.Operation.RELOAD;
import static org.junit.jupiter.api.Assertions.*;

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
        String recordedName = paths.loaderRelativeName(script.toRealPath());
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
        runtime.nextLoad = new SkriptRuntime.Load(1, true,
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
        runtime.nextLoad = new SkriptRuntime.Load(1, true,
                List.of(new SkriptRuntime.Diagnostic("warning", "Unreachable code", 3)));
        JsonObject loaded = manager.mutate(RELOAD, "broken.sk").join();
        assertTrue(loaded.get("success").getAsBoolean());
        assertEquals("succeeded", observed(script(manager.list(), "broken.sk")));
    }

    @Test
    void rejectsZeroFileLoadsAndTracksOnlyTheAttemptedScript() throws IOException {
        write("refused.sk");
        write("untouched.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.nextLoad = new SkriptRuntime.Load(0, true, List.of());
        SkriptManager manager = manager(runtime);
        assertEquals("load_failed", code(manager.mutate(RELOAD, "refused.sk").join()));
        assertEquals("failed", observed(script(manager.list(), "refused.sk")));
        assertEquals("unknown", observed(script(manager.list(), "untouched.sk")));
    }

    @Test
    void failedEnableReportsTheFilenameChangeAndPartialRuntimeState() throws IOException {
        Path disabled = write("-broken.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        runtime.nextLoad = new SkriptRuntime.Load(1, true,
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
        JsonObject failed = manager.mutate(DISABLE, "active.sk").join();
        assertEquals("unload_failed", code(failed));
        assertFalse(failed.get("changed").getAsBoolean());
        assertTrue(Files.exists(file));
        assertFalse(Files.exists(temp.resolve("-active.sk")));

        Path conflicting = write("-active.sk");
        assertEquals("path_conflict", code(manager.mutate(DISABLE, "active.sk").join()));
        assertEquals("conflict", field(script(manager.list(), "active.sk"), "drift"));
        assertTrue(Files.exists(file));
        assertTrue(Files.exists(conflicting));
        for (String invalid : List.of("../active.sk", "folder/../active.sk", "C:/active.sk", "/active.sk", ".git/active.sk", "readme.md")) {
            IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> manager.mutate(RELOAD, invalid));
            assertEquals("invalid_path", code(SkriptManager.failure(bad)));
        }
    }

    @Test
    void serializesConcurrentMutationsUntilLoadCompletes() throws Exception {
        Path file = write("pending.sk");
        FakeRuntime runtime = new FakeRuntime(temp);
        var pending = new CompletableFuture<SkriptRuntime.Load>();
        runtime.pendingLoad = pending;
        SkriptManager manager = manager(runtime);
        SkriptOperationQueue queue = new SkriptOperationQueue(Runnable::run);
        var reload = queue.submit(() -> mutate(manager, RELOAD, "pending.sk"));
        try (var caller = Executors.newSingleThreadExecutor()) {
            var disable = caller.submit(() -> queue.submit(() -> mutate(manager, DISABLE, "pending.sk"))).get();
            assertFalse(reload.isDone());
            assertFalse(disable.isDone());
            assertEquals(List.of("load"), runtime.calls);
            assertTrue(Files.exists(file));

            pending.complete(new SkriptRuntime.Load(1, true, List.of()));
            assertTrue(reload.join().get("success").getAsBoolean());
            assertTrue(disable.join().get("success").getAsBoolean());
            assertEquals(List.of("load", "unload"), runtime.calls);
            assertTrue(Files.exists(temp.resolve("-pending.sk")));
        }
        queue.submit(() -> CompletableFuture.failedFuture(new IllegalStateException("test failure")));
        assertEquals("next", queue.submit(() -> CompletableFuture.completedFuture("next")).join());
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
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), output);
        }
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
        Load nextLoad = new Load(1, true, List.of());
        CompletableFuture<Load> pendingLoad;
        Path lastLoad;
        boolean failUnload;

        FakeRuntime(Path root) {
            this.root = root;
        }

        @Override public Path scriptsRoot() {
            return root;
        }

        @Override public Snapshot snapshot() {
            List<RegisteredScript> scripts = loaded.entrySet().stream()
                    .map(entry -> new RegisteredScript(entry.getKey(), null, entry.getValue()))
                    .toList();
            return new Snapshot(scripts, Set.copyOf(disabled));
        }

        @Override public CompletableFuture<Load> load(Path file, Object previous) {
            calls.add("load");
            lastLoad = file;
            CompletableFuture<Load> loading = pendingLoad == null ? CompletableFuture.completedFuture(nextLoad) : pendingLoad;
            return loading.thenApply(result -> {
                if (previous != null) {
                    loaded.remove(file);
                }
                if (result.reportedFiles() == 1) {
                    loaded.put(file, new Object());
                    disabled.remove(SkriptFiles.disabledName(file));
                }
                return result;
            });
        }

        @Override public Unload unload(Object previous) {
            calls.add("unload");
            if (!failUnload) {
                Path file = loaded.entrySet().stream().filter(entry -> entry.getValue() == previous).findFirst().orElseThrow().getKey();
                loaded.remove(file);
                disabled.add(SkriptFiles.disabledName(file));
            }
            return new Unload(!failUnload, List.of());
        }
    }
}
