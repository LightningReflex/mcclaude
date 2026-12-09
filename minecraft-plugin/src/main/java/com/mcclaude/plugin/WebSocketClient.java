package com.mcclaude.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcclaude.plugin.handlers.CommandHandler;
import com.mcclaude.plugin.handlers.ConsoleHandler;
import com.mcclaude.plugin.handlers.FileHandler;
import com.mcclaude.plugin.handlers.GuiDesigner;
import com.mcclaude.plugin.handlers.ServerInfoHandler;
import com.mcclaude.plugin.handlers.SkriptBridge;
import com.mcclaude.plugin.handlers.SkriptTools;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.bukkit.Bukkit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public class WebSocketClient extends WebSocketListener {

    private final McClaudePlugin plugin;
    private final Gson gson;
    private final CryptoUtil crypto;
    private final ConsoleHandler consoleHandler;
    private final CommandHandler commandHandler;
    private final FileHandler fileHandler;
    private final ServerInfoHandler serverInfoHandler;
    private final SkriptBridge skriptBridge;
    private final SkriptTools skriptTools;
    private final GuiDesigner guiDesigner;

    private OkHttpClient httpClient;
    private volatile WebSocket webSocket;
    private volatile boolean connected;
    private boolean intentionalDisconnect;
    private int reconnectTaskId = -1;

    /** Tracks the request ID when we're expecting a binary frame with encrypted RPC payload */
    private String pendingRpcRequestId;
    private final Set<String> activeRpcIds = ConcurrentHashMap.newKeySet();
    /** Tracks the request ID for an in-flight RPC so sendResult/sendError encrypt the response */

    public WebSocketClient(McClaudePlugin plugin, SkriptTools skriptTools, ConsoleHandler consoleHandler) {
        this.plugin = plugin;
        this.skriptTools = skriptTools;
        this.gson = new Gson();
        this.crypto = new CryptoUtil(plugin.getServerToken());
        this.consoleHandler = consoleHandler;
        this.commandHandler = new CommandHandler(plugin, consoleHandler);
        this.fileHandler = new FileHandler(plugin);
        this.serverInfoHandler = new ServerInfoHandler(plugin);
        this.skriptBridge = new SkriptBridge(plugin, consoleHandler);
        this.skriptBridge.init();
        this.guiDesigner = new GuiDesigner(plugin);
        this.connected = false;
        this.intentionalDisconnect = false;
    }

    public synchronized void connect() {
        intentionalDisconnect = false;

        if (httpClient == null) {
            httpClient = new OkHttpClient.Builder()
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .pingInterval(30, TimeUnit.SECONDS)
                    .build();
        }

        String serverName = plugin.getDisplayName();
        String tokenHash = sha256(plugin.getServerToken());
        String url = plugin.getServerUrl() + "?token_hash=" + tokenHash + "&name=" + serverName;

        Request request = new Request.Builder()
                .url(url)
                .header("X-McClaude-Rpc-Cancel", "1")
                .build();

        plugin.getLogger().info("Connecting to WebSocket: " + plugin.getServerUrl());
        webSocket = httpClient.newWebSocket(request, this);
    }

    public synchronized void disconnect() {
        intentionalDisconnect = true;
        cancelReconnect();

        if (webSocket != null) {
            WebSocket socket = webSocket;
            retireConnection(socket);
            socket.close(1000, "Plugin disconnecting");
        }
        if (httpClient != null) {
            httpClient.dispatcher().executorService().shutdown();
            httpClient = null;
        }
        connected = false;
    }

    public boolean isConnected() {
        return connected;
    }

    public GuiDesigner getGuiDesigner() {
        return guiDesigner;
    }

    public synchronized void sendMessage(JsonObject message) {
        if (webSocket != null && connected) {
            String json = gson.toJson(message);
            webSocket.send(json);
        }
    }

    private void sendBinaryFrame(byte[] data) {
        if (webSocket != null && connected) {
            webSocket.send(ByteString.of(data));
        }
    }

    public CryptoUtil getCrypto() {
        return crypto;
    }

    @Override
    public synchronized void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
        if (this.webSocket != webSocket || intentionalDisconnect) {
            webSocket.close(1000, "Connection superseded");
            return;
        }
        connected = true;
        consoleHandler.openConnection(webSocket);
        plugin.getLogger().info("Connected to McClaude intermediate server.");
    }

    @Override
    public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
        if (this.webSocket != webSocket || !connected) return;
        try {
            JsonObject message = JsonParser.parseString(text).getAsJsonObject();
            handleMessage(webSocket, message);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to parse incoming message: " + text, e);
        }
    }

    @Override
    public void onMessage(@NotNull WebSocket webSocket, @NotNull ByteString bytes) {
        if (this.webSocket != webSocket || !connected) return;
        // Binary frame received — check what we're expecting

        // Case 1: Binary write (legacy protocol)
        if (pendingBinaryWriteId != null) {
            String writeId = pendingBinaryWriteId;
            String writePath = pendingBinaryWritePath;
            pendingBinaryWriteId = null;
            pendingBinaryWritePath = null;

            byte[] encrypted = bytes.toByteArray();
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    byte[] decrypted = crypto.decryptRaw(encrypted);
                    JsonObject data = new JsonObject();
                    data.addProperty("path", writePath);
                    data.addProperty("content_base64", java.util.Base64.getEncoder().encodeToString(decrypted));
                    fileHandler.handleFileWrite(writeId, data, this);
                } catch (Exception e) {
                    sendError(writeId, "Binary write failed: " + e.getMessage());
                }
            });
            return;
        }

        // Case 2: RPC encrypted request
        if (pendingRpcRequestId != null) {
            String rpcId = pendingRpcRequestId;
            pendingRpcRequestId = null;

            byte[] encrypted = bytes.toByteArray();
            try {
                byte[] decrypted = crypto.decryptRaw(encrypted);
                String jsonStr = new String(decrypted, StandardCharsets.UTF_8);
                JsonObject request = JsonParser.parseString(jsonStr).getAsJsonObject();

                String type = request.has("type") ? request.get("type").getAsString() : null;
                JsonObject data = request.has("data") ? request.getAsJsonObject("data") : new JsonObject();

                if (type == null) {
                    sendError(rpcId, "RPC request missing 'type' field");
                    return;
                }

                // Track this RPC so sendResult/sendError encrypt the response
                activeRpcIds.add(rpcId);

                plugin.getLogger().fine("Handling RPC message type: " + type + " (id: " + rpcId + ")");
                dispatchRequest(webSocket, rpcId, type, data);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to process RPC request: " + e.getMessage(), e);
                sendError(rpcId, "RPC processing failed: " + e.getMessage());
            }
            return;
        }

        plugin.getLogger().warning("Received unexpected binary frame (no pending operation)");
    }

    /** Set up to receive the next binary frame as a file write */
    private String pendingBinaryWriteId;
    private String pendingBinaryWritePath;

    public void expectBinaryWrite(String id, String path) {
        this.pendingBinaryWriteId = id;
        this.pendingBinaryWritePath = path;
    }

    @Override
    public synchronized void onClosing(@NotNull WebSocket webSocket, int code, @NotNull String reason) {
        if (this.webSocket != webSocket) return;
        connected = false;
        consoleHandler.closeConnection(webSocket);
        plugin.getLogger().info("WebSocket closing: " + code + " - " + reason);
        webSocket.close(code, reason);
    }

    @Override
    public synchronized void onClosed(@NotNull WebSocket webSocket, int code, @NotNull String reason) {
        if (this.webSocket != webSocket) return;
        retireConnection(webSocket);
        plugin.getLogger().info("WebSocket closed: " + code + " - " + reason);
        scheduleReconnect();
    }

    @Override
    public synchronized void onFailure(@NotNull WebSocket webSocket, @NotNull Throwable t, @Nullable Response response) {
        if (this.webSocket != webSocket) return;
        retireConnection(webSocket);
        plugin.getLogger().log(Level.WARNING, "WebSocket connection failed: " + t.getMessage());
        scheduleReconnect();
    }

    private void retireConnection(WebSocket connection) {
        connected = false;
        webSocket = null;
        pendingRpcRequestId = null;
        pendingBinaryWriteId = null;
        pendingBinaryWritePath = null;
        consoleHandler.closeConnection(connection);
    }

    private void handleMessage(WebSocket connection, JsonObject message) {
        String id = message.has("id") ? message.get("id").getAsString() : null;
        String type = message.has("type") ? message.get("type").getAsString() : null;
        JsonObject data = message.has("data") ? message.getAsJsonObject("data") : new JsonObject();

        // Binary stream incoming — server is about to send binary data for a file write
        if (message.has("stream") && message.get("stream").getAsBoolean() && id != null) {
            String path = data.has("path") ? data.get("path").getAsString() : "";
            expectBinaryWrite(id, path);
            return;
        }

        if (id == null || type == null) {
            plugin.getLogger().warning("Received message without id or type: " + message);
            return;
        }

        // RPC: expect the next binary frame to contain the encrypted request payload
        if ("rpc".equals(type)) {
            plugin.getLogger().fine("RPC request received, awaiting binary frame (id: " + id + ")");
            pendingRpcRequestId = id;
            return;
        }

        if ("rpc_cancel".equals(type)) {
            consoleHandler.cancelWait(connection, id);
            return;
        }
        plugin.getLogger().fine("Handling message type: " + type + " (id: " + id + ")");
        dispatchRequest(connection, id, type, data);
    }

    /**
     * Dispatches a request to the appropriate handler based on type.
     * Shared between the legacy text protocol and the new RPC protocol.
     */
    private void dispatchRequest(WebSocket connection, String id, String type, JsonObject data) {
        switch (type) {
            case "console_read":
                consoleHandler.handleConsoleRead(id, data, this);
                break;
            case "console_tail":
                consoleHandler.handleTail(id, data, this, connection);
                break;
            case "console_wait":
                consoleHandler.handleWait(id, data, this, connection);
                break;
            case "command":
                commandHandler.handleCommand(id, data, this, connection);
                break;
            case "command_as_player":
                commandHandler.handleCommandAsPlayer(id, data, this, connection);
                break;
            case "file_list":
                fileHandler.handleFileList(id, data, this);
                break;
            case "file_read":
                fileHandler.handleFileRead(id, data, this);
                break;
            case "file_write":
                fileHandler.handleFileWrite(id, data, this);
                break;
            case "file_delete":
                fileHandler.handleFileDelete(id, data, this);
                break;
            case "file_mkdir":
                fileHandler.handleMkdir(id, data, this);
                break;
            case "file_rename":
                fileHandler.handleRename(id, data, this);
                break;
            case "server_info":
                serverInfoHandler.handleServerInfo(id, this);
                break;
            case "plugins_list":
                serverInfoHandler.handlePluginsList(id, this);
                break;
            case "player_info":
                serverInfoHandler.handlePlayerInfo(id, data, this);
                break;
            case "open_inventory":
                serverInfoHandler.handleOpenInventory(id, data, this);
                break;
            case "skript_eval":
                skriptBridge.handleSkriptEval(id, data, this);
                break;
            case "get_server_capabilities", "list_skripts", "reload_skript", "enable_skript", "disable_skript":
                skriptTools.handle(id, type, data, this);
                break;
            case "gui_open":
                guiDesigner.handleGuiOpen(id, data, this);
                break;
            case "gui_read":
                guiDesigner.handleGuiRead(id, data, this);
                break;
            case "gui_set":
                guiDesigner.handleGuiSet(id, data, this);
                break;
            case "gui_close":
                guiDesigner.handleGuiClose(id, data, this);
                break;
            default:
                sendError(id, "Unknown message type: " + type);
                break;
        }
    }

    public void sendResult(String id, JsonObject result) {
        JsonObject response = new JsonObject();
        response.add("result", result);
        response.add("error", null);
        if (activeRpcIds.remove(id)) {
            sendRpcResponse(id, response);
            return;
        }

        // Normal mode (backward compat)
        response.addProperty("id", id);
        sendMessage(response);
    }

    public synchronized void sendResultFor(WebSocket connection, String id, JsonObject result) {
        if (webSocket == connection && connected) {
            sendResult(id, result);
        } else {
            activeRpcIds.remove(id);
        }
    }

    public void sendError(String id, String error) {
        JsonObject response = new JsonObject();
        response.add("result", null);
        response.addProperty("error", error);
        if (activeRpcIds.remove(id)) {
            sendRpcResponse(id, response);
            return;
        }

        // Normal mode (backward compat)
        response.addProperty("id", id);
        sendMessage(response);
    }

    // The relay associates binary frames with the one stream open on this connection.
    private synchronized void sendRpcResponse(String id, JsonObject response) {
        byte[] encrypted = crypto.encryptRaw(response.toString().getBytes(StandardCharsets.UTF_8));
        JsonObject streamStart = new JsonObject();
        streamStart.addProperty("id", id);
        streamStart.addProperty("stream", "start");
        sendMessage(streamStart);
        sendBinaryFrame(encrypted);
        JsonObject streamEnd = new JsonObject();
        streamEnd.addProperty("id", id);
        streamEnd.addProperty("stream", "end");
        sendMessage(streamEnd);
    }

    /**
     * Check if the given request ID is currently in RPC mode.
     * Used by handlers (e.g., FileHandler) to adjust their behavior.
     */
    public boolean isRpcMode(String id) {
        return activeRpcIds.contains(id);
    }

    private void scheduleReconnect() {
        if (intentionalDisconnect) {
            return;
        }

        int delaySeconds = plugin.getReconnectDelaySeconds();
        plugin.getLogger().info("Scheduling reconnect in " + delaySeconds + " seconds...");

        // Schedule reconnect on the main server thread to safely interact with Bukkit scheduler
        reconnectTaskId = plugin.getServer().getScheduler().runTaskLater(plugin, this::reconnectIfNeeded,
                delaySeconds * 20L).getTaskId();
    }

    private synchronized void reconnectIfNeeded() {
        reconnectTaskId = -1;
        if (!intentionalDisconnect && !connected) {
            plugin.getLogger().info("Attempting to reconnect...");
            connect();
        }
    }

    private void cancelReconnect() {
        if (reconnectTaskId != -1) {
            plugin.getServer().getScheduler().cancelTask(reconnectTaskId);
            reconnectTaskId = -1;
        }
    }

    private static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
