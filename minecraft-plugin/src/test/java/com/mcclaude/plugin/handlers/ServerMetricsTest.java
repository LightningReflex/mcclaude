package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ServerMetricsTest {
    @Test
    void validatesBoundsAndUsesOnlyTheRequestedSlice() {
        assertEquals(new ServerMetrics.Query(0, 16), ServerMetrics.Query.parse(null));
        for (String invalid : List.of("null", "[]", "{\"world_offset\":-1}", "{\"world_limit\":0}",
                "{\"world_limit\":65}", "{\"world_limit\":\"1\"}", "{\"world_limit\":1.5}",
                "{\"world_offset\":2147483648}", "{\"world_limit\":null}", "{\"include_entities\":true}")) {
            assertThrows(IllegalArgumentException.class, () -> ServerMetrics.Query.parse(JsonParser.parseString(invalid)));
        }
        var query = ServerMetrics.Query.parse(JsonParser.parseString("{\"world_offset\":10,\"world_limit\":2}"));
        List<Integer> visited = new ArrayList<>();
        JsonObject page = ServerMetrics.worldPage(90, query, index -> {
            visited.add(index);
            return new JsonObject();
        });
        assertEquals(List.of(10, 11), visited);
        assertEquals(90, page.get("total").getAsInt());
        assertEquals(2, page.get("returned").getAsInt());
        assertEquals(12, page.get("next_offset").getAsInt());
        assertTrue(page.get("truncated").getAsBoolean());
        JsonObject pastEnd = ServerMetrics.worldPage(3, new ServerMetrics.Query(Integer.MAX_VALUE, 64),
                index -> fail("Must not visit worlds past the end"));
        assertEquals(0, pastEnd.get("returned").getAsInt());
        assertTrue(pastEnd.get("next_offset").isJsonNull());
    }

    @Test
    void preservesUnitsAndReportsUnavailability() {
        JsonObject tick = ServerMetrics.tick(new double[]{19.75, Double.NaN}, 2.5);
        assertEquals(2.5, tick.get("mspt").getAsDouble());
        JsonObject tps = tick.getAsJsonObject("tps");
        assertEquals(19.75, tps.get("one_minute").getAsDouble());
        assertTrue(tps.get("five_minutes").isJsonNull());
        assertTrue(tps.get("fifteen_minutes").isJsonNull());
        assertEquals("invalid_sample", tps.getAsJsonObject("unavailable").get("five_minutes").getAsString());
        assertEquals("paper_api_unavailable", tps.getAsJsonObject("unavailable").get("fifteen_minutes").getAsString());
        assertTrue(ServerMetrics.tick(null, null).get("mspt").isJsonNull());

        JsonObject counters = new JsonObject();
        ServerMetrics.count(counters, "collection_time_ms", -1);
        ServerMetrics.paperCount(counters, "loaded_chunks", null);
        assertTrue(counters.get("collection_time_ms").isJsonNull());
        assertEquals("jvm_undefined", counters.getAsJsonObject("unavailable").get("collection_time_ms").getAsString());
        assertTrue(counters.get("loaded_chunks").isJsonNull());
        assertEquals("paper_api_unavailable", counters.getAsJsonObject("unavailable").get("loaded_chunks").getAsString());
        assertEquals(128, ServerMetrics.text("a".repeat(256)).length());
        assertEquals(127, ServerMetrics.text("a".repeat(127) + "😀").length());
    }

    @Test
    void capsResponseBytesIncludingEscapedWorldNames() {
        JsonObject result = new JsonObject();
        result.add("worlds", ServerMetrics.worldPage(100_000, new ServerMetrics.Query(0, 64), index -> {
            JsonObject row = new JsonObject();
            row.addProperty("id", UUID.randomUUID().toString());
            row.addProperty("name", ServerMetrics.text("\0".repeat(256)));
            row.addProperty("environment", "NORMAL");
            row.addProperty("loaded_chunks", Integer.MAX_VALUE);
            row.addProperty("players", Integer.MAX_VALUE);
            ServerMetrics.unavailable(row, "entities", "no_bounded_entity_count_api");
            return row;
        }));
        result.add("jvm", ServerMetrics.jvm());
        assertEquals(64, result.getAsJsonObject("worlds").getAsJsonArray("items").size());
        assertSame(result, ServerMetrics.boundedResponse(result));
        result.addProperty("oversize", "a".repeat(ServerMetrics.MAX_RESPONSE_BYTES));
        var error = ServerMetrics.boundedResponse(result);
        assertEquals("metrics_response_too_large", error.getAsJsonObject("error").get("code").getAsString());
    }

    @Test
    void collectsJvmCountersWithoutEnumeratingThreads() {
        JsonObject jvm = ServerMetrics.jvm();
        assertTrue(jvm.get("uptime_ms").getAsLong() >= 0);
        var heap = jvm.getAsJsonObject("heap");
        assertTrue(heap.get("committed_bytes").getAsLong() >= heap.get("used_bytes").getAsLong());
        assertFalse(heap.get("max_bytes").isJsonNull());
        var threads = jvm.getAsJsonObject("threads");
        assertTrue(threads.get("live").getAsInt() > 0);
        assertTrue(threads.get("daemon").getAsInt() >= 0);
        assertTrue(threads.get("peak").getAsInt() >= threads.get("live").getAsInt());
        var gc = jvm.getAsJsonObject("gc");
        assertTrue(gc.get("returned").getAsInt() <= 16);
        for (var collector : gc.getAsJsonArray("items")) {
            JsonObject row = collector.getAsJsonObject();
            assertTrue(row.has("name") && row.has("collection_count") && row.has("collection_time_ms"));
        }
    }

    @Test
    void capturesOnlyOnTheScheduledExecutorAndCancelsTimedOutWork() throws Exception {
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        JsonObject sample = new JsonObject();
        Object socket = new Object();
        var requests = new MetricsRequests(1, 2000);
        var reply = new CompletableFuture<JsonObject>();
        assertTrue(requests.start(socket, "ok", () -> true, task -> {
            scheduled.set(task);
            return () -> cancelled.set(true);
        }, () -> () -> sample, (value, error) -> reply.complete(value)));
        assertFalse(reply.isDone());
        scheduled.get().run();
        assertSame(sample, reply.join());
        assertFalse(cancelled.get());

        var timeouts = new MetricsRequests(1, 200);
        var timeout = new CompletableFuture<Throwable>();
        assertTrue(timeouts.start(socket, "timeout", () -> true, task -> {
            scheduled.set(task);
            return () -> cancelled.set(true);
        }, () -> () -> fail("Expired snapshot must not sample Bukkit"), (value, error) -> timeout.complete(error)));
        assertInstanceOf(TimeoutException.class, timeout.get(2, TimeUnit.SECONDS));
        assertTrue(cancelled.get());
        assertFalse(timeouts.cancel(socket, "timeout"));
        scheduled.get().run();
    }

    @Test
    void requestsReleaseAllFourSlotsForCancellationAndRetirement() {
        var requests = new MetricsRequests(4, 10_000);
        Object first = new Object();
        Object second = new Object();
        List<Runnable> queued = new ArrayList<>();
        List<String> cancelled = new ArrayList<>();
        for (int wave = 0; wave < 2; wave++) {
            Object socket = wave == 0 ? first : second;
            for (int i = 0; i < 4; i++) {
                String id = "metric-" + i;
                assertTrue(requests.start(socket, id, () -> true, task -> {
                    queued.add(task);
                    return () -> cancelled.add(id);
                }, () -> () -> fail("Cancelled work must never sample Bukkit"), (value, error) -> fail("Cancelled RPC replied")));
            }
            assertFalse(requests.start(socket, "fifth", () -> true, task -> fail("Admitted five metrics captures"),
                    () -> fail("Busy requests must not sample JVM counters"), (value, error) -> fail("Rejected RPC completed")));
            if (wave == 0) {
                for (int i = 0; i < 4; i++) {
                    assertTrue(requests.cancel(first, "metric-" + i));
                    assertFalse(requests.cancel(first, "metric-" + i));
                }
            } else {
                List<String> discarded = new ArrayList<>();
                requests.retire(second, discarded::add);
                assertEquals(4, discarded.size());
            }
            assertEquals((wave + 1) * 4, cancelled.size());
        }
        queued.forEach(Runnable::run);
    }

    @Test
    void cancellationBeforeSchedulerReturnsStillCancelsTheTask() {
        var requests = new MetricsRequests(1, 10_000);
        Object connection = new Object();
        AtomicBoolean cancelled = new AtomicBoolean();
        assertTrue(requests.start(connection, "racy", () -> true, task -> {
            assertTrue(requests.cancel(connection, "racy"));
            task.run();
            return () -> cancelled.set(true);
        }, () -> () -> fail("Cancelled work was sampled"), (value, error) -> fail("Cancelled RPC replied")));
        assertTrue(cancelled.get());
        assertFalse(requests.cancel(connection, "racy"));
    }

    @Test
    void timeoutWhileSchedulerIsReturningItsHandleCancelsExactlyOnce() throws Exception {
        var requests = new MetricsRequests(1, 500);
        Object connection = new Object();
        var entered = new CountDownLatch(1);
        var attach = new CountDownLatch(1);
        var completion = new CompletableFuture<Throwable>();
        var task = new AtomicReference<Runnable>();
        var cancellations = new AtomicInteger();
        var samples = new AtomicInteger();
        var admission = CompletableFuture.supplyAsync(() -> requests.start(connection, "late", () -> true, queued -> {
            task.set(queued);
            entered.countDown();
            await(attach);
            return cancellations::incrementAndGet;
        }, () -> () -> {
            samples.incrementAndGet();
            return new JsonObject();
        }, (value, error) -> completion.complete(error)));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, completion.get(2, TimeUnit.SECONDS));
            assertFalse(requests.cancel(connection, "late"));
            assertTrue(requests.start(connection, "reused", () -> true, runnable -> {
                runnable.run();
                return () -> {};
            }, () -> JsonObject::new, (value, error) -> {}));
        } finally {
            attach.countDown();
        }
        assertTrue(admission.get(2, TimeUnit.SECONDS));
        task.get().run();
        assertEquals(1, cancellations.get());
        assertEquals(0, samples.get());
    }

    @Test
    void successfulCompletionBeforeAttachmentLeavesNoCancellationHandle() {
        Object connection = new Object();
        var requests = new MetricsRequests(1, 1000);
        var cancellations = new AtomicInteger();
        var replies = new AtomicInteger();
        assertTrue(requests.start(connection, "early", () -> true, runnable -> {
            runnable.run();
            return cancellations::incrementAndGet;
        }, () -> JsonObject::new, (value, error) -> {
            if (value != null && error == null) replies.incrementAndGet();
        }));
        requests.retire(connection, id -> fail("Completed request was retired twice"));
        assertEquals(1, replies.get());
        assertEquals(0, cancellations.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) fail("Scheduler attachment gate timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
