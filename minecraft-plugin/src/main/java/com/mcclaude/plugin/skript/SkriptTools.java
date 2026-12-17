package com.mcclaude.plugin.skript;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.files.FileAccess;
import com.mcclaude.plugin.worldedit.FeatureCapabilities;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

public final class SkriptTools {
    private record Availability(SkriptFiles files, Map<String, String> unavailable) {}

    private final McClaudePlugin plugin;
    private final FeatureCapabilities featureCapabilities;
    private final Executor serverThread;
    private final SkriptOperations operations;
    private Plugin skriptPlugin;
    private Skript217Runtime runtime;
    private SkriptManager manager;
    private boolean apiUnavailable;
    private volatile JsonObject lastCapabilities;

    public SkriptTools(McClaudePlugin plugin) {
        this.plugin = plugin;
        this.featureCapabilities = new FeatureCapabilities(plugin);
        serverThread = task -> Bukkit.getScheduler().runTask(plugin, task);
        operations = new SkriptOperations(serverThread);
        // Register lifecycle observers during soft-dependency enable, before Skript starts its delayed load.
        SkriptSupport support = support();
        lastCapabilities = support.capabilities(unavailable("skript_initializing").unavailable(), null);
        // The constructor runs on plugin enable, so optional APIs may not be ready yet.
    }

    private SkriptSupport support() {
        Plugin installed = Bukkit.getPluginManager().getPlugin("Skript");
        SkriptSupport support = SkriptSupport.detect(installed == null ? null : installed.getDescription().getVersion(),
                installed != null && installed.isEnabled());
        if (skriptPlugin != installed || support.unavailableReason() != null) {
            closeRuntime();
            skriptPlugin = installed;
            apiUnavailable = false;
        }
        if (support.unavailableReason() != null) {
            return support;
        }
        if (runtime == null && !apiUnavailable) {
            try {
                runtime = new Skript217Runtime(installed);
                manager = new SkriptManager(runtime, serverThread, plugin.getFileLock());
            } catch (ClassCastException | LinkageError e) {
                apiUnavailable = true;
            }
        }
        return apiUnavailable ? new SkriptSupport(support.version(), true, "skript_api_unavailable") : support;
    }

    public void shutdown() {
        try {
            operations.shutdown();
        } finally {
            closeRuntime();
        }
    }

    private void closeRuntime() {
        if (runtime != null) {
            runtime.close();
            runtime = null;
            manager = null;
        }
    }

