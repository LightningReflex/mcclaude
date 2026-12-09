package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class GuiDiffTest {
    @Test
    void diffsFullSnapshotsInSlotOrderWithoutAdvancing() {
        var initial = slots(item("diamond", 1, "a"), null, item("paper", 1, "b"),
                null, item("gold_ingot", 1, "c"));
        var revisions = new GuiRevisions(initial);
        var baseline = revisions.reconcile(initial);
        var current = revisions.update(slots(item("diamond", 2, "d"), item("apple", 1, "e"),
                null, item("stone", 1, "f"), item("gold_ingot", 1, "changed metadata")),
                GuiRevisions.Source.AGENT);

        JsonObject diff = diff(revisions, baseline);
        assertEquals("changed", diff.get("status").getAsString());
        assertEquals(1, diff.getAsJsonArray("added").get(0).getAsJsonObject().get("slot").getAsInt());
        assertEquals(3, diff.getAsJsonArray("added").get(1).getAsJsonObject().get("slot").getAsInt());
        assertTrue(diff.getAsJsonArray("added").get(0).getAsJsonObject().get("before").isJsonNull());
        assertEquals(2, diff.getAsJsonArray("removed").get(0).getAsJsonObject().get("slot").getAsInt());
        assertTrue(diff.getAsJsonArray("removed").get(0).getAsJsonObject().get("after").isJsonNull());
        JsonObject amount = diff.getAsJsonArray("changed").get(0).getAsJsonObject();
        assertEquals(1, amount.getAsJsonObject("before").get("amount").getAsInt());
        assertEquals(2, amount.getAsJsonObject("after").get("amount").getAsInt());
        assertEquals("agent", amount.get("source").getAsString());
        assertTrue(diff.getAsJsonArray("changed").get(1).getAsJsonObject().get("unrepresented_change").getAsBoolean());
        assertEquals(diff, diff(revisions, baseline));
        assertEquals("unchanged", diff(revisions, current).get("status").getAsString());
    }

    @Test
    void marksObservedInteractionWithoutClaimingAuthorship() {
        var initial = slots(item("stone", 1, "a"), null, null);
        var revisions = new GuiRevisions(initial);
        var baseline = revisions.reconcile(initial);
        revisions.playerInteraction();
        var noOp = revisions.reconcile(initial);
        assertNotEquals(baseline.version(), noOp.version());
        assertTrue(diff(revisions, baseline).get("player_interaction_since_baseline").getAsBoolean());
        assertEquals("unchanged", diff(revisions, baseline).get("status").getAsString());

        revisions.playerInteraction();
        var moved = slots(null, item("stone", 1, "a"), null);
        var afterPlayer = revisions.reconcile(moved);
        assertEquals("player_interaction", diff(revisions, baseline).getAsJsonArray("removed")
                .get(0).getAsJsonObject().get("source").getAsString());
        revisions.update(slots(null, item("stone", 2, "b"), null), GuiRevisions.Source.AGENT);
        revisions.reconcile(slots(null, item("stone", 2, "b"), item("gold", 1, "c")));
        JsonObject result = diff(revisions, baseline);
        assertEquals("mixed", result.getAsJsonArray("added").get(0).getAsJsonObject().get("source").getAsString());
        assertEquals("unknown", result.getAsJsonArray("added").get(1).getAsJsonObject().get("source").getAsString());
        assertEquals("agent", diff(revisions, afterPlayer).getAsJsonArray("changed")
                .get(0).getAsJsonObject().get("source").getAsString());
    }

    @Test
    void isolatesObserversAndSeparatesDiffBaselineFromWriteAcknowledgement() {
        var observations = new GuiObservers();
        Object socket = new Object();
        var a = new GuiObservers.Observer(socket, UUID.randomUUID());
        var b = new GuiObservers.Observer(socket, UUID.randomUUID());
        var otherConnection = new GuiObservers.Observer(new Object(), a.clientId());
        UUID session = UUID.randomUUID();
        var original = new GuiRevisions.Snapshot(1, slots(item("stone", 1, "a")));
        var later = new GuiRevisions.Snapshot(2, slots(item("stone", 2, "b")));
        observations.acknowledge(a, "Player", session, original.version(), original);
        observations.acknowledge(b, "Player", session, later.version(), later);
        observations.acknowledge(a, "Player", session, 3, null);
        assertEquals(original, observations.get(a, "player").baseline());
        assertEquals(3, observations.get(a, "player").writeVersion());
        assertEquals(later, observations.get(b, "Player").baseline());
        assertNull(observations.get(otherConnection, "Player"));
        assertNull(observations.get(a, "Other"));
        observations.acknowledge(a, "Player", session, later.version(), later);
        assertEquals(later, observations.get(a, "Player").baseline());

        observations.endSession(session, "gui_replaced");
        UUID reopened = UUID.randomUUID();
        observations.acknowledge(a, "Player", reopened, 0, null);
        var afterReplace = observations.get(a, "Player");
        assertEquals(reopened, afterReplace.sessionId());
        assertEquals(session, afterReplace.referenceSessionId());
        assertNull(afterReplace.baseline());
        assertEquals("gui_replaced", observations.get(b, "Player").endReason());
        assertNull(observations.get(b, "Player").baseline());
    }

    @Test
    void enforcesCapacityTimeoutAndDisconnectCleanup() {
        AtomicLong clock = new AtomicLong();
        var observations = new GuiObservers(clock::get, 2, 20);
        Object socket = new Object();
        var a = new GuiObservers.Observer(socket, UUID.randomUUID());
        var b = new GuiObservers.Observer(socket, UUID.randomUUID());
        var c = new GuiObservers.Observer(new Object(), UUID.randomUUID());
        UUID session = UUID.randomUUID();
        var snapshot = new GuiRevisions.Snapshot(1, slots(item("stone", 1, "a")));
        observations.acknowledge(a, "Player", session, 1, snapshot);
        observations.acknowledge(b, "Player", session, 1, snapshot);
        observations.acknowledge(c, "Player", session, 1, snapshot);
        assertNull(observations.get(a, "Player"));
        clock.set(15);
        observations.acknowledge(b, "Player", session, 2, null);
        clock.set(20);
        observations.expire();
        assertNull(observations.get(c, "Player"));
        assertNull(observations.get(b, "Player").baseline());
        assertEquals(2, observations.get(b, "Player").writeVersion());

        observations.disconnect(b);
        assertNull(observations.get(b, "Player"));
        assertTrue(observations.isDisconnected(b));
        observations.acknowledge(a, "Player", session, 1, snapshot);
        observations.disconnectConnection(socket);
        assertNull(observations.get(a, "Player"));
        assertFalse(observations.isDisconnected(b));
        observations.acknowledge(c, "Player", session, 1, snapshot);
        observations.clear();
        assertNull(observations.get(c, "Player"));
    }

    private GuiRevisions.Slot item(String type, int amount, String fingerprint) {
        JsonObject details = new JsonObject();
        details.addProperty("type", type);
        details.addProperty("amount", amount);
        return new GuiRevisions.Slot(fingerprint, details);
    }

    private GuiRevisions.Slot[] slots(GuiRevisions.Slot... slots) {
        return slots;
    }

    private JsonObject diff(GuiRevisions revisions, GuiRevisions.Snapshot baseline) {
        JsonObject result = new JsonObject();
        revisions.diff(baseline, result);
        return result;
    }
}
