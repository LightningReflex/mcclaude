package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.BitSet;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntFunction;

/** Inventory values and last transition per source, confined to the server thread. */
final class GuiRevisions {
    enum Source { AGENT, PLAYER_INTERACTION, UNKNOWN }

    record Slot(String semantic, JsonObject details) {
        boolean available() { return semantic != null; }
    }

    record Snapshot(long version, Slot[] slots) {
        boolean complete() {
            for (Slot slot : slots) {
                if (slot != null && !slot.available()) return false;
            }
            return true;
        }
    }

    private final long[][] changes;
    private Slot[] slots;
    private long version;
    private BitSet playerSlots;
    private Map<Integer, Slot> expectedItems;
    private long lastPlayerInteraction;

    GuiRevisions(Slot[] initial) {
        slots = initial;
        changes = new long[Source.values().length][initial.length];
    }

    void playerInteraction(BitSet affected, Map<Integer, Slot> expected) {
        lastPlayerInteraction = ++version;
        playerSlots = affected;
        expectedItems = expected;
    }

    boolean pendingPlayerInteraction() {
        return playerSlots != null;
    }

    Snapshot reconcile(Slot[] current) {
        Snapshot snapshot = update(current, slot -> playerSlots != null && playerSlots.get(slot)
                && (expectedItems == null || equal(expectedItems.get(slot), current[slot]))
                ? Source.PLAYER_INTERACTION : Source.UNKNOWN);
        playerSlots = null;
        expectedItems = null;
        return snapshot;
    }

    Snapshot update(Slot[] current, Source source) {
        return update(current, slot -> source);
    }

    private Snapshot update(Slot[] current, IntFunction<Source> classify) {
        boolean changed = false;
        for (int i = 0; i < slots.length; i++) {
            if (!available(slots[i]) && !available(current[i])) continue;
            if (!equal(slots[i], current[i])) {
                if (!changed) version++;
                Source source = available(slots[i]) && available(current[i]) ? classify.apply(i) : Source.UNKNOWN;
                changes[source.ordinal()][i] = version;
                changed = true;
            }
        }
        slots = current;
        return new Snapshot(version, slots);
    }

    void diff(Snapshot baseline, JsonObject result) {
        JsonArray added = new JsonArray();
        JsonArray removed = new JsonArray();
        JsonArray changed = new JsonArray();
        JsonArray unavailable = new JsonArray();
        for (int slot = 0; slot < slots.length; slot++) {
            Slot before = baseline.slots()[slot];
            Slot after = slots[slot];
            if (equal(before, after)) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", slot);
            entry.add("before", before == null ? null : before.details());
            entry.add("after", after == null ? null : after.details());
            if (!available(before) || !available(after)) {
                entry.addProperty("reason", "item_metadata_unverified");
                unavailable.add(entry);
                continue;
            }
            entry.addProperty("source", sourceSince(slot, baseline.version()));
            if (before == null) {
                added.add(entry);
            } else if (after == null) {
                removed.add(entry);
            } else {
                entry.addProperty("unrepresented_change", before.details().equals(after.details()));
                changed.add(entry);
            }
        }
        result.addProperty("status", !unavailable.isEmpty() ? "comparison_unavailable"
                : added.isEmpty() && removed.isEmpty() && changed.isEmpty()
                ? "unchanged" : "changed");
        result.addProperty("comparison_complete", unavailable.isEmpty());
        result.addProperty("player_interaction_since_baseline", lastPlayerInteraction > baseline.version());
        result.add("added", added);
        result.add("removed", removed);
        result.add("changed", changed);
        result.add("unavailable_slots", unavailable);
    }

    private String sourceSince(int slot, long baselineVersion) {
        Source source = null;
        for (Source candidate : Source.values()) {
            if (changes[candidate.ordinal()][slot] <= baselineVersion) continue;
            if (source != null) return "mixed";
            source = candidate;
        }
        return source == null ? "unknown" : source.name().toLowerCase(Locale.ROOT);
    }

    private static boolean available(Slot slot) {
        return slot == null || slot.available();
    }

    private static boolean equal(Slot a, Slot b) {
        return a == null && b == null || a != null && b != null && a.available() && b.available()
                && a.semantic().equals(b.semantic());
    }
}
