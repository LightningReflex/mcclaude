package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.WebSocketClient;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import okhttp3.WebSocket;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitTask;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

public class GuiDesigner implements Listener {
    private static final int DIFF_ITEM_BYTES = 1024;
    private static final int MAX_SLOTS = 54;

    private final McClaudePlugin plugin;
    private final Map<UUID, DesignSession> sessions = new HashMap<>();
    private final GuiObservers observers = new GuiObservers();
    private final BukkitTask expiry;
    private final MessageDigest digest = sha256();
    private boolean stopped;

    public GuiDesigner(McClaudePlugin plugin) {
        this.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        expiry = Bukkit.getScheduler().runTaskTimer(plugin, observers::expire, 600, 600);
    }

    private record Request(String operation, String id, JsonObject data, WebSocketClient client,
                           WebSocket socket, GuiObservers.Observer observer, String playerName,
                           UUID expected, boolean trackedRead) {
        boolean send(JsonObject result) {
            return trackedRead ? client.sendGuiReadFor(socket, id, result) : client.sendResultFor(socket, id, result);
        }

        void error(String code, String message) {
            if (observer.clientId() != null) {
                send(ToolResponse.error(code, message));
            } else if (trackedRead) {
                client.sendGuiReadErrorFor(socket, id, message);
            } else {
                client.sendErrorFor(socket, id, message);
            }
        }
    }

    private static class DesignSession {
        final UUID id = UUID.randomUUID();
        final Inventory inventory;
        final String title;
        final String type;
        final int rows;
        final GuiRevisions revisions;
        long legacyWriteVersion;

        DesignSession(Inventory inventory, String title, String type, int rows, GuiRevisions.Slot[] initial) {
            this.inventory = inventory;
            this.title = title;
            this.type = type;
            this.rows = rows;
            this.revisions = new GuiRevisions(initial);
        }

        JsonObject metadata() {
            JsonObject result = new JsonObject();
            result.addProperty("session_id", id.toString());
            result.addProperty("title", title);
            result.addProperty("type", type);
            result.addProperty("rows", rows);
            result.addProperty("size", inventory.getSize());
            return result;
        }
    }

    public boolean hasSession(Player player) {
        return sessions.containsKey(player.getUniqueId());
    }

