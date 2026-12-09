package com.mcclaude.plugin.handlers;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.mcclaude.plugin.handlers.UnicodeSimpleFold.fold;

final class ConsoleBuffer {
    static final int CAPACITY = 500;
    static final int MAX_MESSAGE = 8192;
    static final int MAX_LIMIT = 100;
    static final int MAX_WAIT_MS = 20_000;
    static final int MAX_FILTER = 128;
    static final int MAX_WAITERS = 16;
    static final int MAX_CLIENT_WAITERS = 4;
    static final long MAX_CURSOR = 9_007_199_254_740_991L;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL");

    record Entry(long sequence, long timestampMs, String level, String logger, String message,
                 String foldedMessage, boolean exception, boolean truncated) {
        String legacyLine() {
            String text = truncated ? message + " [McClaude: line truncated]" : message;
            if (exception) {
                return text;
            }
            String shortLogger = logger.substring(logger.lastIndexOf('.') + 1);
            return "[" + TIME.format(Instant.ofEpochMilli(timestampMs)) + " " + level
                    + "] [" + shortLogger + "]: " + text;
        }
    }

    record Filter(String contains, String level) {
        static final Filter ALL = new Filter(null, null);

        Filter {
            if (contains != null && (contains.isEmpty() || contains.length() > MAX_FILTER)) {
                throw new IllegalArgumentException("contains must have 1–128 characters");
            }
            if (level != null && !LEVELS.contains(level)) {
                throw new IllegalArgumentException("level must be TRACE, DEBUG, INFO, WARN, ERROR, or FATAL");
            }
            contains = contains == null ? null : fold(contains);
        }

        boolean matches(Entry entry) {
            return (level == null || level.equals(entry.level))
                    && (contains == null || entry.foldedMessage.contains(contains));
        }
    }

    record Gap(long from, long to) {
        long missed() { return to - from + 1; }
    }

    record Mark(String streamId, long cursor) {}
    record Page(String streamId, List<Entry> entries, long nextCursor, Long oldest, Long newest, Gap gap, boolean hasMore) {}
    record Legacy(List<String> lines, int total) {}
    record Reply(String status, Page page) {}
    record Completion(Reply outcome, boolean deliver) {}
    static final class CursorUnavailable extends IllegalArgumentException {
        CursorUnavailable() {
            super("Cursor is outside this console stream. Read again from cursor 0.");
        }
    }
    private record Key(Object connection, String requestId) {}

    private static final class Waiter {
        final Key key;
        final String client;
        final long deadline;
        final Filter filter;
        final CompletableFuture<Completion> reply = new CompletableFuture<>();
        long scanned;
        ScheduledFuture<?> timer;
        ScheduledFuture<?> delivery;
        Reply terminal;

        Waiter(Key key, String client, long scanned, long deadline, Filter filter) {
            this.key = key;
            this.client = client;
            this.scanned = scanned;
            this.deadline = deadline;
            this.filter = filter;
        }
    }

    private String streamId = UUID.randomUUID().toString();
    private final Entry[] ring = new Entry[CAPACITY];
    private final Set<Object> connections = new HashSet<>();
    private final Map<Key, Waiter> waiters = new HashMap<>();
    private final LongSupplier clock;
    private long newest;
    private int retained;
    private Object capture;
    private ScheduledThreadPoolExecutor deadlines;
    private ScheduledThreadPoolExecutor deliveries;

    ConsoleBuffer() {
        this(System::nanoTime, 0);
    }

    ConsoleBuffer(LongSupplier clock, long cursor) {
        this.clock = clock;
        this.newest = cursor;
    }

    synchronized Object start() {
        if (capture == null) {
            deadlines = executor("McClaude console deadlines");
            deliveries = executor("McClaude console replies");
            capture = new Object();
        }
        return capture;
    }

