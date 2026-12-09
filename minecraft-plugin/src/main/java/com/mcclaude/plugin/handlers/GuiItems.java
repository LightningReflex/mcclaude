package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.ShulkerBox;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.persistence.PersistentDataType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/** Builds bounded items and recognizes them by comparison against a bounded, owned witness. */
final class GuiItems {
    static final int MAX_SLOTS = 54;
    private static final int MAX_TEXT = 512;
    private static final int MAX_TOTAL_TEXT = 2048;
    private static final int MAX_ENTRIES = 16;
    private static final int MAX_DEPTH = 3;
    private static final int MAX_WITNESSES = 64;
    private static final int PROJECTION_BYTES = 1024;
    private static final LegacyComponentSerializer STYLED = LegacyComponentSerializer.legacyAmpersand();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    record Owned(ItemStack item, JsonObject details) {}
    private record Witness(String key, ItemStack item, JsonObject details) {}
    private static final class Budget {
        int text;
        int nodes;

        String text(JsonElement value, String field, int max) {
            String string = GuiItems.text(value, field, max);
            text += string.length();
            if (text > MAX_TOTAL_TEXT) throw invalid("Item text exceeds " + MAX_TOTAL_TEXT + " characters");
            return string;
        }
    }

    private final Map<Material, ItemStack> defaults = new EnumMap<>(Material.class);
    private final Function<Material, ItemStack> defaultItem;
    private List<Witness> witnesses = List.of();

    GuiItems() {
        this(ItemStack::of);
    }

    GuiItems(Function<Material, ItemStack> defaultItem) {
        this.defaultItem = defaultItem;
    }

    static Map<Integer, Owned> parseSlots(JsonElement data, int size) {
        JsonArray slots = array(data, "slots", MAX_SLOTS);
        Map<Integer, Owned> changes = new LinkedHashMap<>();
        for (JsonElement element : slots) {
            JsonObject row = object(element, "slot");
            int slot = integer(row.get("slot"), "slot", 0, size - 1);
            changes.put(slot, owned(row, new Budget(), 1));
        }
        return changes;
    }

    void apply(Inventory inventory, Map<Integer, Owned> changes) {
        var next = new ArrayList<>(witnesses);
        for (Owned owned : changes.values()) {
            if (owned == null || find(owned.item(), next) != null || plain(owned.item())) continue;
            if (next.size() >= MAX_WITNESSES) throw invalid("This design already tracks 64 distinct item metadata variants");
            // Make a separate witness so later player actions cannot mutate the stored item.
            next.add(new Witness("owned:" + next.size(), owned.item().asOne(), owned.details()));
        }
        witnesses = next;
        changes.forEach((slot, owned) -> inventory.setItem(slot, owned == null ? null : owned.item()));
    }

    GuiRevisions.Slot[] capture(Inventory inventory) {
        var slots = new GuiRevisions.Slot[inventory.getSize()];
        for (int slot = 0; slot < slots.length; slot++) slots[slot] = capture(inventory.getItem(slot));
        return slots;
    }

    GuiRevisions.Slot capture(ItemStack item) {
        if (item == null || item.isEmpty()) return null;
        return capture(item, item.getAmount());
    }

    GuiRevisions.Slot capture(ItemStack item, int amount) {
        if (item == null || item.isEmpty() || amount <= 0) return null;
        Material type = item.getType();
        if (plain(item)) {
            return new GuiRevisions.Slot(type.name() + ":" + amount, basic(type, amount));
        }
        Witness found = find(item, witnesses);
        if (found != null) {
            JsonObject details = found.details().deepCopy();
            details.addProperty("amount", amount);
            return new GuiRevisions.Slot(found.key() + ":" + amount, project(details));
        }
        JsonObject details = basic(type, amount);
        details.addProperty("details_truncated", true);
        details.addProperty("comparison_unavailable", "item_metadata_unverified");
        return new GuiRevisions.Slot(null, details);
    }

    static JsonArray layout(GuiRevisions.Snapshot snapshot) {
        JsonArray slots = new JsonArray();
        for (int index = 0; index < snapshot.slots().length; index++) {
            var slot = snapshot.slots()[index];
            if (slot == null) continue;
            JsonObject row = slot.details().deepCopy();
            row.addProperty("slot", index);
            slots.add(project(row));
        }
        return slots;
    }

