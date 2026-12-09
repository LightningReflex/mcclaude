package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class GuiItemsTest {
    @Test
    void anUnverifiedItemIsNeverClonedHashedOrAskedToProduceMetadata() {
        var plain = new Probe(true);
        var registry = new GuiItems(material -> plain);
        var unverified = new Probe(false);
        var captured = registry.capture(unverified);
        assertEquals(1, plain.comparisons);
        assertEquals(0, unverified.comparisons);
        assertFalse(captured.available());
        assertEquals("item_metadata_unverified", captured.details().get("comparison_unavailable").getAsString());
        assertEquals("paper", captured.details().get("type").getAsString());
        assertEquals(3, captured.details().get("amount").getAsInt());
        assertTrue(registry.capture(plain).available());
    }

    @Test
    void projectionCapCountsMultibyteNamesAndEveryAmountOrSlotAdjustment() {
        for (String name : new String[]{"x".repeat(485), "日".repeat(161) + "xy"}) {
            JsonObject item = new JsonObject();
            item.addProperty("type", "paper");
            item.addProperty("amount", 1);
            item.addProperty("name", name);
            item.addProperty("name_styled", name);
            assertEquals(1024, bytes(item));
            assertSame(item, GuiItems.project(item));

            var snapshot = new GuiRevisions.Snapshot(0,
                    new GuiRevisions.Slot[]{new GuiRevisions.Slot("fixture", item)});
            JsonObject layout = GuiItems.layout(snapshot).get(0).getAsJsonObject();
            assertTrue(layout.get("details_truncated").getAsBoolean());
            assertEquals(0, layout.get("slot").getAsInt());
            assertTrue(bytes(layout) <= 1024);

            item.addProperty("amount", 10);
            assertEquals(1025, bytes(item));
            JsonObject projected = GuiItems.project(item);
            assertTrue(projected.get("details_truncated").getAsBoolean());
            assertEquals(10, projected.get("amount").getAsInt());
            assertTrue(bytes(projected) <= 1024);
        }
    }

    private static int bytes(JsonObject value) {
        return value.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static final class Probe extends ItemStack {
        final boolean bounded;
        int comparisons;

        Probe(boolean bounded) {
            this.bounded = bounded;
        }

        @Override public Material getType() { return Material.PAPER; }
        @Override public int getAmount() { return 3; }
        @Override public boolean isEmpty() { return false; }

        @Override
        public boolean isSimilar(ItemStack other) {
            assertTrue(bounded);
            comparisons++;
            return ((Probe) other).bounded;
        }

        @Override public boolean hasItemMeta() { return fail("Eagerly inspecting metadata"); }
        @Override public ItemMeta getItemMeta() { return fail("Eagerly copying metadata"); }
        @Override public byte[] serializeAsBytes() { return fail("Eagerly encoding metadata"); }
        @Override public ItemStack clone() { return fail("Cloning unverified item"); }
        @Override public int hashCode() { return fail("Hashing item metadata"); }
    }
}
