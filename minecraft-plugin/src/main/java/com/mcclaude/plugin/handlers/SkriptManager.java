package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;

final class SkriptManager {
    enum Operation { RELOAD, ENABLE, DISABLE }

    private record Observation(Object loaded, String status, Instant at) {}

    private static final class Changes {
        boolean renamed;
        boolean rolledBack;
        boolean runtimeChanged;
    }

    private static final class State {
        final List<Path> disk = new ArrayList<>();
        Object loaded;
        Path loadedPath;
        boolean disabledIndexed;
        boolean multipleLoaded;

        JsonObject json(Path path, Observation observed) {
            JsonObject entry = new JsonObject();
            entry.addProperty("path", SkriptFiles.display(path));
            boolean present = !disk.isEmpty();
            boolean disabled = present && SkriptFiles.isDisabled(disk.getFirst());
            boolean conflict = disk.size() > 1;
            boolean isLoaded = loaded != null;

            JsonObject filesystem = new JsonObject();
            filesystem.addProperty("state", conflict ? "conflict" : !present ? "missing" : disabled ? "disabled" : "enabled");
            JsonArray paths = new JsonArray();
            disk.stream().map(SkriptFiles::display).sorted().forEach(paths::add);
            filesystem.add("paths", paths);
            entry.add("filesystem", filesystem);

            JsonObject runtime = new JsonObject();
            runtime.addProperty("loaded", isLoaded);
            runtime.addProperty("disabled_indexed", disabledIndexed);
            entry.add("runtime", runtime);

            String drift;
            if (conflict || multipleLoaded) {
                drift = "conflict";
            } else if (!present) {
                drift = isLoaded || disabledIndexed ? "runtime_only" : "absent";
            } else if (!isLoaded && !disabledIndexed) {
                drift = "filesystem_only";
            } else if (disabled ? isLoaded : !isLoaded || disabledIndexed) {
                drift = "state_mismatch";
            } else {
                drift = "in_sync";
            }
            entry.addProperty("drift", drift);

            JsonObject observation = new JsonObject();
            if (observed != null && isLoadedGeneration(observed)) {
                observation.addProperty("status", observed.status());
                observation.addProperty("at", observed.at().toString());
            } else {
                observation.addProperty("status", "unknown");
            }
            entry.add("last_observed_load", observation);
            return entry;
        }

        boolean isLoadedGeneration(Observation observed) {
            return loaded == observed.loaded();
        }
    }

    private final SkriptRuntime runtime;
    private final Executor serverThread;
    private final ReentrantLock fileLock;
    private final Map<Path, Observation> observations = new HashMap<>();
    private Path observedRoot;

    SkriptManager(SkriptRuntime runtime, Executor serverThread) {
        this(runtime, serverThread, new ReentrantLock());
    }

    SkriptManager(SkriptRuntime runtime, Executor serverThread, ReentrantLock fileLock) {
        this.runtime = runtime;
        this.serverThread = serverThread;
        this.fileLock = fileLock;
    }

    JsonObject list() throws IOException {
        return list(new SkriptFiles(runtime.scriptsRoot()));
    }

    JsonObject list(SkriptFiles files) throws IOException {
        observeRoot(files);
        Map<Path, State> entries = new HashMap<>();
        for (Path path : files.list()) {
            entries.computeIfAbsent(SkriptFiles.key(path), ignored -> new State()).disk.add(path);
        }
        applyRuntime(files, entries, null);
        files.verifyRoot();
        observations.entrySet().removeIf(observation -> {
            State entry = entries.get(observation.getKey());
            return entry == null || !entry.isLoadedGeneration(observation.getValue());
        });

        JsonArray scripts = new JsonArray();
        entries.entrySet().stream()
                .sorted(Comparator.comparing(entry -> SkriptFiles.display(entry.getKey())))
                .forEach(entry -> scripts.add(entry.getValue().json(entry.getKey(), observations.get(entry.getKey()))));
        JsonObject result = success();
        result.add("scripts", scripts);
        return result;
    }

    CompletableFuture<JsonObject> mutate(Operation operation, String input) throws IOException {
        return mutate(new SkriptFiles(runtime.scriptsRoot()), operation, input);
    }

