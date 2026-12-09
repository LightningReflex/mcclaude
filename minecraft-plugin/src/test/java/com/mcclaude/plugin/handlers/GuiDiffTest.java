package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.BitSet;
import java.util.Map;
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
        revisions.playerInteraction(affected(1), null);
        var noOp = revisions.reconcile(initial);
        assertNotEquals(baseline.version(), noOp.version());
        assertTrue(diff(revisions, baseline).get("player_interaction_since_baseline").getAsBoolean());
        assertEquals("unchanged", diff(revisions, baseline).get("status").getAsString());

        revisions.playerInteraction(affected(0, 1), null);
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
    void isolatesObserversAndCommitsOnlyTheExplicitReadReceipt() {
        var observations = new GuiObservers();
        Object socket = new Object();
        var a = new GuiObservers.Observer(socket, UUID.randomUUID());
        var b = new GuiObservers.Observer(socket, UUID.randomUUID());
        var otherConnection = new GuiObservers.Observer(new Object(), a.clientId());
        UUID session = UUID.randomUUID();
        var original = new GuiRevisions.Snapshot(1, slots(item("stone", 1, "a")));
        var later = new GuiRevisions.Snapshot(2, slots(item("stone", 2, "b")));
        UUID receipt = offerAndAcknowledge(observations, a, session, original);
        offerAndAcknowledge(observations, b, session, later);
        UUID newReceipt = UUID.randomUUID();
        observations.offer(a, "Player", session, newReceipt, later);
        assertEquals(original, observations.get(a, "player").baseline());
        assertEquals(original, observations.acknowledge(a, "Player", session, receipt));
        assertNull(observations.acknowledge(b, "Player", session, newReceipt));
        assertEquals(later, observations.get(b, "Player").baseline());
        assertNull(observations.get(otherConnection, "Player"));
        assertNull(observations.get(a, "Other"));
        assertEquals(later, observations.acknowledge(a, "Player", session, newReceipt));
        assertEquals(later, observations.acknowledge(a, "Player", session, newReceipt));
        assertNull(observations.acknowledge(a, "Player", session, receipt));
        assertEquals(later, observations.get(a, "Player").baseline());

        observations.endSession(session, "gui_replaced");
        UUID reopened = UUID.randomUUID();
        observations.observe(a, "Player", reopened);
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
        offerAndAcknowledge(observations, a, session, snapshot);
        offerAndAcknowledge(observations, b, session, snapshot);
        offerAndAcknowledge(observations, c, session, snapshot);
        assertNull(observations.get(a, "Player"));
        clock.set(15);
        UUID receipt = UUID.randomUUID();
        observations.offer(b, "Player", session, receipt, snapshot);
        clock.set(20);
        observations.expire();
        assertNull(observations.get(c, "Player"));
        assertNull(observations.get(b, "Player").baseline());
        assertEquals(receipt, observations.get(b, "Player").candidate().receipt());

        observations.disconnect(b);
        assertNull(observations.get(b, "Player"));
        assertTrue(observations.isDisconnected(b));
        offerAndAcknowledge(observations, a, session, snapshot);
        observations.disconnectConnection(socket);
        assertNull(observations.get(a, "Player"));
        assertFalse(observations.isDisconnected(b));
        offerAndAcknowledge(observations, c, session, snapshot);
        observations.clear();
        assertNull(observations.get(c, "Player"));
    }

    @Test
    void simultaneousActionsOnlyAttributeTheirOwnSlotsAndExpectedDragValues() {
        var initial = slots(item("diamond", 1, "original"), null, null, null, null);
        var revisions = new GuiRevisions(initial);
        var baseline = revisions.reconcile(initial);
        var pluginBefore = slots(item("paper", 1, "plugin"), null, null, null, null);
        revisions.reconcile(pluginBefore);
        revisions.playerInteraction(affected(1), null);
        var priorClick = slots(pluginBefore[0], item("diamond", 1, "click"), null, null, null);
        revisions.reconcile(priorClick);
        var expected = item("stone", 1, "dragon");
        revisions.playerInteraction(affected(2, 3), Map.of(2, expected, 3, expected));
        revisions.reconcile(slots(priorClick[0], priorClick[1], expected, item("apple", 1, "unexpected"),
                item("paper", 1, "outside")));
        JsonObject diff = diff(revisions, baseline);
        assertEquals("unknown", diff.getAsJsonArray("changed").get(0).getAsJsonObject().get("source").getAsString());
        var added = diff.getAsJsonArray("added");
        assertEquals("player_interaction", added.get(0).getAsJsonObject().get("source").getAsString());
        assertEquals("player_interaction", added.get(1).getAsJsonObject().get("source").getAsString());
        assertEquals("unknown", added.get(2).getAsJsonObject().get("source").getAsString());
        assertEquals("unknown", added.get(3).getAsJsonObject().get("source").getAsString());
    }

    @Test
    void unverifiedSlotsHaveNoEqualityOrAttribution() {
        var unknown = item("paper", 1, null);
        var revisions = new GuiRevisions(slots(unknown, null));
        var baseline = revisions.reconcile(slots(unknown, null));
        revisions.playerInteraction(affected(0, 1), null);
        var current = revisions.reconcile(slots(unknown, item("diamond", 1, "plain")));
        assertFalse(current.complete());
        var result = diff(revisions, baseline);
        assertEquals("comparison_unavailable", result.get("status").getAsString());
        assertFalse(result.get("comparison_complete").getAsBoolean());
        assertTrue(result.getAsJsonArray("changed").isEmpty());
        assertEquals(1, result.getAsJsonArray("added").size());
        assertFalse(result.getAsJsonArray("unavailable_slots").get(0).getAsJsonObject().has("source"));
    }

    private UUID offerAndAcknowledge(GuiObservers observations, GuiObservers.Observer observer, UUID session,
                                     GuiRevisions.Snapshot snapshot) {
        UUID receipt = UUID.randomUUID();
        observations.offer(observer, "Player", session, receipt, snapshot);
        assertSame(snapshot, observations.acknowledge(observer, "Player", session, receipt));
        return receipt;
    }

    private BitSet affected(int... slots) {
        BitSet bits = new BitSet();
        for (int slot : slots) bits.set(slot);
        return bits;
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
