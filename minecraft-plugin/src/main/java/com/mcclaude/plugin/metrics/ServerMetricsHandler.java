package com.mcclaude.plugin.metrics;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.rpc.ToolResponse;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.time.Instant;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class ServerMetricsHandler {
    private final Plugin plugin;
    private final MetricsRequests requests = new MetricsRequests(4, ServerMetrics.TIMEOUT_MS);

    public ServerMetricsHandler(Plugin plugin) {
        this.plugin = plugin;
    }

    public void handle(Object connection, String id, BooleanSupplier current, JsonElement payload,
                       Consumer<JsonObject> respond) {
        ServerMetrics.Query query;
        try {
            query = ServerMetrics.Query.parse(payload);
        } catch (IllegalArgumentException e) {
            respond.accept(ToolResponse.error("metrics_invalid_request", e.getMessage()));
            return;
        }
        try {
            boolean accepted = requests.start(connection, id, current, task -> Bukkit.getScheduler().runTask(plugin, task)::cancel,
                    () -> {
                        JsonObject jvm = ServerMetrics.jvm();
                        return () -> {
                            JsonObject result = captureServer(query);
                            result.add("jvm", jvm);
                            return result;
                        };
                    },
                    (result, failure) -> respond.accept(failure == null
                            ? ServerMetrics.boundedResponse(result) : error(failure)));
            if (!accepted) {
                respond.accept(ToolResponse.error("metrics_busy", "Too many server metrics requests are in progress"));
            }
        } catch (RuntimeException e) {
            respond.accept(error(e));
        }
    }

    public boolean cancel(Object connection, String id) {
        return requests.cancel(connection, id);
    }

    public void retire(Object connection, Consumer<String> discard) {
        requests.retire(connection, discard);
    }

    private static JsonObject captureServer(ServerMetrics.Query query) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Server metrics require the server thread");
        var server = Bukkit.getServer();
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("captured_at", Instant.now().toString());
        JsonObject versions = new JsonObject();
        versions.addProperty("implementation", ServerMetrics.text(server.getName()));
        versions.addProperty("version", ServerMetrics.text(server.getVersion()));
        versions.addProperty("bukkit_version", ServerMetrics.text(server.getBukkitVersion()));
        String minecraft = paper(() -> server.getMinecraftVersion());
        if (minecraft == null) ServerMetrics.unavailable(versions, "minecraft_version", "paper_api_unavailable");
        else versions.addProperty("minecraft_version", ServerMetrics.text(minecraft));
        result.add("server", versions);
        result.add("tick", ServerMetrics.tick(paper(() -> server.getTPS()), paper(() -> server.getAverageTickTime())));

        JsonObject players = new JsonObject();
        players.addProperty("online", server.getOnlinePlayers().size());
        players.addProperty("max", server.getMaxPlayers());
        result.add("players", players);
        Plugin[] installed = server.getPluginManager().getPlugins();
        int enabled = 0;
        for (Plugin entry : installed) {
            if (entry.isEnabled()) enabled++;
        }
        JsonObject plugins = new JsonObject();
        plugins.addProperty("enabled", enabled);
        plugins.addProperty("total", installed.length);
        result.add("plugins", plugins);

        var worlds = server.getWorlds();
        result.add("worlds", ServerMetrics.worldPage(worlds.size(), query, index -> world(worlds.get(index))));
        return result;
    }

    private static JsonObject world(World world) {
        JsonObject row = new JsonObject();
        row.addProperty("id", world.getUID().toString());
        String name = world.getName();
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) {
            ServerMetrics.unavailable(row, "name", "path_like_name");
        } else {
            row.addProperty("name", ServerMetrics.text(name));
        }
        row.addProperty("environment", world.getEnvironment().name());
        ServerMetrics.paperCount(row, "loaded_chunks", paper(() -> world.getChunkCount()));
        ServerMetrics.paperCount(row, "players", paper(() -> world.getPlayerCount()));
        // Paper's getEntityCount iterates all loaded entities on the server thread.
        ServerMetrics.unavailable(row, "entities", "no_bounded_entity_count_api");
        return row;
    }

    private static <T> T paper(Supplier<T> read) {
        try {
            return read.get();
        } catch (NoSuchMethodError | AbstractMethodError | UnsupportedOperationException e) {
            return null;
        }
    }

    private JsonObject error(Throwable error) {
        Throwable cause = error instanceof CompletionException ? error.getCause() : error;
        if (cause instanceof TimeoutException) {
            return ToolResponse.error("metrics_timeout", "The server thread did not finish the snapshot within 5000 ms");
        }
        plugin.getLogger().log(Level.WARNING, "Could not capture server metrics", cause);
        return ToolResponse.error("metrics_failed", "Could not capture the metrics snapshot");
    }
}
