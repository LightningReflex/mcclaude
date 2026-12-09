package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.WebSocketClient;
import okhttp3.WebSocket;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;

import java.util.List;
import java.util.Set;

public class ConsoleHandler {
    private static final Set<String> TAIL_OPTIONS = Set.of("cursor", "stream_id", "limit", "contains", "level");
    private static final Set<String> WAIT_OPTIONS =
            Set.of("cursor", "stream_id", "limit", "contains", "level", "timeout_ms", "client_id");
    private record Options(long cursor, int limit, ConsoleBuffer.Filter filter, String stream) {}

    private final McClaudePlugin plugin;
    private final ConsoleBuffer buffer = new ConsoleBuffer();
    private volatile McClaudeAppender appender;

    public ConsoleHandler(McClaudePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        if (appender != null) {
            return;
        }
        buffer.start();
        McClaudeAppender capture = new McClaudeAppender();
        capture.start();
        appender = capture;
        ((Logger) LogManager.getRootLogger()).addAppender(capture);
        plugin.getLogger().info("Console capture started.");
    }

    public void shutdown() {
        McClaudeAppender capture = appender;
        appender = null;
        if (capture != null) {
            ((Logger) LogManager.getRootLogger()).removeAppender(capture);
            capture.stop();
        }
        buffer.stop();
    }

    public void openConnection(WebSocket connection) {
        buffer.open(connection);
    }

    public void closeConnection(WebSocket connection) {
        buffer.close(connection);
    }

    public void cancelWait(WebSocket connection, String requestId) {
        buffer.cancel(connection, requestId);
    }

    public void handleConsoleRead(String id, JsonObject data, WebSocketClient client) {
        int lines = data.has("lines") ? data.get("lines").getAsInt() : 50;
        String filter = data.has("filter") ? data.get("filter").getAsString() : null;
        ConsoleBuffer.Legacy legacy = buffer.legacy(lines, filter);
        JsonArray output = new JsonArray();
        legacy.lines().forEach(output::add);
        JsonObject result = new JsonObject();
        result.add("lines", output);
        result.addProperty("total", legacy.total());
        client.sendResult(id, result);
    }

    public void handleTail(String id, JsonObject data, WebSocketClient client, WebSocket connection) {
        try {
            Options options = options(data, TAIL_OPTIONS);
            ConsoleBuffer.Page page = buffer.tail(options.cursor, options.limit, options.filter, options.stream);
            client.sendResultFor(connection, id, result(new ConsoleBuffer.Reply("ready", page)));
        } catch (IllegalArgumentException e) {
            client.sendResultFor(connection, id, invalid(e));
        }
    }

    public void handleWait(String id, JsonObject data, WebSocketClient client, WebSocket connection) {
        try {
            Options options = options(data, WAIT_OPTIONS);
            int timeout = (int) number(data, "timeout_ms", 10_000, 0, ConsoleBuffer.MAX_WAIT_MS);
            String clientId = string(data, "client_id", 64);
            buffer.await(connection, id, clientId == null ? "" : clientId, options.cursor,
                    options.limit, options.filter, options.stream, timeout)
                    .thenAccept(reply -> client.sendResultFor(connection, id, result(reply)));
        } catch (IllegalArgumentException e) {
            client.sendResultFor(connection, id, invalid(e));
        }
    }

    private static Options options(JsonObject data, Set<String> allowed) {
        if (!allowed.containsAll(data.keySet())) {
            throw new IllegalArgumentException("Unknown console option. Use contains for a literal substring.");
        }
        return new Options(number(data, "cursor", 0, 0, ConsoleBuffer.MAX_CURSOR),
                (int) number(data, "limit", 50, 1, ConsoleBuffer.MAX_LIMIT),
                new ConsoleBuffer.Filter(string(data, "contains", ConsoleBuffer.MAX_FILTER), string(data, "level", 5)),
                string(data, "stream_id", 36));
    }