    public void reopenGui(Player player) {
        DesignSession session = sessions.get(player.getUniqueId());
        if (session != null) player.openInventory(session.inventory);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            playerInteraction(player, event.getView().getTopInventory());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            playerInteraction(player, event.getView().getTopInventory());
        }
    }

    private void playerInteraction(Player player, Inventory inventory) {
        DesignSession session = sessions.get(player.getUniqueId());
        if (session == null || !session.inventory.equals(inventory)) return;
        // Bukkit fires click/drag before applying the inventory update. Sample after it returns.
        if (!session.revisions.pendingPlayerInteraction()) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!stopped && sessions.get(player.getUniqueId()) == session
                        && session.revisions.pendingPlayerInteraction()) {
                    reconcile(session);
                }
            });
        }
        session.revisions.playerInteraction();
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        DesignSession session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) observers.endSession(session.id, "player_disconnected");
    }

    public void disconnectConnection(WebSocket connection) {
        if (Bukkit.isPrimaryThread()) {
            observers.disconnectConnection(connection);
        } else if (plugin.isEnabled()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> observers.disconnectConnection(connection));
            } catch (IllegalPluginAccessException ignored) {
                // Plugin shutdown clears all observers if it races this callback.
            }
        }
    }

    public void shutdown() {
        stopped = true;
        expiry.cancel();
        HandlerList.unregisterAll(this);
        observers.clear();
        sessions.clear();
    }

    public void handle(String operation, String id, JsonElement payload, WebSocketClient client, WebSocket connection,
                       boolean trackedRead) {
        Request request;
        try {
            if (payload == null || !payload.isJsonObject()) throw new IllegalArgumentException("Expected an object");
            JsonObject data = payload.getAsJsonObject();
            if (operation.equals("gui_diff") && !data.keySet().stream()
                    .allMatch(field -> field.equals("client_id") || field.equals("player") || field.equals("session_id"))) {
                throw new IllegalArgumentException("Supported fields are player, session_id and client_id");
            }
            UUID observerId = uuid(data, "client_id");
            UUID expected = uuid(data, "session_id");
            if ((operation.equals("gui_diff") || operation.equals("gui_observer_close")) && observerId == null) {
                throw new IllegalArgumentException("client_id is required");
            }
            if (observerId != null && !client.isRpcMode(id)) {
                throw new IllegalArgumentException("Observers require an encrypted RPC request");
            }
            var observer = new GuiObservers.Observer(connection, observerId);
            String playerName = operation.equals("gui_observer_close") ? null : playerName(data);
            request = new Request(operation, id, data, client, connection, observer, playerName, expected, trackedRead);
        } catch (IllegalArgumentException e) {
            if (client.isRpcMode(id) && (operation.equals("gui_diff") || operation.equals("gui_observer_close"))) {
                client.sendResultFor(connection, id, ToolResponse.error("gui_invalid_request", e.getMessage()));
            } else {
                client.sendErrorFor(connection, id, e.getMessage());
            }
            return;
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (stopped || !client.isCurrentConnection(connection)) {
                client.discardResponse(id);
                return;
            }
            if (trackedRead && !client.isPendingGuiRead(id)) return;
            try {
                execute(request);
            } catch (IllegalArgumentException e) {
                request.error("gui_invalid_request", e.getMessage());
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "Could not handle " + operation, e);
                request.error("gui_failed", "Could not handle " + operation);
            }
        });
    }

    private void execute(Request request) {
        if (request.operation().equals("gui_observer_close")) {
            observers.disconnect(request.observer());
            JsonObject result = new JsonObject();
            result.addProperty("success", true);
            request.send(result);
            return;
        }
        if (request.observer().clientId() != null && observers.isDisconnected(request.observer())) {
            request.error("gui_observer_closed", "The GUI observer has disconnected");
            return;
        }
        Player player = Bukkit.getPlayerExact(request.playerName());
        DesignSession session = player == null ? null : sessions.get(player.getUniqueId());
        if (request.operation().equals("gui_diff")) {
            request.send(diff(request, player, session));
        } else if (player == null) {
            request.error("gui_player_offline", "Player not online: " + request.playerName());
        } else if (request.operation().equals("gui_open")) {
            open(request, player, session);
        } else if (session == null) {
            request.error("gui_no_session", "No active design session. Use gui_open first.");
        } else {
            switch (request.operation()) {
                case "gui_read" -> read(request, player, session);
                case "gui_set" -> set(request, player, session);
                case "gui_close" -> close(request, player, session);
                default -> throw new IllegalArgumentException("Unknown GUI operation");
            }
        }
    }

    private void open(Request request, Player player, DesignSession previous) {
        JsonObject data = request.data();
        String title = data.has("title") ? data.get("title").getAsString() : "Design";
        String type = data.has("type") ? data.get("type").getAsString().toLowerCase(Locale.ROOT) : "chest";
        int rows = data.has("rows") ? data.get("rows").getAsInt() : 3;
        Component titleComponent = LegacyComponentSerializer.legacyAmpersand().deserialize(title);
        Inventory inventory;
        if (type.equals("chest")) {
            if (rows < 1 || rows > 6) throw new IllegalArgumentException("Rows must be 1-6 for chest type");
            inventory = Bukkit.createInventory(null, rows * 9, titleComponent);
        } else {
            inventory = Bukkit.createInventory(null, InventoryType.valueOf(type.toUpperCase(Locale.ROOT)), titleComponent);
            rows = 1;
        }
        if (inventory.getSize() > MAX_SLOTS) throw new IllegalArgumentException("Design inventory can contain at most 54 slots");
        if (data.has("slots")) apply(inventory, parseSlots(data, inventory, false));
        DesignSession session = new DesignSession(inventory, title, type, rows, capture(inventory));
        JsonObject result = metadata(session, player, 0);
        result.add("slots", serializeInventory(inventory));
        if (previous != null) {
            result.addProperty("replaced_previous", true);
            JsonObject layout = previous.metadata();
            layout.add("layout", serializeInventory(previous.inventory));
            result.add("previous_layout", layout);
        }
        player.openInventory(inventory);
        sessions.put(player.getUniqueId(), session);
        if (previous != null) observers.endSession(previous.id, "gui_replaced");
        if (request.send(result)) acknowledge(request, player, session, 0, null);
    }

    private void read(Request request, Player player, DesignSession session) {
        GuiRevisions.Snapshot snapshot = reconcile(session);
        JsonObject result = metadata(session, player, snapshot.version());
        result.addProperty("modified_since_last_read", false);
        result.add("slots", serializeInventory(session.inventory));
        if (request.send(result)) acknowledge(request, player, session, snapshot.version(), snapshot);
    }

    private void set(Request request, Player player, DesignSession session) {
        GuiRevisions.Snapshot before = reconcile(session);
        GuiObservers.Observation seen = observers.get(request.observer(), player.getName());
        Long acknowledged = request.observer().clientId() == null ? Long.valueOf(session.legacyWriteVersion)
                : seen != null && seen.sessionId().equals(session.id) ? seen.writeVersion() : null;
        if ((request.expected() != null && !request.expected().equals(session.id))
                || acknowledged == null || acknowledged != before.version()) {
            JsonObject result = metadata(session, player, before.version());
            result.addProperty("conflict", true);
            result.addProperty("message", "The session or GUI changed since your last acknowledged state. Call gui_read before editing.");
            result.addProperty("last_read_version", acknowledged);
            result.add("current_slots", serializeInventory(session.inventory));
            request.send(result);
            return;
        }

        apply(session.inventory, parseSlots(request.data(), session.inventory, true));
        GuiRevisions.Snapshot after = session.revisions.update(capture(session.inventory), GuiRevisions.Source.AGENT);
        JsonObject result = metadata(session, player, after.version());
        result.addProperty("conflict", false);
        result.addProperty("success", true);
        result.add("slots", serializeInventory(session.inventory));
        if (request.send(result)) acknowledge(request, player, session, after.version(), null);
    }

    private void close(Request request, Player player, DesignSession session) {
        JsonObject result = metadata(session, player, reconcile(session).version());
        result.add("final_layout", serializeInventory(session.inventory));
        sessions.remove(player.getUniqueId());
        observers.endSession(session.id, "gui_closed");
        if (player.getOpenInventory().getTopInventory().equals(session.inventory)) player.closeInventory();
        request.send(result);
    }

    private JsonObject diff(Request request, Player player, DesignSession session) {
        GuiObservers.Observation seen = observers.get(request.observer(), request.playerName());
        UUID reference = request.expected() == null && seen != null ? seen.referenceSessionId() : request.expected();
        JsonObject result;
        if (session == null) {
            result = new JsonObject();
            result.addProperty("player", request.playerName());
            result.add("session_id", null);
            result.add("version", null);
        } else {
            result = metadata(session, player, reconcile(session).version());
        }
        result.addProperty("success", true);
        result.addProperty("reference_session_id", reference == null ? null : reference.toString());
        result.add("baseline_version", null);
        if (session == null) {
            result.addProperty("status", reference != null ? "session_closed"
                    : player == null ? "player_offline" : "no_session");
            if (reference != null && seen != null && reference.equals(seen.referenceSessionId())) {
                result.addProperty("end_reason", seen.endReason());
            }
        } else if (reference != null && !reference.equals(session.id)) {
            result.addProperty("status", "session_reset");
        } else if (seen == null || !seen.sessionId().equals(session.id) || seen.baseline() == null) {
            result.addProperty("status", "no_snapshot");
        } else {
            result.addProperty("baseline_version", seen.baseline().version());
            session.revisions.diff(seen.baseline(), result);
        }
        return result;
    }

    private void acknowledge(Request request, Player player, DesignSession session, long version,
                             GuiRevisions.Snapshot snapshot) {
        if (request.observer().clientId() == null) session.legacyWriteVersion = version;
        else observers.acknowledge(request.observer(), player.getName(), session.id, version, snapshot);
    }

    private static JsonObject metadata(DesignSession session, Player player, long version) {
        JsonObject result = session.metadata();
        result.addProperty("player", player.getName());
        result.addProperty("version", version);
        return result;
    }

    private GuiRevisions.Snapshot reconcile(DesignSession session) {
        return session.revisions.reconcile(capture(session.inventory));
    }

    private GuiRevisions.Slot[] capture(Inventory inventory) {
        GuiRevisions.Slot[] slots = new GuiRevisions.Slot[inventory.getSize()];
        for (int i = 0; i < slots.length; i++) {
            ItemStack item = inventory.getItem(i);
            if (item == null || item.getType().isAir()) continue;
            String fingerprint = Base64.getEncoder().encodeToString(digest.digest(item.serializeAsBytes()));
            JsonObject details = serializeItem(item);
            if (details.toString().getBytes(StandardCharsets.UTF_8).length > DIFF_ITEM_BYTES) {
                JsonObject compact = new JsonObject();
                compact.add("type", details.get("type"));
                compact.add("amount", details.get("amount"));
                compact.addProperty("details_truncated", true);
                details = compact;
            }
            slots[i] = new GuiRevisions.Slot(fingerprint, details);
        }
        return slots;
    }

    private Map<Integer, ItemStack> parseSlots(JsonObject data, Inventory inventory, boolean clear) {
        if (!data.has("slots") || !data.get("slots").isJsonArray()) {
            throw new IllegalArgumentException("slots must be an array of slot objects");
        }
        Map<Integer, ItemStack> changes = new LinkedHashMap<>();
        for (JsonElement element : data.getAsJsonArray("slots")) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Each slot must be an object");
            JsonObject slotData = element.getAsJsonObject();
            JsonElement index = slotData.get("slot");
            int slot;
            try {
                if (index == null || !index.isJsonPrimitive() || !index.getAsJsonPrimitive().isNumber()) {
                    throw new NumberFormatException();
                }
                slot = index.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw new IllegalArgumentException("Each slot requires an integer slot index");
            }
            if (slot < 0 || slot >= inventory.getSize()) continue;
            String type = slotData.has("type") ? slotData.get("type").getAsString() : null;
            if (type == null || type.equalsIgnoreCase("air") || type.isEmpty()) {
                if (clear) changes.put(slot, null);
            } else {
                ItemStack item = deserializeItem(slotData);
                if (item != null) changes.put(slot, item);
            }
        }
        return changes;
    }

    private static void apply(Inventory inventory, Map<Integer, ItemStack> changes) {
        changes.forEach(inventory::setItem);
    }

    private static UUID uuid(JsonObject data, String field) {
        if (!data.has(field)) return null;
        JsonElement element = data.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(field + " must be a UUID");
        }
        String text = element.getAsString();
        try {
            if (text.length() == 36) {
                UUID uuid = UUID.fromString(text);
                if (uuid.toString().equalsIgnoreCase(text)) return uuid;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the field name below.
        }
        throw new IllegalArgumentException(field + " must be a UUID");
    }

    private static String playerName(JsonObject data) {
        JsonElement value = data.get("player");
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank() || value.getAsString().length() > 64) {
            throw new IllegalArgumentException("player must be a non-empty name of at most 64 characters");
        }
        return value.getAsString();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonArray serializeInventory(Inventory inv) {
        JsonArray slots = new JsonArray();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (item == null || item.getType().isAir()) continue;
            JsonObject obj = serializeItem(item);
            obj.addProperty("slot", i);
            slots.add(obj);
        }
        return slots;
    }

    private JsonObject serializeItem(ItemStack item) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", item.getType().name().toLowerCase());
        obj.addProperty("amount", item.getAmount());
        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            if (meta.hasDisplayName() && meta.displayName() != null) {
                obj.addProperty("name",
                    PlainTextComponentSerializer.plainText().serialize(meta.displayName()));
                obj.addProperty("name_styled",
                    LegacyComponentSerializer.legacyAmpersand().serialize(meta.displayName()));
            }
            if (meta.hasLore() && meta.lore() != null) {
                JsonArray lore = new JsonArray();
                JsonArray loreStyled = new JsonArray();
                for (Component line : meta.lore()) {
                    lore.add(PlainTextComponentSerializer.plainText().serialize(line));
                    loreStyled.add(LegacyComponentSerializer.legacyAmpersand().serialize(line));
                }
                obj.add("lore", lore);
                obj.add("lore_styled", loreStyled);
            }
            if (meta.hasEnchants()) {
                JsonObject enchants = new JsonObject();
                meta.getEnchants().entrySet().stream()
                        .sorted(Comparator.comparing(entry -> entry.getKey().getKey().toString()))
                        .forEach(entry -> enchants.addProperty(entry.getKey().getKey().getKey(), entry.getValue()));
                obj.add("enchantments", enchants);
            }
        }
        return obj;
    }

    private ItemStack deserializeItem(JsonObject data) {
        String typeName = data.has("type") ? data.get("type").getAsString() : null;
        if (typeName == null || typeName.equalsIgnoreCase("air")) return null;

        Material mat = Material.matchMaterial(typeName.toUpperCase());
        if (mat == null) mat = Material.matchMaterial(typeName);
        if (mat == null) return null;

        int amount = data.has("amount") ? data.get("amount").getAsInt() : 1;
        ItemStack item = new ItemStack(mat, Math.max(1, amount));

        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;

        // Name: prefer name_styled, fall back to name (both treated as &-coded)
        String name = null;
        if (data.has("name_styled")) name = data.get("name_styled").getAsString();
        else if (data.has("name")) name = data.get("name").getAsString();
        if (name != null && !name.isEmpty()) {
            meta.displayName(LegacyComponentSerializer.legacyAmpersand().deserialize(name));
        }

        // Lore: prefer lore_styled, fall back to lore
        JsonArray loreArr = null;
        if (data.has("lore_styled") && data.get("lore_styled").isJsonArray()) {
            loreArr = data.getAsJsonArray("lore_styled");
        } else if (data.has("lore") && data.get("lore").isJsonArray()) {
            loreArr = data.getAsJsonArray("lore");
        }
        if (loreArr != null && loreArr.size() > 0) {
            List<Component> lore = new ArrayList<>();
            for (JsonElement el : loreArr) {
                lore.add(LegacyComponentSerializer.legacyAmpersand().deserialize(el.getAsString()));
            }
            meta.lore(lore);
        }

        // Enchantments
        if (data.has("enchantments") && data.get("enchantments").isJsonObject()) {
            JsonObject enchObj = data.getAsJsonObject("enchantments");
            for (Map.Entry<String, JsonElement> entry : enchObj.entrySet()) {
                Enchantment ench = Enchantment.getByName(entry.getKey().toUpperCase());
                if (ench == null) {
                    // Try namespaced key
                    ench = Enchantment.getByKey(org.bukkit.NamespacedKey.minecraft(entry.getKey()));
                }
                if (ench != null) {
                    meta.addEnchant(ench, entry.getValue().getAsInt(), true);
                }
            }
        }

        item.setItemMeta(meta);
        return item;
    }
}