    public void handle(String type, JsonObject data, Consumer<JsonObject> reply) {
        CompletableFuture<JsonObject> response;
        if (type.equals("get_server_capabilities")) {
            String active = operations.active();
            if (active == null) {
                response = CompletableFuture.supplyAsync(this::capabilities, serverThread);
            } else {
                response = CompletableFuture.supplyAsync(() -> {
                    JsonObject snapshot = lastCapabilities.deepCopy();
                    snapshot.getAsJsonObject("skript").addProperty("active_operation", active);
                    snapshot.getAsJsonObject("skript").addProperty("operation_overdue", operations.overdue());
                    featureCapabilities.addTo(snapshot);
                    return snapshot;
                }, serverThread);
            }
        } else {
            response = operations.submit(type, attempt -> run(type, data, attempt), this::busy, SkriptTools::deadline);
        }
        response.whenComplete((result, failure) -> {
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
                result = SkriptManager.failure(cause);
            }
            reply.accept(result);
        });
    }

    private JsonObject busy(String active) {
        JsonObject result = SkriptManager.error("skript_busy", "A Skript operation is in progress");
        result.addProperty("active_operation", active);
        result.addProperty("retryable", true);
        result.addProperty("operation_overdue", operations.overdue());
        return result;
    }

    private static JsonObject deadline(SkriptOperations.Deadline deadline) {
        if (!deadline.started()) {
            JsonObject result = SkriptManager.error("skript_operation_not_started", deadline.disabled()
                    ? "McClaude shut down before starting the operation"
                    : "The operation expired before the server could start it");
            result.addProperty("retryable", true);
            return result;
        }
        JsonObject progress = deadline.attempt().pendingResult();
        if (progress == null) {
            progress = SkriptManager.error("skript_operation_pending", "The operation is still in progress");
            progress.addProperty("operation_pending", true);
            progress.addProperty("state_known", false);
            progress.addProperty("registration_verified", false);
        }
        if (deadline.disabled()) {
            progress.add("error", SkriptManager.error("skript_verification_interrupted",
                    "McClaude shut down before verification. The operation may have run.").get("error"));
        }
        return progress;
    }

    private JsonObject capabilities() {
        SkriptSupport support = support();
        if (support.unavailableReason() != null) {
            return rememberCapabilities(support, Map.of());
        }
        var lock = plugin.getFileLock();
        if (!lock.tryLock()) {
            return rememberCapabilities(support, unavailable("filesystem_busy").unavailable());
        }
        try {
            return rememberCapabilities(support, availability().unavailable());
        } finally {
            lock.unlock();
        }
    }

    private JsonObject rememberCapabilities(SkriptSupport support, Map<String, String> unavailable) {
        JsonObject result = support.capabilities(unavailable, operations.active());
        lastCapabilities = result;
        featureCapabilities.addTo(result);
        return result;
    }

    private Availability availability() {
        String initializing = runtime.startupUnavailableReason();
        if (initializing != null) {
            return unavailable(initializing);
        }
        Path server = plugin.getServer().getWorldContainer().toPath();
        SkriptFiles files;
        try {
            FileAccess access = new FileAccess(server, plugin.getAllowedPaths(), plugin.getBlockedFiles(),
                    plugin.getExternalSkriptRoot(), plugin.getConfigurationPath());
            files = new SkriptFiles(runtime.scriptsRoot(), access);
            if (!files.mayList(Path.of(""))) {
                return unavailable("skript_access_denied");
            }
        } catch (AccessDeniedException e) {
            return unavailable("skript_access_denied");
        } catch (NoSuchFileException e) {
            return unavailable("skript_root_missing");
        } catch (IOException e) {
            return unavailable("skript_root_unavailable");
        }

        Map<String, String> unavailable = new HashMap<>();
        if (!files.supportsSecureChanges()) {
            String loading = files.canLoad() ? "skript_secure_directory_unavailable" : "skript_root_unsupported";
            unavailable.put("disable_skript", "skript_secure_directory_unavailable");
            unavailable.put("enable_skript", loading);
            unavailable.put("reload_skript", loading);
            return new Availability(files, unavailable);
        }
        String loading = null;
        try {
            if (!files.canLoad()) {
                loading = "skript_root_unsupported";
            } else if (!runtime.prepareCarrier(server, files)) {
                loading = "skript_secure_loader_unavailable";
            }
        } catch (IOException | UnsupportedOperationException e) {
            loading = "skript_secure_loader_unavailable";
        }
        if (loading != null) {
            unavailable.put("enable_skript", loading);
            unavailable.put("reload_skript", loading);
        }
        return new Availability(files, unavailable);
    }

    private static Availability unavailable(String reason) {
        Map<String, String> unavailable = new HashMap<>();
        for (String tool : SkriptSupport.TOOLS) {
            unavailable.put(tool, reason);
        }
        return new Availability(null, unavailable);
    }

    private CompletableFuture<JsonObject> run(String type, JsonObject data, SkriptOperations.Attempt attempt) {
        var lock = plugin.getFileLock();
        if (!lock.tryLock()) {
            return CompletableFuture.completedFuture(SkriptManager.error("filesystem_busy", "A mounted file request is in progress"));
        }
        try {
            SkriptSupport support = support();
            if (support.unavailableReason() != null) {
                rememberCapabilities(support, Map.of());
                return CompletableFuture.completedFuture(support.error());
            }
            Availability availability = availability();
            rememberCapabilities(support, availability.unavailable());
            String reason = availability.unavailable().get(type);
            if (reason != null) {
                JsonObject result = support.error(reason);
                if (reason.equals("skript_initializing") || reason.equals("skript_startup_unknown")) {
                    result.addProperty("retryable", true);
                }
                return CompletableFuture.completedFuture(result);
            }
            if (type.equals("list_skripts")) {
                return CompletableFuture.completedFuture(manager.list(availability.files()));
            }
            SkriptManager.Operation operation = switch (type) {
                case "reload_skript" -> SkriptManager.Operation.RELOAD;
                case "enable_skript" -> SkriptManager.Operation.ENABLE;
                case "disable_skript" -> SkriptManager.Operation.DISABLE;
                default -> throw new IllegalStateException("Unknown Skript operation");
            };
            JsonElement value = data.get("path");
            String path = value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    ? value.getAsString() : null;
            return manager.mutate(availability.files(), operation, path, attempt);
        } catch (IOException | IllegalArgumentException e) {
            return CompletableFuture.completedFuture(SkriptManager.failure(e));
        } catch (LinkageError e) {
            apiUnavailable = true;
            return CompletableFuture.completedFuture(SkriptManager.failure(e));
        } finally {
            lock.unlock();
        }
    }
}
