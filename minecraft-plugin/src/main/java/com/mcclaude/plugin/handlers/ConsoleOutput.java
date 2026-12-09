package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;

final class ConsoleOutput {
    static final int RESPONSE_BYTES = 512 * 1024;
    private static final int ENVELOPE_RESERVE = 512;
    private static final String OMITTED = "[McClaude: earlier console lines omitted to fit response]";

    record Lines(JsonArray rows, boolean truncated) {}

    private ConsoleOutput() {}

    static int budget(JsonObject metadata) {
        return RESPONSE_BYTES - ENVELOPE_RESERVE - bytes(metadata);
    }

    static int rowBytes(JsonElement row) {
        return bytes(row) + 1;
    }

    private static int bytes(JsonElement json) {
        return json.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    static Lines legacy(List<String> lines, int remaining) {
        var chosen = new ArrayDeque<JsonPrimitive>();
        var marker = new JsonPrimitive(OMITTED);
        remaining -= rowBytes(marker);
        for (int i = lines.size() - 1; i >= 0; i--) {
            JsonPrimitive row = new JsonPrimitive(lines.get(i));
            remaining -= rowBytes(row);
            if (remaining < 0) {
                chosen.addFirst(marker);
                return new Lines(array(chosen), true);
            }
            chosen.addFirst(row);
        }
        return new Lines(array(chosen), false);
    }

    static Lines command(String output, int remaining) {
        var chosen = new ArrayDeque<JsonPrimitive>();
        // Build the newest suffix without allocating a string array for every newline.
        int end = output.length();
        while (end > 0 && output.charAt(end - 1) == '\n') {
            end--;
        }
        while (end > 0) {
            int previous = output.lastIndexOf('\n', end - 1);
            JsonPrimitive row = new JsonPrimitive(output.substring(previous + 1, end));
            remaining -= rowBytes(row);
            if (remaining < 0) {
                return new Lines(array(chosen), true);
            }
            chosen.addFirst(row);
            if (previous == 0) {
                if (remaining < 3) {
                    return new Lines(array(chosen), true);
                }
                chosen.addFirst(new JsonPrimitive(""));
            }
            end = previous;
        }
        return new Lines(array(chosen), false);
    }

    private static JsonArray array(ArrayDeque<JsonPrimitive> rows) {
        JsonArray array = new JsonArray(rows.size());
        rows.forEach(array::add);
        return array;
    }
}
