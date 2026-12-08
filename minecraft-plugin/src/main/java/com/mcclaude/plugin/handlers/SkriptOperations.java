package com.mcclaude.plugin.handlers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/** Allows one active inventory or mutation. Busy callers receive an immediate result. */
final class SkriptOperations {
    private final Executor executor;
    private String active;

    SkriptOperations(Executor executor) {
        this.executor = executor;
    }

    synchronized String active() {
        return active;
    }

    synchronized <T> CompletableFuture<T> submit(String name, Supplier<CompletableFuture<T>> operation,
                                                   Function<String, T> busy) {
        if (active != null) {
            return CompletableFuture.completedFuture(busy.apply(active));
        }
        active = name;
        try {
            return CompletableFuture.completedFuture(null)
                    .thenComposeAsync(ignored -> operation.get(), executor)
                    .whenComplete((result, error) -> clear());
        } catch (RuntimeException e) {
            clear();
            return CompletableFuture.failedFuture(e);
        }
    }

    private synchronized void clear() {
        active = null;
    }
}
