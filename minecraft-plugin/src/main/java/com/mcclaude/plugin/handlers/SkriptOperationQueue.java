package com.mcclaude.plugin.handlers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

final class SkriptOperationQueue {
    private final Executor executor;
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

    SkriptOperationQueue(Executor executor) {
        this.executor = executor;
    }

    synchronized <T> CompletableFuture<T> submit(Supplier<CompletableFuture<T>> operation) {
        CompletableFuture<T> result = tail.thenComposeAsync(ignored -> operation.get(), executor);
        tail = result.handle((value, error) -> null);
        return result;
    }
}
