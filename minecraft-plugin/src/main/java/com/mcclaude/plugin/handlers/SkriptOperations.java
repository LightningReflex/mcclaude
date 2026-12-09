package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** Separate the caller's deadline from the native operation's exclusive lifetime. */
final class SkriptOperations {
    static final class Attempt {
        private volatile Supplier<JsonObject> pending;
        private Runnable onPause;
        private boolean paused;
        private volatile boolean retired;

        void pendingResult(Supplier<JsonObject> result) {
            pending = result;
        }

        JsonObject pendingResult() {
            Supplier<JsonObject> result = pending;
            return result == null ? null : result.get();
        }

        synchronized void onPause(Runnable handler) {
            if (paused) {
                handler.run();
            } else {
                onPause = handler;
            }
        }

        synchronized void pause() {
            paused = true;
            if (onPause != null) {
                onPause.run();
                onPause = null;
            }
        }

        void retire() {
            retired = true;
            pause();
        }

        boolean retired() {
            return retired;
        }
    }

    record Deadline(Attempt attempt, boolean started, boolean disabled) {}

    private static final class Call<T> {
        final String name;
        final Attempt attempt = new Attempt();
        final CompletableFuture<T> response = new CompletableFuture<>();
        final CompletableFuture<Void> alarm = new CompletableFuture<>();
        final Function<Deadline, T> expired;
        CompletableFuture<Void> expiry;
        boolean started;
        boolean overdue;

        Call(String name, Function<Deadline, T> expired) {
            this.name = name;
            this.expired = expired;
        }

        void cancelDeadline() {
            expiry.cancel(false);
            alarm.cancel(false);
        }
    }

    private final Executor executor;
    private final long timeoutMillis;
    private Call<?> active;
    private boolean closed;

    SkriptOperations(Executor executor) {
        this(executor, Duration.ofSeconds(20));
    }

    SkriptOperations(Executor executor, Duration timeout) {
        this.executor = executor;
        timeoutMillis = timeout.toMillis();
    }

    synchronized String active() {
        return active == null ? null : active.name;
    }

    synchronized boolean overdue() {
        return active != null && active.overdue;
    }

    <T> CompletableFuture<T> submit(String name, Function<Attempt, CompletableFuture<T>> operation,
                                    Function<String, T> busy, Function<Deadline, T> expired) {
        Call<T> call;
        synchronized (this) {
            if (closed) {
                return CompletableFuture.failedFuture(new CancellationException("McClaude is disabled"));
            }
            if (active != null) {
                return CompletableFuture.completedFuture(busy.apply(active.name));
            }
            call = new Call<>(name, expired);
            active = call;
            call.expiry = call.alarm.thenRun(() -> expire(call));
            call.alarm.completeOnTimeout(null, timeoutMillis, TimeUnit.MILLISECONDS);
        }
        try {
            executor.execute(() -> start(call, operation));
        } catch (RuntimeException e) {
            done(call, null, e);
        }
        return call.response;
    }

    void shutdown() {
        Call<?> call;
        synchronized (this) {
            closed = true;
            call = active;
            active = null;
            if (call == null) {
                return;
            }
            call.cancelDeadline();
        }
        settleDisabled(call);
    }

    private static <T> void settleDisabled(Call<T> call) {
        call.attempt.retire();
        call.response.complete(call.expired.apply(new Deadline(call.attempt, call.started, true)));
    }

    private <T> void start(Call<T> call, Function<Attempt, CompletableFuture<T>> operation) {
        synchronized (this) {
            if (active != call) {
                return;
            }
            call.started = true;
        }
        try {
            operation.apply(call.attempt).whenComplete((result, error) -> done(call, result, error));
        } catch (RuntimeException | LinkageError e) {
            done(call, null, e);
        }
    }

    private synchronized <T> void expire(Call<T> call) {
        if (active != call) {
            return;
        }
        if (call.started) {
            call.overdue = true;
        } else {
            active = null;
        }
        call.response.complete(call.expired.apply(new Deadline(call.attempt, call.started, false)));
    }

    private <T> void done(Call<T> call, T result, Throwable error) {
        synchronized (this) {
            if (active != call) {
                return;
            }
            active = null;
            call.cancelDeadline();
        }
        if (error == null) {
            call.response.complete(result);
        } else {
            call.response.completeExceptionally(error);
        }
    }
}
