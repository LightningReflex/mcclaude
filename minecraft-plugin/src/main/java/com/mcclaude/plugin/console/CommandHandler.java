package com.mcclaude.plugin.console;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.WebSocketClient;
import okhttp3.WebSocket;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.util.Locale;
import java.util.logging.Level;

public class CommandHandler {
    private final McClaudePlugin plugin;
    private final ConsoleHandler consoleHandler;

    public CommandHandler(McClaudePlugin plugin, ConsoleHandler consoleHandler) {
        this.plugin = plugin;
        this.consoleHandler = consoleHandler;
    }

    public void handleCommand(String id, JsonObject data, WebSocketClient client, WebSocket connection) {
        execute(id, data, client, connection, null);
    }

    public void handleCommandAsPlayer(String id, JsonObject data, WebSocketClient client, WebSocket connection) {
        String player = data.has("player") ? data.get("player").getAsString() : null;
        if (player == null || player.isEmpty()) {
            client.sendError(id, "No player provided");
            return;
        }
        execute(id, data, client, connection, player);
    }

    private void execute(String id, JsonObject data, WebSocketClient client, WebSocket connection, String player) {
        String raw = data.has("command") ? data.get("command").getAsString() : "";
        String command = raw.startsWith("/") ? raw.substring(1) : raw;
        if (command.isBlank()) {
            client.sendError(id, "No command provided");
            return;
        }
        String base = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        for (String blocked : plugin.getBlockedCommands()) {
            if (base.equalsIgnoreCase(blocked)) {
                client.sendError(id, "Command '" + base + "' is blocked by McClaude configuration");
                return;
            }
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            CommandSender sender = player == null ? Bukkit.getConsoleSender() : Bukkit.getPlayerExact(player);
            ConsoleBuffer.Mark start = consoleHandler.mark();
            if (sender == null) {
                reply(id, client, connection, player, command, start, "Error: player '" + player + "' is not online");
                return;
            }
            try {
                if (!Bukkit.dispatchCommand(sender, command)) {
                    reply(id, client, connection, player, command, start, "Unknown command or command failed: " + command);
                    return;
                }
            } catch (Exception e) {
                String owner = player == null ? "via McClaude" : "as " + player;
                plugin.getLogger().log(Level.WARNING, "Error executing command " + owner + ": " + command, e);
                reply(id, client, connection, player, command, start, "Error: " + e.getMessage());
                return;
            }
            Bukkit.getScheduler().runTaskLater(plugin,
                    () -> reply(id, client, connection, player, command, start, null), player == null ? 5L : 1L);
        });
    }

    private void reply(String id, WebSocketClient client, WebSocket connection, String player, String command,
                       ConsoleBuffer.Mark start, String failureOutput) {
        ConsoleHandler.CommandWindow window = consoleHandler.commandWindow(start);
        String output = failureOutput == null ? String.join("\n", window.lines()).trim()
                : ConsoleBuffer.bounded(failureOutput, ConsoleBuffer.MAX_MESSAGE);
        boolean failureTruncated = failureOutput != null && !failureOutput.equals(output);
        if (output.isEmpty()) {
            output = player == null ? "Command executed successfully."
                    : "Command executed (no console output captured — messages sent directly to the player via sendMessage are not visible to McClaude).";
        }
        JsonObject result = new JsonObject();
        String commandEcho = ConsoleBuffer.bounded(command, 4096);
        result.addProperty("command", commandEcho);
        boolean echoTruncated = !commandEcho.equals(command);
        if (player != null) {
            String playerEcho = ConsoleBuffer.bounded(player, 256);
            result.addProperty("player", playerEcho);
            echoTruncated |= !playerEcho.equals(player);
        }
        result.addProperty("success", true);
        result.addProperty("request_id", id);
        result.add("console_range", window.range());
        var lines = ConsoleOutput.command(output, ConsoleOutput.budget(result));
        result.add("output", lines.rows());
        result.addProperty("response_truncated", failureTruncated || echoTruncated || lines.truncated());
        client.sendResultFor(connection, id, result);
    }
}