    private static ScheduledThreadPoolExecutor executor(String name) {
        var executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    void stop() {
        List<Waiter> cancelled;
        synchronized (this) {
            connections.clear();
            cancelled = List.copyOf(waiters.values());
            cancelled.forEach(this::abandon);
            if (capture != null) {
                capture = null;
                deadlines.shutdownNow();
                deliveries.shutdownNow();
            }
        }
        cancelled.forEach(ConsoleBuffer::completeAbandoned);
    }

    synchronized void open(Object connection) {
        if (capture != null) {
            connections.add(connection);
        }
    }

    void close(Object connection) {
        List<Waiter> cancelled;
        synchronized (this) {
            connections.remove(connection);
            cancelled = waiters.values().stream().filter(waiter -> waiter.key.connection.equals(connection)).toList();
            cancelled.forEach(this::abandon);
        }
        cancelled.forEach(ConsoleBuffer::completeAbandoned);
    }

    void cancel(Object connection, String requestId) {
        Waiter waiter;
        synchronized (this) {
            waiter = waiters.get(new Key(connection, requestId));
            if (waiter != null) {
                abandon(waiter);
            }
        }
        if (waiter != null) {
            completeAbandoned(waiter);
        }
    }

    synchronized Mark mark() {
        return new Mark(streamId, newest);
    }

    synchronized void append(Object source, long timestampMs, String level, String logger, String text, boolean exception) {
        if (capture == null || capture != source) {
            return;
        }
        String message = bounded(text, MAX_MESSAGE);
        String folded = fold(message);
        long now = clock.getAsLong();
        // Arbitrate before this entry can enter a timeout snapshot, even if the timer is late.
        for (Waiter waiter : waiters.values()) {
            if (waiter.terminal == null && now - waiter.deadline >= 0) {
                terminate(waiter, new Reply("timeout", snapshot(List.of(), waiter.scanned, null)));
            }
        }
        if (newest == MAX_CURSOR) {
            streamId = UUID.randomUUID().toString();
            newest = 0;
            retained = 0;
            Arrays.fill(ring, null);
            for (Waiter waiter : waiters.values()) {
                if (waiter.terminal == null) {
                    terminate(waiter, new Reply("reset", null));
                }
            }
        }
        long sequence = ++newest;
        Entry entry = new Entry(sequence, timestampMs, bounded(level, 32), bounded(logger, 256), message,
                folded, exception, text.length() != message.length());
        ring[index(sequence)] = entry;
        retained = Math.min(retained + 1, CAPACITY);
        for (Waiter waiter : waiters.values()) {
            if (waiter.terminal == null) {
                waiter.scanned = sequence;
                if (waiter.filter.matches(entry)) {
                    terminate(waiter, new Reply("ready", snapshot(List.of(entry), sequence, null)));
                }
            }
        }
    }

    synchronized Page tail(long cursor, int limit, Filter filter, String stream) {
        validateCursor(cursor, stream);
        return page(cursor, limit, filter);
    }

    synchronized Page after(Mark start) {
        return page(start.streamId.equals(streamId) ? start.cursor : 0, CAPACITY, Filter.ALL);
    }

    Legacy legacy(int lines, String filter) {
        List<Entry> entries;
        int total;
        synchronized (this) {
            total = retained;
            int count = Math.clamp(lines, 0, total);
            entries = page(newest - count, count, Filter.ALL).entries;
        }
        String needle = filter == null ? "" : fold(filter);
        var result = entries.stream().map(Entry::legacyLine)
                .filter(line -> needle.isEmpty() || fold(line).contains(needle)).toList();
        return new Legacy(result, total);
    }

    synchronized CompletableFuture<Completion> await(Object connection, String requestId, String client,
                                                 long cursor, int limit, Filter filter, String stream, int timeoutMs) {
        if (!connections.contains(connection)) {
            return CompletableFuture.completedFuture(new Completion(new Reply("cancelled", null), false));
        }
        validateCursor(cursor, stream);
        Page page = page(cursor, limit, filter);
        if (!page.entries.isEmpty() || page.gap != null) {
            return immediate("ready", page);
        }
        if (timeoutMs == 0) {
            return immediate("timeout", page);
        }
        Key key = new Key(connection, requestId);
        if (waiters.containsKey(key) || waiters.size() >= MAX_WAITERS
                || waiters.values().stream().filter(waiter -> waiter.client.equals(client)).count() >= MAX_CLIENT_WAITERS) {
            return immediate("busy", null);
        }
        long duration = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        Waiter waiter = new Waiter(key, client, page.nextCursor, clock.getAsLong() + duration, filter);
        waiters.put(key, waiter);
        waiter.timer = deadlines.schedule(() -> expire(waiter), duration, TimeUnit.NANOSECONDS);
        return waiter.reply;
    }

    private static CompletableFuture<Completion> immediate(String status, Page page) {
        return CompletableFuture.completedFuture(new Completion(new Reply(status, page), true));
    }

    private synchronized void expire(Waiter waiter) {
        if (waiters.get(waiter.key) != waiter || waiter.terminal != null) {
            return;
        }
        long remaining = waiter.deadline - clock.getAsLong();
        if (remaining > 0) {
            waiter.timer = deadlines.schedule(() -> expire(waiter), remaining, TimeUnit.NANOSECONDS);
        } else {
            terminate(waiter, new Reply("timeout", snapshot(List.of(), waiter.scanned, null)));
        }
    }

    private void terminate(Waiter waiter, Reply reply) {
        waiter.terminal = reply;
        waiter.timer.cancel(false);
        waiter.delivery = deliveries.schedule(() -> deliver(waiter), 0, TimeUnit.NANOSECONDS);
    }

    private void deliver(Waiter waiter) {
        synchronized (this) {
            if (waiters.get(waiter.key) != waiter) {
                return;
            }
            remove(waiter);
        }
        waiter.reply.complete(new Completion(waiter.terminal, true));
    }

    private void abandon(Waiter waiter) {
        if (waiter.terminal == null) {
            waiter.terminal = new Reply("cancelled", null);
        }
        remove(waiter);
    }

    private static void completeAbandoned(Waiter waiter) {
        waiter.reply.complete(new Completion(waiter.terminal, false));
    }

    private void remove(Waiter waiter) {
        waiters.remove(waiter.key);
        waiter.timer.cancel(false);
        if (waiter.delivery != null) {
            waiter.delivery.cancel(false);
        }
    }

    private void validateCursor(long cursor, String stream) {
        if ((stream != null && !streamId.equals(stream)) || cursor < 0 || cursor > newest) {
            throw new CursorUnavailable();
        }
    }

    private Page page(long cursor, int limit, Filter filter) {
        long oldest = newest - retained + 1;
        Gap gap = cursor < oldest - 1 ? new Gap(cursor + 1, oldest - 1) : null;
        long next = Math.max(cursor, oldest - 1);
        List<Entry> result = new ArrayList<>();
        while (next < newest && result.size() < limit) {
            Entry entry = ring[index(++next)];
            if (filter.matches(entry)) {
                result.add(entry);
            }
        }
        return snapshot(List.copyOf(result), next, gap);
    }

    private Page snapshot(List<Entry> entries, long cursor, Gap gap) {
        return new Page(streamId, entries, cursor, retained == 0 ? null : newest - retained + 1,
                retained == 0 ? null : newest, gap, cursor < newest);
    }

    private static int index(long sequence) {
        return (int) ((sequence - 1) % CAPACITY);
    }

    static String bounded(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit);
    }

}