    private static long number(JsonObject data, String name, long fallback, long min, long max) {
        JsonElement element = data.get(name);
        if (element == null) {
            return fallback;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            try {
                long value = element.getAsBigDecimal().longValueExact();
                if (value >= min && value <= max) {
                    return value;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // A fractional or out-of-range value is invalid.
            }
        }
        throw new IllegalArgumentException(name + " must be an integer from " + min + " to " + max);
    }

    private static String string(JsonObject data, String name, int max) {
        JsonElement element = data.get(name);
        if (element == null) {
            return null;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            String value = element.getAsString();
            if (!value.isEmpty() && value.length() <= max) {
                return value;
            }
        }
        throw new IllegalArgumentException(name + " must be a string with 1–" + max + " characters");
    }

    private JsonObject invalid(IllegalArgumentException e) {
        return error(e instanceof ConsoleBuffer.CursorUnavailable ? "console_cursor_unavailable" : "console_invalid_options",
                e.getMessage());
    }

    private JsonObject result(ConsoleBuffer.Reply reply) {
        if (reply.page() == null) {
            return reply.status().equals("busy")
                    ? error("console_wait_limit", "Too many concurrent console waits")
                    : error("console_wait_cancelled", "The console wait was cancelled");
        }
        ConsoleBuffer.Page page = reply.page();
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("status", reply.status());
        result.addProperty("stream_id", buffer.streamId);
        result.addProperty("next_cursor", page.nextCursor());
        result.addProperty("oldest_sequence", page.oldest());
        result.addProperty("newest_sequence", page.newest());
        result.addProperty("has_more", page.hasMore());
        result.add("gap", gap(page.gap()));
        JsonArray entries = new JsonArray();
        for (ConsoleBuffer.Entry entry : page.entries()) {
            JsonObject row = new JsonObject();
            row.addProperty("sequence", entry.sequence());
            row.addProperty("timestamp_ms", entry.timestampMs());
            row.addProperty("level", entry.level());
            row.addProperty("logger", entry.logger());
            row.addProperty("message", entry.message());
            row.addProperty("kind", entry.exception() ? "exception" : "message");
            row.addProperty("text_truncated", entry.truncated());
            entries.add(row);
        }
        result.add("entries", entries);
        return result;
    }

    private JsonObject error(String code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.addProperty("stream_id", buffer.streamId);
        result.add("error", error);
        return result;
    }

    public long cursor() {
        return buffer.cursor();
    }

    public List<String> getLogsSince(long cursor) {
        return buffer.tail(cursor, ConsoleBuffer.CAPACITY, ConsoleBuffer.Filter.ALL, null)
                .entries().stream().map(ConsoleBuffer.Entry::legacyLine).toList();
    }

    record CommandWindow(List<String> lines, JsonObject range) {}

    CommandWindow commandWindow(long start) {
        ConsoleBuffer.Page page = buffer.tail(start, ConsoleBuffer.CAPACITY, ConsoleBuffer.Filter.ALL, null);
        JsonObject range = new JsonObject();
        range.addProperty("stream_id", buffer.streamId);
        range.addProperty("start_cursor", start);
        range.addProperty("end_cursor", page.nextCursor());
        range.add("gap", gap(page.gap()));
        return new CommandWindow(page.entries().stream().map(ConsoleBuffer.Entry::legacyLine).toList(), range);
    }

    private static JsonElement gap(ConsoleBuffer.Gap gap) {
        if (gap == null) {
            return JsonNull.INSTANCE;
        }
        JsonObject result = new JsonObject();
        result.addProperty("from_sequence", gap.from());
        result.addProperty("to_sequence", gap.to());
        result.addProperty("missed", gap.missed());
        return result;
    }

    private class McClaudeAppender extends AbstractAppender {
        McClaudeAppender() {
            super("McClaudeConsoleAppender", null, PatternLayout.createDefaultLayout(), true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            if (appender != this) {
                return;
            }
            try {
                String logger = event.getLoggerName() == null ? "Server" : event.getLoggerName();
                String level = event.getLevel().name();
                buffer.append(event.getTimeMillis(), level, logger, event.getMessage().getFormattedMessage(), false);
                if (event.getThrown() != null) {
                    buffer.append(event.getTimeMillis(), level, logger, event.getThrown().toString(), true);
                }
            } catch (Exception ignored) {
                // Console observation must not break server logging.
            }
        }
    }
}
