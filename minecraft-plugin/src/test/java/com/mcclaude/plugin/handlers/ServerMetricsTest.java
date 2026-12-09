package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
    void capturesOnlyOnTheScheduledExecutorAndCancelsTimedOutWork() {
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        JsonObject sample = new JsonObject();
        var reply = ServerMetrics.capture(task -> {
            scheduled.set(task);
            return () -> cancelled.set(true);
        }, () -> sample, 3000);
        assertFalse(reply.isDone());
        scheduled.get().run();
        assertSame(sample, reply.join());
        assertFalse(cancelled.get());

        var timeout = ServerMetrics.capture(task -> {
            scheduled.set(task);
            return () -> cancelled.set(true);
        }, () -> fail("Expired snapshot must not sample Bukkit"), 10);
        assertInstanceOf(TimeoutException.class, assertThrows(CompletionException.class, timeout::join).getCause());
        assertTrue(cancelled.get());
        scheduled.get().run();
    }
}