    private boolean plain(ItemStack item) {
        return defaults.computeIfAbsent(item.getType(), defaultItem).isSimilar(item);
    }

    private static Witness find(ItemStack item, List<Witness> witnesses) {
        for (Witness witness : witnesses) {
            // Compare from the bounded operand. Paper can compare unordered component maps by value
            // without materializing either item's meta, NBT, or projection.
            if (witness.item().getType() == item.getType() && witness.item().isSimilar(item)) return witness;
        }
        return null;
    }

    private static Owned owned(JsonObject data, Budget budget, int depth) {
        if (depth > MAX_DEPTH || ++budget.nodes > MAX_ENTRIES) throw invalid("Item nesting or entry limit exceeded");
        if (!data.has("type")) return null;
        String type = text(data.get("type"), "type", 128);
        if (type.isEmpty()) return null;
        Material material = Material.matchMaterial(type);
        if (material != null && material.isAir()) return null;
        if (material == null || !material.isItem()) throw invalid("Unknown item material");
        int amount = data.has("amount") ? integer(data.get("amount"), "amount", 1, 99) : 1;
        ItemStack item = ItemStack.of(material, amount);
        JsonObject details = basic(material, amount);
        var meta = item.getItemMeta();
        if (meta == null) return new Owned(item, details);

        String nameKey = data.has("name_styled") ? "name_styled" : "name";
        if (data.has(nameKey)) {
            String name = budget.text(data.get(nameKey), nameKey, MAX_TEXT);
            if (!name.isEmpty()) {
                Component component = STYLED.deserialize(name);
                meta.displayName(component);
                details.addProperty("name", PLAIN.serialize(component));
                details.addProperty("name_styled", STYLED.serialize(component));
            }
        }
        String loreKey = data.has("lore_styled") ? "lore_styled" : "lore";
        if (data.has(loreKey)) {
            List<Component> lore = new ArrayList<>();
            JsonArray plain = new JsonArray();
            JsonArray styled = new JsonArray();
            for (JsonElement line : array(data.get(loreKey), loreKey, MAX_ENTRIES)) {
                Component component = STYLED.deserialize(budget.text(line, loreKey, MAX_TEXT));
                lore.add(component);
                plain.add(PLAIN.serialize(component));
                styled.add(STYLED.serialize(component));
            }
            if (!lore.isEmpty()) {
                meta.lore(lore);
                details.add("lore", plain);
                details.add("lore_styled", styled);
            }
        }
        if (data.has("enchantments")) {
            var entries = sorted(data.get("enchantments"), "enchantments");
            JsonObject enchantments = new JsonObject();
            for (var entry : entries.entrySet()) {
                String key = bounded(entry.getKey(), "enchantment", 128);
                NamespacedKey namespaced = NamespacedKey.fromString(key.toLowerCase(Locale.ROOT));
                Enchantment enchantment = namespaced == null ? null : Enchantment.getByKey(namespaced);
                if (enchantment == null) enchantment = Enchantment.getByName(key.toUpperCase(Locale.ROOT));
                if (enchantment == null) throw invalid("Unknown enchantment");
                int level = integer(entry.getValue(), "enchantment level", 1, 255);
                meta.addEnchant(enchantment, level, true);
                enchantments.addProperty(enchantment.getKey().getKey(), level);
            }
            if (!enchantments.isEmpty()) details.add("enchantments", enchantments);
        }
        if (data.has("book_pages") || data.has("book_title") || data.has("book_author")) {
            if (!(meta instanceof BookMeta book)) throw invalid("Book fields require a written book");
            String title = budget.text(data.get("book_title"), "book_title", 32);
            String author = budget.text(data.get("book_author"), "book_author", 64);
            List<Component> pages = new ArrayList<>();
            JsonArray projected = new JsonArray();
            for (JsonElement page : array(data.get("book_pages"), "book_pages", MAX_ENTRIES)) {
                String line = budget.text(page, "book_pages", MAX_TEXT);
                pages.add(STYLED.deserialize(line));
                projected.add(line);
            }
            book.setTitle(title);
            book.setAuthor(author);
            book.pages(pages);
            details.addProperty("book_title", title);
            details.addProperty("book_author", author);
            details.add("book_pages", projected);
        }
        if (data.has("container_items")) {
            if (!(meta instanceof BlockStateMeta block) || !material.name().endsWith("SHULKER_BOX")
                    || !(block.getBlockState() instanceof ShulkerBox shulker)) {
                throw invalid("container_items requires a shulker box");
            }
            var rows = new TreeMap<Integer, Owned>();
            for (JsonElement element : array(data.get("container_items"), "container_items", MAX_ENTRIES)) {
                JsonObject row = object(element, "container item");
                int slot = integer(row.get("slot"), "container slot", 0, shulker.getInventory().getSize() - 1);
                rows.put(slot, owned(row, budget, depth + 1));
            }
            JsonArray projected = new JsonArray();
            rows.forEach((slot, child) -> {
                if (child == null) return;
                shulker.getInventory().setItem(slot, child.item());
                JsonObject row = child.details().deepCopy();
                row.addProperty("slot", slot);
                projected.add(project(row));
            });
            block.setBlockState(shulker);
            details.add("container_items", projected);
        }
        if (data.has("custom_data")) {
            JsonObject projected = new JsonObject();
            for (var entry : sorted(data.get("custom_data"), "custom_data").entrySet()) {
                String name = bounded(entry.getKey(), "custom_data key", 32);
                if (!name.matches("[a-z0-9._-]+")) throw invalid("Invalid custom_data key");
                String value = budget.text(entry.getValue(), "custom_data value", MAX_TEXT);
                meta.getPersistentDataContainer().set(NamespacedKey.fromString("mcclaude:" + name),
                        PersistentDataType.STRING, value);
                projected.addProperty(name, value);
            }
            if (!projected.isEmpty()) details.add("custom_data", projected);
        }
        item.setItemMeta(meta);
        return new Owned(item, project(details));
    }