    CompletableFuture<JsonObject> mutate(SkriptFiles files, Operation operation, String input) throws IOException {
        Path path = SkriptFiles.requestedPath(input);
        if (SkriptFiles.isDisabled(path)) {
            return CompletableFuture.completedFuture(error("script_disabled",
                    "This path is disabled by a directory name or has multiple disabled prefixes"));
        }
        observeRoot(files);
        files.require(path);
        State before = state(files, path);
        Path disabled = SkriptFiles.disabledName(path);

        if (before.disk.size() > 1) {
            return CompletableFuture.completedFuture(result(error("path_conflict",
                    "Both the enabled and disabled filenames exist"), operation, path, before, false, List.of()));
        }
        if (before.multipleLoaded) {
            return CompletableFuture.completedFuture(result(error("runtime_path_conflict",
                    "Skript registered more than one live script for this path"),
                    operation, path, before, false, List.of()));
        }
        if (before.disk.isEmpty() && (operation != Operation.DISABLE || before.loaded == null)) {
            return CompletableFuture.completedFuture(result(error("script_not_found",
                    "The script file is missing"), operation, path, before, false, List.of()));
        }
        if (operation == Operation.DISABLE) {
            return CompletableFuture.completedFuture(disable(files, path, disabled, before));
        }
        boolean disabledFile = before.disk.contains(disabled);
        if (disabledFile && operation == Operation.RELOAD) {
            return CompletableFuture.completedFuture(result(error("script_disabled", "Enable the script before reloading it"),
                    operation, path, before, false, List.of()));
        }
        if (before.loadedPath != null && !before.loadedPath.equals(path)) {
            return CompletableFuture.completedFuture(result(error("runtime_path_conflict",
                    "The live script was loaded from a different filename. Disable it before loading this file"),
                    operation, path, before, false, List.of()));
        }
        if (operation == Operation.ENABLE && !disabledFile && before.loaded != null) {
            return CompletableFuture.completedFuture(result(success(), operation, path, before, false, List.of()));
        }
        if (!files.canLoad()) {
            return CompletableFuture.completedFuture(result(error("skript_root_unsupported",
                    "Skript 2.17.2 cannot load from a scripts root on another Windows volume"),
                    operation, path, before, false, List.of()));
        }

        Changes changes = new Changes();
        try {
            if (disabledFile) {
                files.move(disabled, path, () -> changes.renamed = true);
            }
            return runtime.load(files, path, before.loaded)
                    .handleAsync((load, failure) -> finishLoad(files, operation, path, changes, load, failure), serverThread)
                    .exceptionally(e -> result(failure(e instanceof CompletionException ? e.getCause() : e),
                            operation, path, null, changes, List.of()));
        } catch (IOException | RuntimeException | LinkageError e) {
            return CompletableFuture.completedFuture(afterFailure(files, operation, path, changes, e, List.of()));
        }
    }

    private JsonObject finishLoad(SkriptFiles files, Operation operation, Path path, Changes changes,
                                  SkriptRuntime.Load load, Throwable failure) {
        List<SkriptRuntime.Diagnostic> diagnostics = load == null ? List.of() : load.diagnostics();
        if (load != null) {
            changes.runtimeChanged = load.previousUnloaded() || load.identity() != null;
        }
        if (!fileLock.tryLock()) {
            return result(error("filesystem_busy", "The final state could not be read while the mount was active"),
                    operation, path, null, changes, diagnostics);
        }
        try {
            State after = state(files, path);
            boolean registrationVerified = load != null && load.identity() != null
                    && after.loaded == load.identity() && !after.multipleLoaded;
            boolean knownFailure = failure != null || load == null || !load.completed() || load.reportedFiles() != 1
                    || diagnostics.stream().anyMatch(entry -> entry.severity().equals("error"));
            if (registrationVerified || after.loaded == null) {
                observations.put(path, new Observation(after.loaded, knownFailure ? "failed" : "unknown", Instant.now()));
            }
            JsonObject outcome = knownFailure ? error("load_failed", "Skript reported a load failure")
                    : registrationVerified ? success() : error("load_unverified", "The loader's script identity could not be verified");
            outcome.addProperty("load_outcome", knownFailure ? "failed" : "unknown");
            outcome.addProperty("registration_verified", registrationVerified);
            if (load != null) {
                outcome.addProperty("loader_completed", load.completed());
                outcome.addProperty("loader_reported_files", load.reportedFiles());
            }
            return result(outcome, operation, path, after, changes, diagnostics);
        } catch (IOException | RuntimeException | LinkageError e) {
            return result(failure(e), operation, path, null, changes, diagnostics);
        } finally {
            fileLock.unlock();
        }
    }

    private JsonObject disable(SkriptFiles files, Path path, Path disabled, State before) {
        Changes changes = new Changes();
        List<SkriptRuntime.Diagnostic> diagnostics = List.of();
        try {
            if (before.disk.contains(path)) {
                files.move(path, disabled, () -> changes.renamed = true);
            }
            SkriptRuntime.Unload unload = before.loaded == null
                    ? new SkriptRuntime.Unload(true, List.of()) : runtime.unload(before.loaded);
            diagnostics = unload.diagnostics();
            changes.runtimeChanged = unload.completed() && before.loaded != null;
            State after = state(files, path);
            if (unload.completed() && after.loaded == null) {
                observations.remove(path);
                return result(success(), Operation.DISABLE, path, after, changes, diagnostics);
            }
            JsonObject failure = error("unload_failed", "Skript did not confirm the unload");
            if (changes.renamed && after.loaded != null) {
                try {
                    files.move(disabled, path, () -> changes.rolledBack = true);
                    after = state(files, path);
                } catch (IOException e) {
                    return result(error("unload_rollback_failed", "Skript could not verify restoration of the filename"),
                            Operation.DISABLE, path, null, changes, diagnostics);
                }
            }
            return result(failure, Operation.DISABLE, path, after, changes, diagnostics);
        } catch (IOException | RuntimeException | LinkageError e) {
            return afterFailure(files, Operation.DISABLE, path, changes, e, diagnostics);
        }
    }

