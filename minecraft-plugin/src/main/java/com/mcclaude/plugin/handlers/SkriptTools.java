package com.mcclaude.plugin.handlers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.WebSocketClient;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

public final class SkriptTools {
    // Leave room for the plugin to send its response within the relay's 30-second RPC deadline.
    private static final long QUEUE_WAIT_NANOS = Duration.ofSeconds(25).toNanos();
    private final Executor serverThread;
    private final SkriptOperationQueue queue;
    private Plugin skriptPlugin;
    private SkriptManager manager;
    private boolean apiUnavailable;

    public SkriptTools(McClaudePlugin plugin) {
        serverThread = task -> Bukkit.getScheduler().runTask(plugin, task);
        queue = new SkriptOperationQueue(serverThread);
    }

    private SkriptSupport support() {
        Plugin installed = Bukkit.getPluginManager().getPlugin("Skript");
        SkriptSupport support = SkriptSupport.detect(installed == null ? null : installed.getDescription().getVersion(),
                installed != null && installed.isEnabled());
        if (skriptPlugin != installed || support.unavailableReason() != null) {
            skriptPlugin = installed;
            manager = null;
            apiUnavailable = false;
        }
        if (support.unavailableReason() != null) {
            return support;
        }
        if (manager == null && !apiUnavailable) {
            try {
                SkriptRuntime runtime = new Skript217Runtime(installed);
                runtime.scriptsRoot();
                runtime.snapshot();
                manager = new SkriptManager(runtime, serverThread);
            } catch (ClassCastException | LinkageError e) {
                apiUnavailable = true;
            }
        }
        return apiUnavailable ? new SkriptSupport(support.version(), true, "skript_api_unavailable") : support;
    }

    public void handle(String id, String type, JsonObject data, WebSocketClient client) {
        CompletableFuture<JsonObject> response;
        if (type.equals("get_server_capabilities")) {
            response = CompletableFuture.supplyAsync(() -> support().capabilities(), serverThread);
        } else {
            long submitted = System.nanoTime();
            response = queue.submit(() -> {
                if (System.nanoTime() - submitted >= QUEUE_WAIT_NANOS) {
                    return CompletableFuture.completedFuture(SkriptManager.error("skript_busy", "The operation expired in the Skript queue"));
                }
                return run(type, data);
            });
        }
        response.whenComplete((result, failure) -> {
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
                result = SkriptManager.failure(cause);
            }
            client.sendResult(id, result);
        });
    }

    private CompletableFuture<JsonObject> run(String type, JsonObject data) {
        try {
            SkriptSupport support = support();
            if (support.unavailableReason() != null) {
                return CompletableFuture.completedFuture(support.error());
            }
            if (type.equals("list_skripts")) {
                return CompletableFuture.completedFuture(manager.list());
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
            return manager.mutate(operation, path);
        } catch (IOException | IllegalArgumentException e) {
            return CompletableFuture.completedFuture(SkriptManager.failure(e));
        } catch (LinkageError e) {
            apiUnavailable = true;
            return CompletableFuture.completedFuture(SkriptManager.failure(e));
        }
    }
}
