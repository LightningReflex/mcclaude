package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** The pending map is also the concurrency limit. Only the winning completion removes a request. */
final class MetricsRequests {
    private record Key(Object connection, String id) {}

    private static final class Capture {
        final CompletableFuture<JsonObject> result = new CompletableFuture<>();
        private Runnable cancelTask;
        private boolean retired;
        private boolean cancelOnAttach;

        void attach(Runnable cancel) {
            synchronized (this) {
                if (!retired) {
                    cancelTask = cancel;
                    return;
                }
                if (!cancelOnAttach) return;
            }
            cancel.run();
        }

        void retireTask(Throwable failure) {
            Runnable cancel;
            synchronized (this) {
                retired = true;
                cancelOnAttach = failure != null;
                cancel = cancelOnAttach ? cancelTask : null;
                cancelTask = null;
            }
            if (cancel != null) cancel.run();
        }
    }

    private final Map<Key, Capture> pending = new HashMap<>();
    private final int limit;
    private final long timeoutMs;

    MetricsRequests(int limit, long timeoutMs) {
        this.limit = limit;
        this.timeoutMs = timeoutMs;
    }

    boolean start(Object connection, String id, BooleanSupplier current,
                  Function<Runnable, Runnable> schedule, Supplier<Supplier<JsonObject>> prepare,
                  BiConsumer<JsonObject, Throwable> complete) {
        Key key = new Key(connection, id);
        Capture capture = new Capture();
        synchronized (pending) {
            if (!current.getAsBoolean() || pending.size() >= limit || pending.putIfAbsent(key, capture) != null) return false;
        }
        capture.result.orTimeout(timeoutMs, TimeUnit.MILLISECONDS).whenComplete((result, failure) -> {
            try {
                capture.retireTask(failure);
            } finally {
                synchronized (pending) {
                    pending.remove(key, capture);
                }
                if (!(failure instanceof CancellationException)) complete.accept(result, failure);
            }
        });
        if (!capture.result.isDone()) {
            try {
                Supplier<JsonObject> sample = prepare.get();
                if (!capture.result.isDone()) {
                    capture.attach(schedule.apply(() -> {
                        if (capture.result.isDone()) return;
                        try {
                            capture.result.complete(sample.get());
                        } catch (RuntimeException e) {
                            capture.result.completeExceptionally(e);
                        }
                    }));
                }
            } catch (RuntimeException e) {
                capture.result.completeExceptionally(e);
            }
        }
        return true;
    }

    boolean cancel(Object connection, String id) {
        Capture capture;
        synchronized (pending) {
            capture = pending.get(new Key(connection, id));
        }
        return capture != null && capture.result.cancel(false);
    }

    void retire(Object connection, Consumer<String> discard) {
        // Take a copy so completing requests never calls back under the map lock.
        var matches = new ArrayList<Map.Entry<Key, Capture>>();
        synchronized (pending) {
            pending.forEach((key, capture) -> {
                if (key.connection() == connection) matches.add(Map.entry(key, capture));
            });
        }
        for (var entry : matches) {
            if (entry.getValue().result.cancel(false)) discard.accept(entry.getKey().id());
        }
    }
}
