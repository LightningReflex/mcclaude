package com.mcclaude.plugin.worldedit;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** One server lifetime. The executor owns the lease until it can attest to quiescence. */
final class WorldEditOperationRegistry {
    static final int CAPACITY = 256;
    static final Duration RETENTION = Duration.ofMinutes(15);
    static final String UUID_TEXT = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Pattern OPERATION_ID = Pattern.compile(UUID_TEXT + "\\." + UUID_TEXT);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile(UUID_TEXT);
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    enum State { QUEUED, RUNNING, PUBLISHING, CANCEL_REQUESTED, TIMED_OUT, COMPLETED, FAILED, CANCELLED, OUTCOME_UNCERTAIN }
    enum Evidence { COMPLETED, FAILED, STOPPED }

    record Snapshot(String operationId, State state, boolean started, boolean stopRequested,
                    boolean timedOut, boolean quiesced, int changed, String detail, String clipboardId,
                    String schematicName, boolean publicationAdmitted, int stepsCompleted, int stepsTotal) {}
    record Lookup(Snapshot operation, String error) {}
    record Admission(Snapshot operation, Lease lease, String error) {}
    private record RequestKey(String owner, String idempotencyKey) {}

    private static final class Entry {
        final RequestKey key;
        final String id;
        final String digest;
        final String reference;
        final long timeoutNanos;
        final long deadline;
        State state = State.QUEUED;
        boolean started;
        boolean stopRequested;
        boolean timedOut;
        boolean quiesced;
        boolean publicationAdmitted;
        int stepsCompleted;
        int stepsTotal;
        long finishedAt;
        int changed;
        String detail;
        String clipboardId;
        String schematicName;

        Entry(RequestKey key, String id, String digest, String reference, long timeoutNanos, long now) {
            this.key = key;
            this.id = id;
            this.digest = digest;
            this.reference = reference;
            this.timeoutNanos = timeoutNanos;
            this.deadline = now + timeoutNanos;
        }

        Snapshot snapshot() {
            return new Snapshot(id, state, started, stopRequested, timedOut, quiesced, changed, detail, clipboardId,
                    schematicName, publicationAdmitted, stepsCompleted, stepsTotal);
        }
    }

    final class Lease {
        private final Entry entry;

        private Lease(Entry entry) { this.entry = entry; }

        void progress(int completed, int total) {
            synchronized (WorldEditOperationRegistry.this) {
                if (entry.started && !entry.quiesced) {
                    entry.stepsCompleted = completed;
                    entry.stepsTotal = total;
                }
            }
        }

        /** The executor must claim before doing work. A false result means it must never start. */
        boolean claim() {
            synchronized (WorldEditOperationRegistry.this) {
                sweep(clock.getAsLong());
                if (entry.state != State.QUEUED) return false;
                entry.started = true;
                entry.state = State.RUNNING;
                return true;
            }
        }

        boolean stopRequested() {
            synchronized (WorldEditOperationRegistry.this) {
                sweep(clock.getAsLong());
                return entry.stopRequested;
            }
        }

        /** The single decision point that orders a stop against a file or clipboard publication. */
        boolean beginPublication() {
            synchronized (WorldEditOperationRegistry.this) {
                sweep(clock.getAsLong());
                if (closed || entry.state != State.RUNNING || entry.stopRequested) return false;
                entry.publicationAdmitted = true;
                entry.state = State.PUBLISHING;
                return true;
            }
        }

        /** Call only after the executor and its downstream work have quiesced. */
        boolean settle(Evidence evidence) {
            return settle(evidence, 0, null);
        }

        boolean settle(Evidence evidence, int changed, String detail) {
            return settle(evidence, changed, detail, null, null);
        }

        boolean settle(Evidence evidence, int changed, String detail, String clipboardId, String schematicName) {
            synchronized (WorldEditOperationRegistry.this) {
                if (!entry.started || entry.quiesced || evidence == Evidence.STOPPED && entry.publicationAdmitted) return false;
                long now = clock.getAsLong();
                sweep(now);
                entry.changed = changed;
                entry.detail = detail;
                entry.clipboardId = clipboardId;
                entry.schematicName = schematicName;
                finish(entry, switch (evidence) {
                    case COMPLETED -> State.COMPLETED;
                    case FAILED -> State.FAILED;
                    case STOPPED -> State.CANCELLED;
                }, now);
                return true;
            }
        }

        void markUncertain(String detail) {
            synchronized (WorldEditOperationRegistry.this) {
                if (!entry.started || entry.quiesced) return;
                entry.state = State.OUTCOME_UNCERTAIN;
                entry.changed = -1;
                entry.detail = detail;
            }
        }
    }

