package com.mcclaude.plugin;

import com.mcclaude.plugin.console.ConsoleHandler;
import com.mcclaude.plugin.console.McClaudeCommand;
import com.mcclaude.plugin.rpc.WebSocketClient;
import com.mcclaude.plugin.skript.SkriptTools;
import com.mcclaude.plugin.worldedit.WorldEditOperations;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public class McClaudePlugin extends JavaPlugin {
    static final String RESTART_REQUIRED_MESSAGE =
            "McClaude is offline after a same-instance re-enable. Restart the server to reconnect.";

    private WebSocketClient webSocketClient;
    private SkriptTools skriptTools;
    private boolean startedOnce;
    private String restartRequired;
    private final ConsoleHandler consoleHandler = new ConsoleHandler(this);
    private final WorldEditOperations worldEditOperations = new WorldEditOperations(this);
    private final String connectionOwnerId = UUID.randomUUID().toString();
    private final ReentrantLock fileLock = new ReentrantLock();
    private volatile Path externalSkriptRoot;
    private String serverUrl;
    private String serverToken;
    private String displayName;
    private List<String> allowedPaths;
    private List<String> blockedFiles;
    private List<String> blockedCommands;
    private int reconnectDelaySeconds;
    private int maxFileSizeKb;
    private boolean worldEditEnabled;
    private String worldEditVersionPolicy;
    private int worldEditMaxOperationVolume;
    private int worldEditMaxConcurrentOperations;
    private volatile long worldEditPolicyRevision;
    public record WorldEditInventorySnapshot(boolean conflict, boolean unavailable, Instant refreshedAt) {}

    private static final WorldEditInventorySnapshot INVENTORY_PENDING = new WorldEditInventorySnapshot(false, true, null);
    private volatile WorldEditInventorySnapshot worldEditInventory = INVENTORY_PENDING;
    private long inventoryRevision;
    private boolean inventoryScanRunning;
    private boolean inventoryStopped;

    private static final String[] ADJECTIVES = {
        "brave", "swift", "calm", "dark", "bold", "keen", "wild", "pure",
        "vast", "warm", "cool", "deep", "fair", "grim", "hazy", "icy",
        "jade", "lazy", "mild", "neat", "pale", "rich", "sage", "tall",
        "arid", "blue", "cozy", "dull", "epic", "flat", "glad", "high",
        "iron", "just", "lush", "mega", "neon", "opal", "pink", "rare",
    };

    private static final String[] NOUNS = {
        "fox", "oak", "sun", "bay", "elm", "gem", "hub", "ink", "jar",
        "key", "log", "map", "net", "orb", "pin", "ram", "sky", "tea",
        "urn", "vine", "wolf", "yew", "arch", "bell", "cave", "dawn",
        "fern", "gate", "hill", "isle", "lake", "moon", "nest", "peak",
        "reef", "star", "tide", "vale", "wind", "void", "core", "edge",
    };

    @Override
    public void onEnable() {
        if (startedOnce) {
            // Paper can close the plugin archive on disable. The old instance cannot safely load classes.
            restartRequired = RESTART_REQUIRED_MESSAGE;
            getLogger().severe(RESTART_REQUIRED_MESSAGE);
            return;
        }
        startedOnce = true;
        generateConfigIfMissing();
        loadConfiguration();

        if (skriptTools == null) {
            skriptTools = new SkriptTools(this);
        }
        consoleHandler.start();
        getServer().getScheduler().runTaskTimerAsynchronously(this, worldEditOperations::tick, 20L, 20L);
        getServer().getScheduler().runTaskTimer(this, worldEditOperations::runBatches, 1L, 1L);
        webSocketClient = new WebSocketClient(this, skriptTools, consoleHandler, connectionOwnerId);
        webSocketClient.connect();

        McClaudeCommand cmd = new McClaudeCommand(this);
        getCommand("mcclaude").setExecutor(cmd);
        getCommand("mcclaude").setTabCompleter(cmd);

        getLogger().info("McClaude plugin enabled. Connecting to " + serverUrl);
    }

    @Override
    public void onDisable() {
        stopWorldEditInventory();
        worldEditOperations.shutdown();
        try {
            if (webSocketClient != null) {
                var relay = webSocketClient;
                webSocketClient = null;
                relay.disconnect();
            }
        } finally {
            consoleHandler.shutdown();
            if (skriptTools != null) {
                var tools = skriptTools;
                skriptTools = null;
                tools.shutdown();
            }
        }
        getLogger().info("McClaude plugin disabled.");
    }

    public ReentrantLock getFileLock() {
        return fileLock;
    }

    public Path getExternalSkriptRoot() {
        return externalSkriptRoot;
    }

    public Path getConfigurationPath() {
        return getDataFolder().toPath().resolve("config.yml");
    }

    private void generateConfigIfMissing() {
        File configFile = getConfigurationPath().toFile();
        if (configFile.exists()) {
            return;
        }

        // Generate random token and name
        String token = UUID.randomUUID().toString();
        String name = randomName();

        var cfg = getConfig();

        cfg.setComments("server-url", List.of(
                " McClaude Configuration",
                "",
                " Connection",
                ""));
        cfg.set("server-url", "ws://localhost:3000/ws/plugin");

        cfg.setComments("server-token", List.of(
                "Network token — all servers and clients with the same token are linked together",
                "Acts like a password: anyone with this token can see and access your server",
                "Keep it random or hard to guess — simple tokens like \"test\" could collide with others"));
        cfg.set("server-token", token);

        cfg.setComments("server-name", List.of("Display name shown in the drive and coding agents"));
        cfg.set("server-name", name);

        cfg.setComments("allowed-paths", List.of(
                "",
                " Permissions",
                "",
                "File access — empty string means everything, or list specific paths"));
        cfg.set("allowed-paths", List.of(""));

        cfg.setComments("blocked-files", List.of("Files hidden from listings (e.g. ops.json, whitelist.json)"));
        cfg.set("blocked-files", List.of());

        cfg.setComments("blocked-commands", List.of("Commands that cannot be executed remotely (e.g. stop, op)"));
        cfg.set("blocked-commands", List.of());

        cfg.set("skript.external-root", "");
        cfg.setComments("skript.external-root", List.of(
                "Exact absolute, canonical target of plugins/Skript/scripts. Leave empty to disable external access."));

        cfg.setComments("worldedit.enabled", List.of("Enable bounded WorldEdit/FAWE plan editing. Defaults to true."));
        cfg.set("worldedit.enabled", true);
        cfg.setComments("worldedit.version-policy", List.of("tested-only or compatible-api. Compatible API still requires successful linkage checks."));
        cfg.set("worldedit.version-policy", "tested-only");
        cfg.set("worldedit.max-operation-volume", 32768);
        cfg.set("worldedit.max-concurrent-operations", 1);

        cfg.setComments("reconnect-delay-seconds", List.of(
                "",
                " Advanced",
                "",
                "Seconds to wait before reconnecting after disconnect"));
        cfg.set("reconnect-delay-seconds", 10);

        cfg.setComments("max-file-size-kb", List.of("Maximum file size for reads in KB (100MB default)"));
        cfg.set("max-file-size-kb", 102400);

        saveConfig();

        getLogger().info("Generated new config with a server token in config.yml");
        getLogger().info("Server name: " + name);
    }

    private String randomName() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        String a1 = ADJECTIVES[r.nextInt(ADJECTIVES.length)];
        String a2 = ADJECTIVES[r.nextInt(ADJECTIVES.length)];
        String n = NOUNS[r.nextInt(NOUNS.length)];
        return a1 + "-" + a2 + "-" + n;
    }

    public void loadConfiguration() {
        reloadConfig();
        serverUrl = getConfig().getString("server-url", "ws://localhost:3000/ws/plugin");
        serverToken = getConfig().getString("server-token");
        displayName = getConfig().getString("server-name");
        allowedPaths = getConfig().getStringList("allowed-paths");
        blockedFiles = getConfig().getStringList("blocked-files");
        blockedCommands = getConfig().getStringList("blocked-commands");
        reconnectDelaySeconds = getConfig().getInt("reconnect-delay-seconds", 10);
        maxFileSizeKb = getConfig().getInt("max-file-size-kb", 102400);
        WorldEditSettings worldEdit = WorldEditSettings.parse(getConfig().get("worldedit.enabled"),
                getConfig().get("worldedit.version-policy"), getConfig().get("worldedit.max-operation-volume"),
                getConfig().get("worldedit.max-concurrent-operations"));
        worldEditEnabled = worldEdit.enabled();
        worldEditVersionPolicy = worldEdit.versionPolicy();
        worldEditMaxOperationVolume = worldEdit.maxVolume();
        worldEditMaxConcurrentOperations = worldEdit.maxConcurrent();
        worldEditPolicyRevision++;
        if (worldEdit.invalid()) getLogger().warning("Invalid WorldEdit configuration; safe defaults were used.");
        externalSkriptRoot = loadExternalSkriptRoot();

        // These must be set
        if (serverToken == null || serverToken.isEmpty() || serverToken.equals("your-server-token-here")) {
            serverToken = UUID.randomUUID().toString();
            getConfig().set("server-token", serverToken);
            saveConfig();
            getLogger().info("Generated a new server token in config.yml");
        }
        if (displayName == null || displayName.isEmpty()) {
            displayName = randomName();
            getConfig().set("server-name", displayName);
            saveConfig();
            getLogger().info("Generated server name: " + displayName);
        }
        refreshWorldEditInventory();
    }

    private synchronized void refreshWorldEditInventory() {
        worldEditInventory = INVENTORY_PENDING;
        if (inventoryStopped) return;
        inventoryRevision++;
        if (inventoryScanRunning) return;
        Path plugins = getDataFolder().toPath().getParent();
        getServer().getScheduler().runTaskAsynchronously(this, () -> scanWorldEditInventory(plugins));
        inventoryScanRunning = true;
    }

    private void scanWorldEditInventory(Path plugins) {
        while (true) {
            long revision;
            synchronized (this) {
                if (inventoryStopped) return;
                revision = inventoryRevision;
            }
            var result = WorldEditJarInventory.inspect(plugins);
            synchronized (this) {
                if (inventoryStopped) return;
                // A reload during the scan needs a fresh result. Coalesce further reloads.
                if (revision != inventoryRevision) continue;
                worldEditInventory = new WorldEditInventorySnapshot(result == WorldEditJarInventory.Result.CONFLICT,
                        result == WorldEditJarInventory.Result.UNAVAILABLE, Instant.now());
                inventoryScanRunning = false;
                return;
            }
        }
    }

    private synchronized void stopWorldEditInventory() {
        inventoryStopped = true;
        worldEditInventory = INVENTORY_PENDING;
    }

    private Path loadExternalSkriptRoot() {
        String key = "skript.external-root";
        Object value = getConfig().get(key, "");
        if ("".equals(value)) {
            return null;
        }
        if (value instanceof String configured) {
            try {
                Path requested = Path.of(configured);
                if (requested.isAbsolute()) {
                    Path canonical = requested.toRealPath();
                    if (requested.equals(canonical) && Files.isDirectory(canonical)) {
                        return canonical;
                    }
                }
            } catch (IOException | InvalidPathException ignored) {
                // An invalid or unavailable root grants no access.
            }
        }
        getLogger().warning("skript.external-root must be an absolute, canonical directory. External scripts access is disabled.");
        return null;
    }

    public boolean reconnect() {
        if (restartRequired != null) {
            return false;
        }
        if (webSocketClient != null && !webSocketClient.disconnect()) {
            restartRequired = "McClaude is offline because the old relay dispatcher did not stop. Restart the server to reconnect.";
            return false;
        }
        webSocketClient = new WebSocketClient(this, skriptTools, consoleHandler, connectionOwnerId);
        webSocketClient.connect();
        return true;
    }

    public WebSocketClient getWebSocketClient() {
        return webSocketClient;
    }

    public String restartRequired() {
        return restartRequired;
    }

    public String getServerUrl() {
        return serverUrl;
    }

    public String getServerToken() {
        return serverToken;
    }

    public String getDisplayName() {
        return displayName;
    }

    public List<String> getAllowedPaths() {
        return allowedPaths;
    }

    public List<String> getBlockedFiles() {
        return blockedFiles;
    }

    public List<String> getBlockedCommands() {
        return blockedCommands;
    }

    public int getReconnectDelaySeconds() {
        return reconnectDelaySeconds;
    }

    public int getMaxFileSizeKb() {
        return maxFileSizeKb;
    }

    public boolean isWorldEditEnabled() { return worldEditEnabled; }

    public String getWorldEditVersionPolicy() { return worldEditVersionPolicy; }

    public int getWorldEditMaxOperationVolume() { return worldEditMaxOperationVolume; }

    public int getWorldEditMaxConcurrentOperations() { return worldEditMaxConcurrentOperations; }

    public long getWorldEditPolicyRevision() { return worldEditPolicyRevision; }

    public WorldEditInventorySnapshot getWorldEditInventory() { return worldEditInventory; }

    public WorldEditOperations getWorldEditOperations() { return worldEditOperations; }
}