    private JsonObject afterFailure(SkriptFiles files, Operation operation, Path path, Changes changes,
                                    Throwable problem, List<SkriptRuntime.Diagnostic> diagnostics) {
        State after = null;
        try {
            after = state(files, path);
        } catch (IOException | RuntimeException | LinkageError ignored) {
            // Keep the steps already committed and return an explicitly unknown final state.
        }
        return result(failure(problem), operation, path, after, changes, diagnostics);
    }

    private void observeRoot(SkriptFiles files) {
        if (!files.root().equals(observedRoot)) {
            observations.clear();
            observedRoot = files.root();
        }
    }

    private State state(SkriptFiles files, Path path) throws IOException {
        files.verifyRoot();
        State entry = new State();
        Path disabled = SkriptFiles.disabledName(path);
        if (files.allowed(path) && files.exists(path)) {
            entry.disk.add(path);
        }
        if (files.allowed(disabled) && files.exists(disabled)) {
            entry.disk.add(disabled);
        }
        applyRuntime(files, Map.of(path, entry), path);
        files.verifyRoot();
        return entry;
    }

    private void applyRuntime(SkriptFiles files, Map<Path, State> entries, Path only) throws IOException {
        SkriptRuntime.Snapshot snapshot = runtime.snapshot();
        for (SkriptRuntime.RegisteredScript entry : snapshot.loaded()) {
            Path location = files.runtimePath(entry.file(), entry.sourceName(), only);
            if (location != null) {
                Path key = SkriptFiles.key(location);
                State state = only == null ? entries.computeIfAbsent(key, ignored -> new State()) : entries.get(only);
                if (state.loaded != null && state.loaded != entry.identity()) {
                    state.multipleLoaded = true;
                } else {
                    state.loaded = entry.identity();
                    state.loadedPath = location;
                }
            }
        }
        for (Path file : snapshot.disabled()) {
            Path location = files.runtimePath(file, null, only);
            if (location != null) {
                Path key = SkriptFiles.key(location);
                State state = only == null ? entries.computeIfAbsent(key, ignored -> new State()) : entries.get(only);
                state.disabledIndexed = true;
            }
        }
    }

    private JsonObject result(JsonObject result, Operation operation, Path path, State state, boolean changed,
                              List<SkriptRuntime.Diagnostic> diagnostics) {
        Changes changes = new Changes();
        changes.runtimeChanged = changed;
        return result(result, operation, path, state, changes, diagnostics);
    }

    private JsonObject result(JsonObject result, Operation operation, Path path, State state, Changes changes,
                              List<SkriptRuntime.Diagnostic> diagnostics) {
        result.addProperty("operation", operation.name().toLowerCase(Locale.ROOT));
        result.addProperty("path", SkriptFiles.display(path));
        result.addProperty("changed", (changes.renamed && !changes.rolledBack) || changes.runtimeChanged);
        result.addProperty("file_renamed", changes.renamed);
        result.addProperty("file_rename_rolled_back", changes.rolledBack);
        result.addProperty("state_known", state != null);
        result.add("script", state == null ? JsonNull.INSTANCE : state.json(path, observations.get(path)));
        JsonArray logs = new JsonArray();
        for (SkriptRuntime.Diagnostic diagnostic : diagnostics) {
            JsonObject entry = new JsonObject();
            entry.addProperty("severity", diagnostic.severity());
            entry.addProperty("message", diagnostic.message());
            if (diagnostic.line() != null) {
                entry.addProperty("line", diagnostic.line());
            }
            logs.add(entry);
        }
        result.add("diagnostics", logs);
        return result;
    }

    static JsonObject success() {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        return result;
    }

    static JsonObject error(String code, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        result.add("error", error);
        return result;
    }

    static JsonObject failure(Throwable error) {
        return switch (error) {
            case SkriptFiles.UnsafePath ignored -> error("unsafe_path", error.getMessage());
            case AccessDeniedException ignored -> error("skript_access_denied", "Denied by McClaude file access policy");
            case FileAlreadyExistsException ignored -> error("path_conflict", "The target filename already exists");
            case NoSuchFileException ignored -> error("script_not_found", "The scripts root or requested file is missing");
            case IllegalArgumentException ignored -> error("invalid_path", "Expected a visible, scripts-folder-relative .sk file");
            case IOException ignored -> error("io_error", "Could not access the Skript scripts folder");
            case LinkageError ignored -> error("skript_api_unavailable", "The installed Skript API could not be linked");
            default -> error("runtime_error", "The Skript operation could not complete");
        };
    }
}