    private final String epoch = UUID.randomUUID().toString();
    private final LinkedHashMap<String, Entry> operations = new LinkedHashMap<>();
    private final Map<RequestKey, Entry> requests = new HashMap<>();
    private final LongSupplier clock;
    private final int capacity;
    private final long retention;
    private int active;
    private boolean closed;

    WorldEditOperationRegistry() { this(System::nanoTime, CAPACITY, RETENTION); }

    WorldEditOperationRegistry(LongSupplier clock, int capacity, Duration retention) {
        this.clock = clock;
        this.capacity = capacity;
        this.retention = retention.toNanos();
    }

    static boolean validId(String id) { return id != null && OPERATION_ID.matcher(id).matches(); }

    String epoch() { return epoch; }

    /** The caller must pass the verified principal and the digest of the validated request. */
    synchronized Admission admit(String owner, String idempotencyKey, String digest, Duration timeout, int maxActive) {
        return admit(owner, idempotencyKey, digest, digest, timeout, maxActive);
    }

    synchronized Admission retry(String owner, String key, String reference, Duration timeout) {
        sweep(clock.getAsLong());
        var prior = requests.get(new RequestKey(owner, key));
        if (prior == null) return null;
        if (!prior.reference.equals(reference) || prior.timeoutNanos != timeout.toNanos()) {
            return new Admission(null, null, "worldedit_idempotency_mismatch");
        }
        return new Admission(prior.snapshot(), null, null);
    }

    synchronized Admission admit(String owner, String idempotencyKey, String digest, String reference,
                                 Duration timeout, int maxActive) {
        Objects.requireNonNull(owner);
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()
                || digest == null || !DIGEST.matcher(digest).matches() || timeout == null
                || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(10)) > 0) {
            return new Admission(null, null, "worldedit_operation_invalid");
        }
        long now = clock.getAsLong();
        sweep(now);
        if (closed) return new Admission(null, null, "worldedit_operation_registry_closed");
        var key = new RequestKey(owner, idempotencyKey);
        var prior = requests.get(key);
        long timeoutNanos = timeout.toNanos();
        if (prior != null) {
            if (!prior.digest.equals(digest) || !prior.reference.equals(reference) || prior.timeoutNanos != timeoutNanos) {
                return new Admission(null, null, "worldedit_idempotency_mismatch");
            }
            return new Admission(prior.snapshot(), null, null);
        }
        if (active >= maxActive || operations.size() >= capacity) {
            return new Admission(null, null, "worldedit_operation_busy");
        }
        var entry = new Entry(key, epoch + "." + UUID.randomUUID(), digest, reference, timeoutNanos, now);
        operations.put(entry.id, entry);
        requests.put(key, entry);
        active++;
        return new Admission(entry.snapshot(), new Lease(entry), null);
    }

    synchronized Lookup lookup(String owner, String id, boolean cancel) {
        if (!validId(id)) return new Lookup(null, "worldedit_operation_invalid");
        if (!id.startsWith(epoch + ".")) return new Lookup(null, "worldedit_operation_epoch_unavailable");
        long now = clock.getAsLong();
        sweep(now);
        var entry = operations.get(id);
        if (entry == null || !entry.key.owner().equals(owner)) return new Lookup(null, "worldedit_operation_not_found");
        if (cancel && !entry.quiesced) requestStop(entry, false, now);
        return new Lookup(entry.snapshot(), null);
    }

    synchronized int activeCount() {
        sweep(clock.getAsLong());
        return active;
    }

    synchronized List<Snapshot> recent(String owner) {
        sweep(clock.getAsLong());
        return operations.reversed().values().stream().filter(entry -> entry.key.owner().equals(owner))
                .limit(16).map(Entry::snapshot).toList();
    }

    synchronized void close() {
        closed = true;
        long now = clock.getAsLong();
        sweep(now);
        for (var entry : operations.values()) {
            if (!entry.quiesced) requestStop(entry, false, now);
        }
    }

    private void sweep(long now) {
        var iterator = operations.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.quiesced && !entry.timedOut && now - entry.deadline >= 0) {
                requestStop(entry, true, now);
            }
            if (entry.quiesced && now - entry.finishedAt >= retention) {
                iterator.remove();
                requests.remove(entry.key);
            }
        }
    }

    private void requestStop(Entry entry, boolean timeout, long now) {
        entry.stopRequested = true;
        entry.timedOut |= timeout;
        if (entry.state == State.OUTCOME_UNCERTAIN || entry.publicationAdmitted) return;
        if (!entry.started) {
            finish(entry, entry.timedOut ? State.TIMED_OUT : State.CANCELLED, now);
        } else {
            entry.state = entry.timedOut ? State.TIMED_OUT : State.CANCEL_REQUESTED;
        }
    }

    private void finish(Entry entry, State state, long now) {
        entry.state = state;
        entry.quiesced = true;
        entry.finishedAt = now;
        active--;
    }
}
