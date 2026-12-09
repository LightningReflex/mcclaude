package com.mcclaude.plugin.handlers;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.Test;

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
