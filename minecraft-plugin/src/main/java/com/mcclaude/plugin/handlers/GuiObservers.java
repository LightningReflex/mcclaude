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
    record Observation(UUID sessionId, Long writeVersion, GuiRevisions.Snapshot baseline,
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

    void acknowledge(Observer observer, String player, UUID session, long version, GuiRevisions.Snapshot baseline) {
        expire();
        Key key = key(observer, player);
        Observation previous = entries.remove(key);
        long deadline = clock.getAsLong() + ttl;
        long baselineDeadline = deadline;
        UUID reference = session;
        String endReason = null;
        if (baseline == null && previous != null && previous.sessionId().equals(session)) {
            baseline = previous.baseline();
            baselineDeadline = previous.baselineExpires();
        }
        if (baseline == null && previous != null && previous.endReason() != null) {
            reference = previous.referenceSessionId();
            endReason = previous.endReason();
        }
        if (entries.size() == limit) entries.pollFirstEntry();
        entries.put(key, new Observation(session, version, baseline, reference, endReason, deadline, baselineDeadline));
    }

    void endSession(UUID session, String reason) {
        long deadline = clock.getAsLong() + ttl;
        entries.replaceAll((key, prior) -> prior.sessionId().equals(session)
                ? new Observation(session, null, null, session, reason, deadline, 0) : prior);
    }

    void disconnect(Observer observer) {
        entries.keySet().removeIf(key -> key.observer().equals(observer));
        disconnected.remove(observer);
        if (disconnected.size() == limit) disconnected.pollFirstEntry();
        disconnected.put(observer, clock.getAsLong() + ttl);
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
        entries.replaceAll((key, entry) -> entry.baseline() != null && now - entry.baselineExpires() >= 0
                ? new Observation(entry.sessionId(), entry.writeVersion(), null,
                    entry.referenceSessionId(), entry.endReason(), entry.expires(), 0)
                : entry);
    }

    void clear() {
        entries.clear();
        disconnected.clear();
    }

    private static Key key(Observer observer, String player) {
        return new Key(observer, player.toLowerCase(Locale.ROOT));
    }
}
