package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.Locale;

/** Inventory values and last transition per source, confined to the server thread. */
final class GuiRevisions {
    enum Source { AGENT, PLAYER_INTERACTION, UNKNOWN }

    record Slot(String fingerprint, JsonObject details) {}
    record Snapshot(long version, Slot[] slots) {}

    private final long[][] changes;
    private Slot[] slots;
    private long version;
    private boolean playerInteraction;
    private long lastPlayerInteraction;

    GuiRevisions(Slot[] initial) {
        slots = initial;
        changes = new long[Source.values().length][initial.length];
    }

    void playerInteraction() {
        lastPlayerInteraction = ++version;
        playerInteraction = true;
    }

    boolean pendingPlayerInteraction() {
        return playerInteraction;
    }

    Snapshot reconcile(Slot[] current) {
        Source source = playerInteraction ? Source.PLAYER_INTERACTION : Source.UNKNOWN;
        playerInteraction = false;
        return update(current, source);
    }

    Snapshot update(Slot[] current, Source source) {
        boolean changed = false;
        for (int i = 0; i < slots.length; i++) {
            if (!sameItem(slots[i], current[i])) {
                if (!changed) version++;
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
        for (int slot = 0; slot < slots.length; slot++) {
            Slot before = baseline.slots()[slot];
            Slot after = slots[slot];
            if (sameItem(before, after)) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("slot", slot);
            entry.add("before", before == null ? null : before.details());
            entry.add("after", after == null ? null : after.details());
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
        result.addProperty("status", added.isEmpty() && removed.isEmpty() && changed.isEmpty()
                ? "unchanged" : "changed");
        result.addProperty("player_interaction_since_baseline", lastPlayerInteraction > baseline.version());
        result.add("added", added);
        result.add("removed", removed);
        result.add("changed", changed);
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

    private static boolean sameItem(Slot a, Slot b) {
        return a == b || (a != null && b != null && a.fingerprint().equals(b.fingerprint()));
    }
}
