package com.mcclaude.plugin.handlers;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
                 String lowercaseMessage, boolean exception, boolean truncated) {
        String legacyLine() {
            if (exception) {
                return message;
            }
            String shortLogger = logger.substring(logger.lastIndexOf('.') + 1);
            return "[" + TIME.format(Instant.ofEpochMilli(timestampMs)) + " " + level
                    + "] [" + shortLogger + "]: " + message;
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
            contains = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        }

        boolean matches(Entry entry) {
            return (level == null || level.equals(entry.level))
                    && (contains == null || entry.lowercaseMessage.contains(contains));
        }
    }

    record Gap(long from, long to) {
        long missed() { return to - from + 1; }
    }

    record Page(List<Entry> entries, long nextCursor, Long oldest, Long newest, Gap gap, boolean hasMore) {}
    record Legacy(List<String> lines, int total) {}
    record Reply(String status, Page page) {}
    static final class CursorUnavailable extends IllegalArgumentException {
        CursorUnavailable() {
            super("Cursor is outside this console stream. Read again from cursor 0.");
        }
    }
    private record Key(Object connection, String requestId) {}

    private static final class Waiter {
        final Key key;
        final String client;
        final long cursor;
        final int limit;
        final Filter filter;
        final CompletableFuture<Reply> reply = new CompletableFuture<>();
        ScheduledFuture<?> timer;
        Page ready;

        Waiter(Key key, String client, long cursor, int limit, Filter filter) {
            this.key = key;
            this.client = client;
            this.cursor = cursor;
            this.limit = limit;
            this.filter = filter;
        }
    }

    final String streamId = UUID.randomUUID().toString();
    private final Entry[] ring = new Entry[CAPACITY];
    private final Set<Object> connections = new HashSet<>();
    private final Map<Key, Waiter> waiters = new HashMap<>();
    private long newest;
    private ScheduledThreadPoolExecutor scheduler;

    synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "McClaude console waits");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
    }

    void stop() {
        List<Waiter> cancelled;
        synchronized (this) {
            connections.clear();
            cancelled = List.copyOf(waiters.values());
            waiters.clear();
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
        }
        cancelled.forEach(waiter -> waiter.reply.complete(new Reply("cancelled", null)));
    }

    synchronized void open(Object connection) {
        if (scheduler != null) {
            connections.add(connection);
        }
    }

    void close(Object connection) {
        List<Waiter> cancelled;
        synchronized (this) {
            connections.remove(connection);
            cancelled = waiters.values().stream().filter(waiter -> waiter.key.connection.equals(connection)).toList();
            cancelled.forEach(this::remove);
        }
        cancelled.forEach(waiter -> waiter.reply.complete(new Reply("cancelled", null)));
    }

    void cancel(Object connection, String requestId) {
        Waiter waiter;
        synchronized (this) {
            waiter = waiters.get(new Key(connection, requestId));
            if (waiter != null) {
                remove(waiter);
            }
        }
        if (waiter != null) {
            waiter.reply.complete(new Reply("cancelled", null));
        }
    }

    synchronized long cursor() {
        return newest;
    }

    synchronized void append(long timestampMs, String level, String logger, String text, boolean exception) {
        if (scheduler == null) {
            return;
        }
        long sequence = ++newest;
        String message = bounded(text, MAX_MESSAGE);
        Entry entry = new Entry(sequence, timestampMs, bounded(level, 32), bounded(logger, 256), message,
                message.toLowerCase(Locale.ROOT), exception, text.length() != message.length());
        ring[index(sequence)] = entry;
        for (Waiter waiter : waiters.values()) {
            if (waiter.ready == null && (waiter.filter.matches(entry) || waiter.cursor < oldest() - 1)) {
                waiter.ready = page(waiter.cursor, waiter.limit, waiter.filter);
                waiter.timer.cancel(false);
                waiter.timer = scheduler.schedule(() -> finish(waiter), 0, TimeUnit.MILLISECONDS);
            }
        }
    }

    synchronized Page tail(long cursor, int limit, Filter filter, String stream) {
        validateCursor(cursor, stream);
        return page(cursor, limit, filter);
    }

    synchronized Legacy legacy(int lines, String filter) {
        int retained = (int) Math.min(newest, CAPACITY);
        int count = Math.clamp(lines, 0, retained);
        String lower = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        List<String> result = page(newest - count, count, Filter.ALL).entries.stream()
                .map(Entry::legacyLine).filter(line -> line.toLowerCase(Locale.ROOT).contains(lower)).toList();
        return new Legacy(result, retained);
    }

    synchronized CompletableFuture<Reply> await(Object connection, String requestId, String client,
                                                 long cursor, int limit, Filter filter, String stream, int timeoutMs) {
        if (!connections.contains(connection)) {
            return CompletableFuture.completedFuture(new Reply("cancelled", null));
        }
        validateCursor(cursor, stream);
        Page page = page(cursor, limit, filter);
        if (!page.entries.isEmpty() || page.gap != null) {
            return CompletableFuture.completedFuture(new Reply("ready", page));
        }
        if (timeoutMs == 0) {
            return CompletableFuture.completedFuture(new Reply("timeout", page));
        }

        Key key = new Key(connection, requestId);
        if (waiters.containsKey(key) || waiters.size() >= MAX_WAITERS
                || waiters.values().stream().filter(waiter -> waiter.client.equals(client)).count() >= MAX_CLIENT_WAITERS) {
            return CompletableFuture.completedFuture(new Reply("busy", null));
        }
        Waiter waiter = new Waiter(key, client, cursor, limit, filter);
        waiters.put(key, waiter);
        waiter.timer = scheduler.schedule(() -> finish(waiter), timeoutMs, TimeUnit.MILLISECONDS);
        return waiter.reply;
    }

    private void finish(Waiter waiter) {
        Reply reply;
        synchronized (this) {
            if (waiters.get(waiter.key) != waiter) {
                return;
            }
            remove(waiter);
            reply = waiter.ready == null
                    ? new Reply("timeout", page(waiter.cursor, waiter.limit, waiter.filter))
                    : new Reply("ready", waiter.ready);
        }
        waiter.reply.complete(reply);
    }

    private void remove(Waiter waiter) {
        waiters.remove(waiter.key);
        waiter.timer.cancel(false);
    }

    private void validateCursor(long cursor, String stream) {
        if ((stream != null && !streamId.equals(stream)) || cursor < 0 || cursor > newest) {
            throw new CursorUnavailable();
        }
    }

    private Page page(long cursor, int limit, Filter filter) {
        long oldest = oldest();
        Gap gap = cursor < oldest - 1 ? new Gap(cursor + 1, oldest - 1) : null;
        long next = Math.max(cursor, oldest - 1);
        List<Entry> result = new ArrayList<>();
        while (next < newest && result.size() < limit) {
            Entry entry = ring[index(++next)];
            if (filter.matches(entry)) {
                result.add(entry);
            }
        }
        return new Page(List.copyOf(result), next, newest == 0 ? null : oldest,
                newest == 0 ? null : newest, gap, next < newest);
    }

    private long oldest() {
        return Math.max(1, newest - CAPACITY + 1);
    }

    private static int index(long sequence) {
        return (int) ((sequence - 1) % CAPACITY);
    }

    private static String bounded(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit);
    }
}