    static JsonObject project(JsonObject details) {
        // Every input used to construct this object has passed the structural and text budgets above.
        if (details.toString().getBytes(StandardCharsets.UTF_8).length <= PROJECTION_BYTES) return details;
        JsonObject compact = new JsonObject();
        compact.add("type", details.get("type"));
        compact.add("amount", details.get("amount"));
        if (details.has("slot")) compact.add("slot", details.get("slot"));
        if (details.has("comparison_unavailable")) {
            compact.add("comparison_unavailable", details.get("comparison_unavailable"));
        }
        compact.addProperty("details_truncated", true);
        return compact;
    }

    private static JsonObject basic(Material type, int amount) {
        JsonObject details = new JsonObject();
        details.addProperty("type", type.name().toLowerCase(Locale.ROOT));
        details.addProperty("amount", amount);
        return details;
    }

    private static Map<String, JsonElement> sorted(JsonElement value, String field) {
        JsonObject object = object(value, field);
        if (object.size() > MAX_ENTRIES) throw invalid(field + " has too many entries");
        for (String key : object.keySet()) bounded(key, field + " key", 128);
        Map<String, JsonElement> ordered = new TreeMap<>();
        object.entrySet().forEach(entry -> ordered.put(entry.getKey(), entry.getValue()));
        return ordered;
    }

    static String text(JsonElement value, String field, int max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalid(field + " must be a string");
        }
        return bounded(value.getAsString(), field, max);
    }

    private static String bounded(String value, String field, int max) {
        if (value.length() > max) throw invalid(field + " exceeds " + max + " characters");
        return value;
    }

    static int integer(JsonElement value, String field, int min, int max) {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            String text = value.getAsString();
            if (text.length() <= 10) {
                try {
                    int amount = Integer.parseInt(text);
                    if (amount >= min && amount <= max) return amount;
                } catch (NumberFormatException ignored) {
                    // Report the range with the field name below.
                }
            }
        }
        throw invalid(field + " must be an integer from " + min + " to " + max);
    }

    private static JsonObject object(JsonElement value, String field) {
        if (value == null || !value.isJsonObject()) throw invalid(field + " must be an object");
        return value.getAsJsonObject();
    }

    private static JsonArray array(JsonElement value, String field, int limit) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > limit) {
            throw invalid(field + " must be an array of at most " + limit + " entries");
        }
        return value.getAsJsonArray();
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
