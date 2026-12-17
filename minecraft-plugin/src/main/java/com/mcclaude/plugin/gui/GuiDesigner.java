package com.mcclaude.plugin.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.ToolResponse;
import com.mcclaude.plugin.rpc.WebSocketClient;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import okhttp3.WebSocket;
import org.bukkit.Bukkit;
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
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitTask;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

public class GuiDesigner implements Listener {
    private final McClaudePlugin plugin;
    private final Map<UUID, DesignSession> sessions = new HashMap<>();
    private final GuiObservers observers = new GuiObservers();
    private final BukkitTask expiry;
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
        final GuiItems items;
        final GuiRevisions revisions;
        private UUID writeRevision = UUID.randomUUID();
        private long revisionVersion;
        private boolean sampleScheduled;

        DesignSession(Inventory inventory, String title, String type, int rows, GuiItems items) {
            this.inventory = inventory;
            this.title = title;
            this.type = type;
            this.rows = rows;
            this.items = items;
            this.revisions = new GuiRevisions(items.capture(inventory));
        }

        UUID writeRevision(GuiRevisions.Snapshot snapshot) {
            if (revisionVersion != snapshot.version()) {
                writeRevision = UUID.randomUUID();
                revisionVersion = snapshot.version();
            }
            return snapshot.complete() ? writeRevision : null;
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

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            DesignSession session = designAt(player, event.getView().getTopInventory());
            if (session != null) reconcile(session);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            DesignSession session = designAt(player, event.getView().getTopInventory());
            if (session != null) reconcile(session);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            DesignSession session = designAt(player, event.getView().getTopInventory());
            if (session == null) return;
            BitSet affected = new BitSet();
            Map<Integer, GuiRevisions.Slot> expected = new HashMap<>();
            int rawSlot = event.getRawSlot();
            if (rawSlot >= 0 && rawSlot < session.inventory.getSize()) {
                ItemStack slot = event.getCurrentItem();
                ItemStack cursor = event.getCursor();
                int amount = slot == null ? 0 : slot.getAmount();
                switch (event.getAction()) {
                    case PICKUP_ALL, DROP_ALL_SLOT -> expected.put(rawSlot, null);
                    case PICKUP_HALF -> expected.put(rawSlot, session.items.capture(slot, amount / 2));
                    case PICKUP_ONE, DROP_ONE_SLOT -> expected.put(rawSlot, session.items.capture(slot, amount - 1));
                    case PLACE_ALL -> expected.put(rawSlot, session.items.capture(cursor,
                            amount + (cursor == null ? 0 : cursor.getAmount())));
                    case PLACE_ONE -> expected.put(rawSlot, session.items.capture(cursor, amount + 1));
                    case SWAP_WITH_CURSOR -> expected.put(rawSlot, session.items.capture(cursor));
                    default -> { /* The event leaves this slot's result ambiguous. */ }
                }
                if (expected.containsKey(rawSlot)) affected.set(rawSlot);
            }
            playerInteraction(player, session, affected, expected);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            DesignSession session = designAt(player, event.getView().getTopInventory());
            if (session == null) return;
            BitSet affected = new BitSet();
            Map<Integer, GuiRevisions.Slot> expected = new HashMap<>();
            for (int slot = 0; slot < session.inventory.getSize(); slot++) {
                ItemStack item = event.getNewItems().get(slot);
                if (item != null) {
                    affected.set(slot);
                    expected.put(slot, session.items.capture(item));
                }
            }
            playerInteraction(player, session, affected, expected);
        }
    }

    private DesignSession designAt(Player player, Inventory inventory) {
        DesignSession session = sessions.get(player.getUniqueId());
        return session != null && session.inventory.equals(inventory) ? session : null;
    }

    private void playerInteraction(Player player, DesignSession session, BitSet affected,
                                   Map<Integer, GuiRevisions.Slot> expected) {
        // MONITOR still runs before vanilla applies the event. Listener changes already present
        // are reconciled as unknown before the event's scoped post-state is considered.
        reconcile(session);
        session.revisions.playerInteraction(affected, expected);
        if (session.sampleScheduled) return;
        session.sampleScheduled = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            session.sampleScheduled = false;
            if (!stopped && sessions.get(player.getUniqueId()) == session
                    && session.revisions.pendingPlayerInteraction()) {
                reconcile(session);
            }
        });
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
            if ((operation.equals("gui_diff") || operation.equals("gui_acknowledge")
                    || operation.equals("gui_observer_close")) && observerId == null) {
                throw new IllegalArgumentException("client_id is required");
            }
            if ((observerId != null || operation.equals("gui_set_checked")) && !client.isRpcMode(id)) {
                throw new IllegalArgumentException("Observers require an encrypted RPC request");
            }
            var observer = new GuiObservers.Observer(connection, observerId);
            String playerName = operation.equals("gui_observer_close") ? null : playerName(data);
            request = new Request(operation, id, data, client, connection, observer, playerName, expected, trackedRead);
        } catch (IllegalArgumentException e) {
            if (client.isRpcMode(id) && (operation.equals("gui_diff") || operation.equals("gui_acknowledge")
                    || operation.equals("gui_observer_close"))) {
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
        if ((request.operation().equals("gui_set") || request.operation().equals("gui_set_checked"))
                && !request.data().has("expected_revision")) {
            JsonObject result = ToolResponse.error("gui_revision_required",
                    "GUI writes require a revision. Upgrade legacy McClaude clients with the plugin, "
                            + "then pass the write_revision from a delivered GUI response as expected_revision.");
            JsonObject error = result.getAsJsonObject("error");
            error.addProperty("required_field", "expected_revision");
            error.addProperty("client_upgrade_required", true);
            request.send(result);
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
                case "gui_acknowledge" -> acknowledge(request, player, session);
                case "gui_set", "gui_set_checked" -> set(request, player, session);
                case "gui_close" -> close(request, player, session);
                default -> throw new IllegalArgumentException("Unknown GUI operation");
            }
        }
    }

    private void open(Request request, Player player, DesignSession previous) {
        JsonObject data = request.data();
        String title = data.has("title") ? GuiItems.text(data.get("title"), "title", 256) : "Design";
        String type = data.has("type") ? GuiItems.text(data.get("type"), "type", 64).toLowerCase(Locale.ROOT) : "chest";
        int rows = data.has("rows") ? GuiItems.integer(data.get("rows"), "rows", 1, 6) : 3;
        Component titleComponent = LegacyComponentSerializer.legacyAmpersand().deserialize(title);
        Inventory inventory;
        if (type.equals("chest")) {
            if (rows < 1 || rows > 6) throw new IllegalArgumentException("Rows must be 1-6 for chest type");
            inventory = Bukkit.createInventory(null, rows * 9, titleComponent);
        } else {
            inventory = Bukkit.createInventory(null, InventoryType.valueOf(type.toUpperCase(Locale.ROOT)), titleComponent);
            rows = 1;
        }
        if (inventory.getSize() > GuiItems.MAX_SLOTS) throw new IllegalArgumentException("Design inventory can contain at most 54 slots");
        GuiItems items = new GuiItems();
        if (data.has("slots")) items.apply(inventory, GuiItems.parseSlots(data.get("slots"), inventory.getSize()));
        DesignSession session = new DesignSession(inventory, title, type, rows, items);
        GuiRevisions.Snapshot snapshot = reconcile(session);
        JsonObject result = metadata(session, player, snapshot.version());
        addRevision(result, session, snapshot);
        result.add("slots", GuiItems.layout(snapshot));
        if (previous != null) {
            result.addProperty("replaced_previous", true);
            JsonObject layout = previous.metadata();
            layout.add("layout", GuiItems.layout(reconcile(previous)));
            result.add("previous_layout", layout);
        }
        player.openInventory(inventory);
        sessions.put(player.getUniqueId(), session);
        if (previous != null) observers.endSession(previous.id, "gui_replaced");
        if (request.observer().clientId() != null) {
            observers.observe(request.observer(), player.getName(), session.id);
            result.addProperty("observer_tracked", true);
        }
        request.send(result);
    }

    private void read(Request request, Player player, DesignSession session) {
        GuiRevisions.Snapshot snapshot = reconcile(session);
        JsonObject result = metadata(session, player, snapshot.version());
        result.addProperty("modified_since_last_read", false);
        addRevision(result, session, snapshot);
        result.add("slots", GuiItems.layout(snapshot));
        UUID receipt = UUID.randomUUID();
        if (request.observer().clientId() != null) {
            result.addProperty("read_receipt", receipt.toString());
            result.addProperty("observer_tracked", true);
        }
        if (request.send(result) && request.observer().clientId() != null) {
            observers.offer(request.observer(), player.getName(), session.id, receipt, snapshot);
        }
    }

    private void acknowledge(Request request, Player player, DesignSession session) {
        UUID receipt = uuid(request.data(), "read_receipt");
        if (receipt == null) throw new IllegalArgumentException("read_receipt is required");
        GuiRevisions.Snapshot snapshot = observers.acknowledge(request.observer(), player.getName(), session.id, receipt);
        if (snapshot == null) {
            request.error("gui_receipt_unavailable", "This read receipt expired, was superseded, or belongs to another observer. Call gui_read.");
            return;
        }
        JsonObject result = session.metadata();
        result.addProperty("success", true);
        result.addProperty("baseline_version", snapshot.version());
        result.addProperty("comparison_complete", snapshot.complete());
        result.addProperty("observer_tracked", true);
        request.send(result);
    }

    private void set(Request request, Player player, DesignSession session) {
        UUID expectedRevision = uuid(request.data(), "expected_revision");
        GuiRevisions.Snapshot before = reconcile(session);
        if (!before.complete()) {
            JsonObject result = ToolResponse.error("gui_comparison_unavailable",
                    "Some item metadata cannot be verified. Simplify those slots in-game and read the design again.");
            result.addProperty("status", "comparison_unavailable");
            result.addProperty("comparison_complete", false);
            result.add("current_slots", GuiItems.layout(before));
            request.send(result);
            return;
        }
        if ((request.expected() != null && !request.expected().equals(session.id))
                || !session.writeRevision(before).equals(expectedRevision)) {
            JsonObject result = metadata(session, player, before.version());
            result.addProperty("conflict", true);
            result.addProperty("message", "Call gui_read and pass its write_revision as expected_revision before editing.");
            result.add("current_slots", GuiItems.layout(before));
            request.send(result);
            return;
        }

        session.items.apply(session.inventory, GuiItems.parseSlots(request.data().get("slots"), session.inventory.getSize()));
        GuiRevisions.Snapshot after = session.revisions.update(session.items.capture(session.inventory), GuiRevisions.Source.AGENT);
        JsonObject result = metadata(session, player, after.version());
        result.addProperty("conflict", false);
        result.addProperty("success", true);
        addRevision(result, session, after);
        result.add("slots", GuiItems.layout(after));
        request.send(result);
    }

    private void close(Request request, Player player, DesignSession session) {
        GuiRevisions.Snapshot snapshot = reconcile(session);
        JsonObject result = metadata(session, player, snapshot.version());
        result.addProperty("comparison_complete", snapshot.complete());
        result.add("final_layout", GuiItems.layout(snapshot));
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
        result.addProperty("comparison_complete", false);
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

    private static void addRevision(JsonObject result, DesignSession session, GuiRevisions.Snapshot snapshot) {
        UUID revision = session.writeRevision(snapshot);
        result.addProperty("write_revision", revision == null ? null : revision.toString());
        result.addProperty("comparison_complete", snapshot.complete());
    }

    private static JsonObject metadata(DesignSession session, Player player, long version) {
        JsonObject result = session.metadata();
        result.addProperty("player", player.getName());
        result.addProperty("version", version);
        return result;
    }

    private GuiRevisions.Snapshot reconcile(DesignSession session) {
        return session.revisions.reconcile(session.items.capture(session.inventory));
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
                || value.getAsString().length() > 64 || value.getAsString().isBlank()) {
            throw new IllegalArgumentException("player must be a non-empty name of at most 64 characters");
        }
        return value.getAsString();
    }

}
