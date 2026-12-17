package com.mcclaude.plugin.rpc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.console.CommandHandler;
import com.mcclaude.plugin.console.ConsoleHandler;
import com.mcclaude.plugin.files.FileHandler;
import com.mcclaude.plugin.gui.GuiDesigner;
import com.mcclaude.plugin.metrics.ServerMetricsHandler;
import com.mcclaude.plugin.server.ServerInfoHandler;
import com.mcclaude.plugin.skript.SkriptBridge;
import com.mcclaude.plugin.skript.SkriptTools;
import com.mcclaude.plugin.worldedit.WorldEditOperations;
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
    private final String connectionOwnerId;
    private volatile String operationServerId;
    private static final Set<Integer> TERMINAL_RELAY_CLOSE_CODES = Set.of(4008, 4009);
    private static final long DISPATCHER_DRAIN_MS = 1500;
    private static final long DISPATCHER_INTERRUPT_DRAIN_MS = 250;
    private final CryptoUtil crypto;
    private final ConsoleHandler consoleHandler;
    private final CommandHandler commandHandler;
    private final FileHandler fileHandler;
    private final ServerInfoHandler serverInfoHandler;
    private final ServerMetricsHandler serverMetricsHandler;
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
    private final Set<String> activeGuiReads = ConcurrentHashMap.newKeySet();
    /** Tracks the request ID for an in-flight RPC so sendResult/sendError encrypt the response */

    public WebSocketClient(McClaudePlugin plugin, SkriptTools skriptTools,
                           ConsoleHandler consoleHandler, String connectionOwnerId) {
        this.plugin = plugin;
        this.connectionOwnerId = connectionOwnerId;
        this.skriptTools = skriptTools;
        this.crypto = new CryptoUtil(plugin.getServerToken());
        this.consoleHandler = consoleHandler;
        this.commandHandler = new CommandHandler(plugin, consoleHandler);
        this.fileHandler = new FileHandler(plugin);
        this.serverInfoHandler = new ServerInfoHandler(plugin);
        this.serverMetricsHandler = new ServerMetricsHandler(plugin);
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
                .header("X-McClaude-Owner", connectionOwnerId)
                .build();
        // Derive the target from the same decoded registration name the relay sees.
        String registeredName = request.url().queryParameter("name");
        operationServerId = WorldEditOperations.serverId(tokenHash,
                registeredName == null || registeredName.isEmpty() ? "unnamed" : registeredName);

        plugin.getLogger().info("Connecting to WebSocket: " + plugin.getServerUrl());
        webSocket = httpClient.newWebSocket(request, this);
    }

    public boolean disconnect() {
        WebSocket socket;
        OkHttpClient client;
        synchronized (this) {
            intentionalDisconnect = true;
            cancelReconnect();
            socket = webSocket;
            client = httpClient;
            if (socket != null) {
                retireConnection(socket);
            }
        }
        guiDesigner.shutdown();
        // A graceful WebSocket close queues a frame and can leave an HTTP upgrade waiting.
        // Cancel before joining the dispatcher, with no listener monitor held.
        if (socket != null) {
            socket.cancel();
        }
        if (client == null) {
            return true;
        }
        var dispatcher = client.dispatcher();
        dispatcher.cancelAll();
        client.connectionPool().evictAll();
        var executor = dispatcher.executorService();
        executor.shutdown();
        try {
            boolean drained = executor.awaitTermination(DISPATCHER_DRAIN_MS, TimeUnit.MILLISECONDS);
            if (!drained) {
                executor.shutdownNow();
                drained = executor.awaitTermination(DISPATCHER_INTERRUPT_DRAIN_MS, TimeUnit.MILLISECONDS);
            }
            if (drained) {
                synchronized (this) {
                    if (httpClient == client) {
                        httpClient = null;
                    }
                }
                return true;
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        plugin.getLogger().severe("McClaude could not confirm relay dispatcher shutdown within the teardown budget. "
                + "Restart the server before reconnecting.");
        return false;
    }

    public boolean isConnected() {
        return connected;
    }

    public GuiDesigner getGuiDesigner() {
        return guiDesigner;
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

            byte[] decrypted;
            try {
                decrypted = crypto.decryptRaw(bytes.toByteArray());
            } catch (Exception e) {
                plugin.getLogger().warning("Could not authenticate encrypted RPC request");
                return;
            }
            boolean generalRpc = false;
            try {
                String jsonStr = new String(decrypted, StandardCharsets.UTF_8);
                JsonObject request = JsonParser.parseString(jsonStr).getAsJsonObject();

                JsonElement type = request.get("type");
                if (type == null || !type.isJsonPrimitive() || !type.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("RPC request requires a string type");
                }

                String action = type.getAsString();
                plugin.getLogger().fine("Handling RPC message type: " + type + " (id: " + rpcId + ")");
                if (WorldEditOperations.ANALYZE.equals(action)) {
                    dispatchAnalysis(webSocket, rpcId, request, decrypted.length);
                    return;
                }
                generalRpc = true;
                activeRpcIds.add(rpcId);
                if (WorldEditOperations.handles(action)) {
                    plugin.getWorldEditOperations().dispatch(operationServerId, action, request, decrypted.length,
                            webSocket, rpcId, result -> sendResultFor(webSocket, rpcId, result));
                    return;
                }
                dispatchRequest(webSocket, rpcId, action, request.get("data"));
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to process RPC request: " + e.getMessage(), e);
                if (generalRpc && !activeRpcIds.contains(rpcId)) return;
                JsonObject error = new JsonObject();
                error.addProperty("code", "rpc_invalid_request");
                error.addProperty("message", "The authenticated request could not be processed");
                JsonObject result = new JsonObject();
                result.addProperty("success", false);
                result.add("error", error);
                if (generalRpc) sendResultFor(webSocket, rpcId, result);
                else sendEncryptedResultFor(webSocket, rpcId, result);
            }
            return;
        }

        plugin.getLogger().warning("Received unexpected binary frame (no pending operation)");
    }

    private synchronized void dispatchAnalysis(WebSocket connection, String id, JsonObject request, int bytes) {
        // Register under the same lock as connection teardown so a retired socket cannot admit new reads.
        if (!isCurrentConnection(connection)) return;
        plugin.getWorldEditOperations().dispatch(operationServerId, WorldEditOperations.ANALYZE, request, bytes,
                connection, id, result -> sendEncryptedResultFor(connection, id, result));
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
        if (TERMINAL_RELAY_CLOSE_CODES.contains(code)) {
            intentionalDisconnect = true;
        }
        consoleHandler.closeConnection(webSocket);
        plugin.getWorldEditOperations().retireAnalysisConnection(webSocket);
        plugin.getLogger().info("WebSocket closing: " + code + " - " + reason);
        webSocket.close(code, reason);
    }

    @Override
    public synchronized void onClosed(@NotNull WebSocket webSocket, int code, @NotNull String reason) {
        if (this.webSocket != webSocket) return;
        if (TERMINAL_RELAY_CLOSE_CODES.contains(code)) {
            intentionalDisconnect = true;
        }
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
        activeRpcIds.removeAll(activeGuiReads);
        activeGuiReads.clear();
        serverMetricsHandler.retire(connection, this::discardResponse);
        plugin.getWorldEditOperations().retireAnalysisConnection(connection);
        consoleHandler.closeConnection(connection);
        guiDesigner.disconnectConnection(connection);
    }

    private void handleMessage(WebSocket connection, JsonObject message) {
        String id = message.has("id") ? message.get("id").getAsString() : null;
        String type = message.has("type") ? message.get("type").getAsString() : null;
        JsonElement data = message.get("data");

        // Binary stream incoming — server is about to send binary data for a file write
        if (message.has("stream") && message.get("stream").getAsBoolean() && id != null) {
            JsonObject streamData = data == null ? new JsonObject() : data.getAsJsonObject();
            String path = streamData.has("path") ? streamData.get("path").getAsString() : "";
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
            cancelGuiRead(connection, id);
            if (serverMetricsHandler.cancel(connection, id)) discardResponse(id);
            plugin.getWorldEditOperations().cancelAnalysis(connection, id);
            return;
        }
        plugin.getLogger().fine("Handling message type: " + type + " (id: " + id + ")");
        dispatchRequest(connection, id, type, data);
    }

    /**
     * Dispatches a request to the appropriate handler based on type.
     * Shared between the legacy text protocol and the new RPC protocol.
     */
    private void dispatchRequest(WebSocket connection, String id, String type, JsonElement payload) {
        switch (type) {
            case WorldEditOperations.STATUS, WorldEditOperations.CANCEL, WorldEditOperations.PREVIEW,
                 WorldEditOperations.EXECUTE, WorldEditOperations.UNDO, WorldEditOperations.REDO,
                 WorldEditOperations.CONTEXT, WorldEditOperations.LIST, WorldEditOperations.LOAD, WorldEditOperations.SAVE,
                 WorldEditOperations.ANALYZE, WorldEditOperations.VIEW -> {
                JsonObject result = new JsonObject();
                JsonObject error = new JsonObject();
                error.addProperty("code", "worldedit_identity_required");
                error.addProperty("message", "WorldEdit operations require an authenticated installation request.");
                result.addProperty("success", false);
                result.add("error", error);
                sendResultFor(connection, id, result);
                return;
            }
            case "console_read" -> {
                consoleHandler.handleConsoleRead(id, payload, this, connection);
                return;
            }
            case "console_tail" -> {
                consoleHandler.handleTail(id, payload, this, connection);
                return;
            }
            case "console_wait" -> {
                consoleHandler.handleWait(id, payload, this, connection);
                return;
            }
            case "get_server_metrics" -> {
                if (isRpcMode(id)) {
                    serverMetricsHandler.handle(connection, id, () -> webSocket == connection && connected,
                            payload, result -> sendResultFor(connection, id, result));
                } else {
                    sendErrorFor(connection, id, "Server metrics require an encrypted RPC request");
                }
                return;
            }
            case "gui_open", "gui_read", "gui_set", "gui_set_checked", "gui_close", "gui_diff", "gui_acknowledge", "gui_observer_close" -> {
                boolean trackedRead = type.equals("gui_read") && isRpcMode(id);
                if (!trackedRead || registerGuiRead(connection, id)) {
                    guiDesigner.handle(type, id, payload, this, connection, trackedRead);
                }
                return;
            }
        }
        JsonObject data = payload == null ? new JsonObject() : payload.getAsJsonObject();
        switch (type) {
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
                skriptTools.handle(type, data, result -> sendResultFor(connection, id, result));
                break;
            default:
                sendError(id, "Unknown message type: " + type);
                break;
        }
    }

    public void sendResult(String id, JsonObject result) {
        sendResponse(id, resultEnvelope(result));
    }

    private static JsonObject resultEnvelope(JsonObject result) {
        JsonObject response = new JsonObject();
        response.add("result", result);
        response.add("error", null);
        return response;
    }

    public synchronized boolean sendResultFor(WebSocket connection, String id, JsonObject result) {
        return sendResponseFor(connection, id, resultEnvelope(result));
    }

    private synchronized void sendEncryptedResultFor(WebSocket connection, String id, JsonObject result) {
        if (isCurrentConnection(connection)) sendResponse(id, resultEnvelope(result), crypto);
    }

    private synchronized boolean registerGuiRead(WebSocket connection, String id) {
        if (isCurrentConnection(connection)) return activeGuiReads.add(id);
        discardResponse(id);
        return false;
    }

    private synchronized void cancelGuiRead(WebSocket connection, String id) {
        if (isCurrentConnection(connection) && activeGuiReads.remove(id)) activeRpcIds.remove(id);
    }

    public boolean isPendingGuiRead(String id) {
        return activeGuiReads.contains(id);
    }

    public synchronized boolean sendGuiReadFor(WebSocket connection, String id, JsonObject result) {
        return activeGuiReads.contains(id) && sendResponseFor(connection, id, resultEnvelope(result));
    }

    public synchronized void sendGuiReadErrorFor(WebSocket connection, String id, String error) {
        if (activeGuiReads.contains(id)) sendResponseFor(connection, id, errorEnvelope(error));
    }

    public synchronized void sendErrorFor(WebSocket connection, String id, String error) {
        sendResponseFor(connection, id, errorEnvelope(error));
    }

    public synchronized boolean isCurrentConnection(WebSocket connection) {
        return webSocket == connection && connected;
    }

    private boolean sendResponseFor(WebSocket connection, String id, JsonObject response) {
        if (isCurrentConnection(connection)) return sendResponse(id, response);
        discardResponse(id);
        return false;
    }

    public void discardResponse(String id) {
        activeGuiReads.remove(id);
        activeRpcIds.remove(id);
    }

    public void sendError(String id, String error) {
        sendResponse(id, errorEnvelope(error));
    }

    private static JsonObject errorEnvelope(String error) {
        JsonObject response = new JsonObject();
        response.add("result", null);
        response.addProperty("error", error);
        return response;
    }

    // The relay associates binary frames with the one stream open on this connection.
    private synchronized boolean sendResponse(String id, JsonObject response) {
        activeGuiReads.remove(id);
        boolean encrypted = activeRpcIds.remove(id);
        return sendResponse(id, response, encrypted ? crypto : null);
    }

    private boolean sendResponse(String id, JsonObject response, CryptoUtil encryption) {
        if (webSocket == null || !connected) {
            return false;
        }
        RpcFrames.Outcome outcome = RpcFrames.send(webSocket, id, response, encryption);
        if (outcome != RpcFrames.Outcome.SENT) {
            plugin.getLogger().warning("Response for " + id + " was " + outcome.name().toLowerCase(java.util.Locale.ROOT)
                    + " by the connection. The operation may have run.");
        }
        return outcome == RpcFrames.Outcome.SENT;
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
