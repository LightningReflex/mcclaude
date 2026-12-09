package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

final class ServerMetrics {
    static final int TIMEOUT_MS = 5000;
    static final int MAX_RESPONSE_BYTES = 96 * 1024;
    private static final int DEFAULT_WORLDS = 16;
    private static final int MAX_WORLDS = 64;
    private static final int MAX_COLLECTORS = 16;
    private static final int TEXT_LIMIT = 128;
    private static final String[] TPS_WINDOWS = {"one_minute", "five_minutes", "fifteen_minutes"};

    record Query(int worldOffset, int worldLimit) {
        static Query parse(JsonElement payload) {
            if (payload == null) return new Query(0, DEFAULT_WORLDS);
            if (!payload.isJsonObject()) throw new IllegalArgumentException("Expected a metrics options object");
            JsonObject data = payload.getAsJsonObject();
            for (String key : data.keySet()) {
                if (!key.equals("world_offset") && !key.equals("world_limit")) {
                    throw new IllegalArgumentException("Supported options are world_offset and world_limit");
                }
            }
            return new Query(integer(data, "world_offset", 0, 0, Integer.MAX_VALUE),
                    integer(data, "world_limit", DEFAULT_WORLDS, 1, MAX_WORLDS));
        }
    }

    private ServerMetrics() {}

    static CompletableFuture<JsonObject> capture(Function<Runnable, Runnable> schedule, Supplier<JsonObject> sample,
                                                  long timeoutMs) {
        var result = new CompletableFuture<JsonObject>();
        Runnable cancel = schedule.apply(() -> {
            if (result.isDone()) return;
            try {
                result.complete(sample.get());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result.orTimeout(timeoutMs, TimeUnit.MILLISECONDS).whenComplete((value, error) -> {
            if (error != null) cancel.run();
        });
    }

    static JsonObject jvm() {
        JsonObject runtime = new JsonObject();
        runtimeProperty(runtime, "java_version", "java.version");
        runtimeProperty(runtime, "java_vendor", "java.vendor");
        runtimeProperty(runtime, "vm_name", "java.vm.name");
        runtimeProperty(runtime, "vm_version", "java.vm.version");
        runtime.addProperty("available_processors", Runtime.getRuntime().availableProcessors());

        JsonObject heap = new JsonObject();
        var usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        count(heap, "used_bytes", usage.getUsed());
        count(heap, "committed_bytes", usage.getCommitted());
        count(heap, "max_bytes", usage.getMax());

        JsonObject threads = new JsonObject();
        var threadBean = ManagementFactory.getThreadMXBean();
        threads.addProperty("live", threadBean.getThreadCount());
        threads.addProperty("daemon", threadBean.getDaemonThreadCount());
        threads.addProperty("peak", threadBean.getPeakThreadCount());

        var collectors = ManagementFactory.getGarbageCollectorMXBeans();
        List<JsonObject> values = new ArrayList<>();
        for (int i = 0; i < Math.min(collectors.size(), MAX_COLLECTORS); i++) {
            var collector = collectors.get(i);
            JsonObject row = new JsonObject();
            row.addProperty("name", text(collector.getName()));
            count(row, "collection_count", collector.getCollectionCount());
            count(row, "collection_time_ms", collector.getCollectionTime());
            values.add(row);
        }
        JsonObject jvm = new JsonObject();
        jvm.addProperty("uptime_ms", ManagementFactory.getRuntimeMXBean().getUptime());
        jvm.add("runtime", runtime);
        jvm.add("heap", heap);
        jvm.add("threads", threads);
        jvm.add("gc", page(values.size(), collectors.size(), 0, MAX_COLLECTORS, values::get));
        return jvm;
    }

    static JsonObject tick(double[] tps, Double mspt) {
        JsonObject result = new JsonObject();
        JsonObject windows = new JsonObject();
        for (int i = 0; i < TPS_WINDOWS.length; i++) {
            measurement(windows, TPS_WINDOWS[i], tps == null || i >= tps.length ? null : tps[i]);
        }
        result.add("tps", windows);
        measurement(result, "mspt", mspt);
        return result;
    }

    static JsonObject worldPage(int total, Query query, IntFunction<JsonObject> getWorld) {
        int size = Math.min(query.worldLimit(), Math.max(0, total - query.worldOffset()));
        return page(size, total, query.worldOffset(), query.worldLimit(), getWorld);
    }

    static JsonObject boundedResponse(JsonObject result) {
        return result.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_RESPONSE_BYTES
                ? result : ToolResponse.error("metrics_response_too_large", "The metrics snapshot exceeded 96 KiB");
    }

    private static JsonObject page(int size, int total, int offset, int limit, IntFunction<JsonObject> getRow) {
        JsonArray rows = new JsonArray();
        for (int i = 0; i < size; i++) rows.add(getRow.apply(offset + i));
        boolean more = (long) offset + size < total;
        JsonObject result = new JsonObject();
        result.addProperty("total", total);
        result.addProperty("offset", offset);
        result.addProperty("limit", limit);
        result.addProperty("returned", size);
        result.addProperty("truncated", (offset > 0 && total > 0) || more);
        result.addProperty("next_offset", more ? offset + size : null);
        result.add("items", rows);
        return result;
    }

    static String text(String value) {
        if (value == null || value.length() <= TEXT_LIMIT) return value;
        int end = Character.isHighSurrogate(value.charAt(TEXT_LIMIT - 1)) ? TEXT_LIMIT - 1 : TEXT_LIMIT;
        return value.substring(0, end);
    }

    static void count(JsonObject result, String field, long value) {
        if (value < 0) unavailable(result, field, "jvm_undefined");
        else result.addProperty(field, value);
    }

    private static void runtimeProperty(JsonObject result, String field, String property) {
        String value = System.getProperty(property);
        if (value == null) unavailable(result, field, "jvm_undefined");
        else result.addProperty(field, text(value));
    }

    static void paperCount(JsonObject result, String field, Integer value) {
        if (value == null || value < 0) unavailable(result, field, "paper_api_unavailable");
        else result.addProperty(field, value);
    }

    static void unavailable(JsonObject result, String field, String reason) {
        result.add(field, null);
        if (!result.has("unavailable")) result.add("unavailable", new JsonObject());
        result.getAsJsonObject("unavailable").addProperty(field, reason);
    }

    private static void measurement(JsonObject result, String field, Double value) {
        if (value == null) unavailable(result, field, "paper_api_unavailable");
        else if (!Double.isFinite(value) || value < 0) unavailable(result, field, "invalid_sample");
        else result.addProperty(field, value);
    }

    private static int integer(JsonObject data, String field, int fallback, int min, int max) {
        if (!data.has(field)) return fallback;
        JsonElement element = data.get(field);
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            try {
                int value = element.getAsBigDecimal().intValueExact();
                if (value >= min && value <= max) return value;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Use the same validation result for non-integers and out-of-range values.
            }
        }
        throw new IllegalArgumentException(field + " must be an integer from " + min + " to " + max);
    }
}
