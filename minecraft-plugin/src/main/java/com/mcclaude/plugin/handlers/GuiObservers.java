package com.mcclaude.plugin.handlers;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Bounded leases. Closing a design releases item snapshots immediately. */
final class GuiObservers {
    private static final int LIMIT = 128;
    private static final long TTL = Duration.ofMinutes(10).toNanos();

    record Observer(Object connection, UUID clientId) {}
    private record Key(Observer observer, String player) {}
    record Candidate(UUID receipt, GuiRevisions.Snapshot snapshot, long expires) {}
    record Observation(UUID sessionId, GuiRevisions.Snapshot baseline, UUID confirmedReceipt, Candidate candidate,
                       UUID referenceSessionId, String endReason, long expires, long baselineExpires) {}

    private final LinkedHashMap<Key, Observation> entries = new LinkedHashMap<>();
    private final LinkedHashMap<Observer, Long> disconnected = new LinkedHashMap<>();
    private final LongSupplier clock;
    private final int limit;
    private final long ttl;

    GuiObservers() {
        this(System::nanoTime, LIMIT, TTL);
    }

    GuiObservers(LongSupplier clock, int limit, long ttl) {
        this.clock = clock;
        this.limit = limit;
        this.ttl = ttl;
    }

    Observation get(Observer observer, String player) {
        expire();
        return entries.get(key(observer, player));
    }

    void observe(Observer observer, String player, UUID session) {
        Observation previous = get(observer, player);
        if (previous != null && previous.sessionId().equals(session)) return;
        UUID reference = previous == null ? session : previous.referenceSessionId();
        String endReason = previous == null ? null : previous.endReason();
        put(key(observer, player), new Observation(session, null, null, null, reference, endReason, deadline(), 0));
    }

    void offer(Observer observer, String player, UUID session, UUID receipt, GuiRevisions.Snapshot snapshot) {
        observe(observer, player, session);
        Key key = key(observer, player);
        Observation previous = entries.get(key);
        long deadline = deadline();
        put(key, new Observation(session, previous.baseline(), previous.confirmedReceipt(), new Candidate(receipt, snapshot, deadline),
                previous.referenceSessionId(), previous.endReason(), deadline, previous.baselineExpires()));
    }

    GuiRevisions.Snapshot acknowledge(Observer observer, String player, UUID session, UUID receipt) {
        Observation previous = get(observer, player);
        if (previous == null || !previous.sessionId().equals(session)) return null;
        if (receipt.equals(previous.confirmedReceipt())) return previous.baseline();
        if (previous.candidate() == null || !previous.candidate().receipt().equals(receipt)) return null;
        var snapshot = previous.candidate().snapshot();
        long deadline = deadline();
        put(key(observer, player), new Observation(session, snapshot, receipt, null, session, null, deadline, deadline));
        return snapshot;
    }

    private void put(Key key, Observation observation) {
        entries.remove(key);
        if (entries.size() == limit) entries.pollFirstEntry();
        entries.put(key, observation);
    }

    private long deadline() {
        return clock.getAsLong() + ttl;
    }

    void endSession(UUID session, String reason) {
        long deadline = deadline();
        entries.replaceAll((key, prior) -> prior.sessionId().equals(session)
                ? new Observation(session, null, null, null, session, reason, deadline, 0) : prior);
    }

    void disconnect(Observer observer) {
        entries.keySet().removeIf(key -> key.observer().equals(observer));
        disconnected.remove(observer);
        if (disconnected.size() == limit) disconnected.pollFirstEntry();
        disconnected.put(observer, deadline());
    }

    boolean isDisconnected(Observer observer) {
        expire();
        return disconnected.containsKey(observer);
    }

    void disconnectConnection(Object connection) {
        entries.keySet().removeIf(key -> key.observer().connection() == connection);
        disconnected.keySet().removeIf(observer -> observer.connection() == connection);
    }

    void expire() {
        long now = clock.getAsLong();
        entries.values().removeIf(entry -> now - entry.expires() >= 0);
        disconnected.values().removeIf(deadline -> now - deadline >= 0);
        entries.replaceAll((key, entry) -> {
            Candidate candidate = entry.candidate();
            if (candidate != null && now - candidate.expires() >= 0) candidate = null;
            GuiRevisions.Snapshot baseline = entry.baseline();
            if (baseline != null && now - entry.baselineExpires() >= 0) baseline = null;
            if (baseline == entry.baseline() && candidate == entry.candidate()) return entry;
            return new Observation(entry.sessionId(), baseline, baseline == null ? null : entry.confirmedReceipt(),
                    candidate, entry.referenceSessionId(),
                    entry.endReason(), entry.expires(), entry.baselineExpires());
        });
    }

    void clear() {
        entries.clear();
        disconnected.clear();
    }

    private static Key key(Observer observer, String player) {
        return new Key(observer, player.toLowerCase(Locale.ROOT));
    }
}
