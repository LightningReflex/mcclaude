package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleOutputTest {
    @Test
    void boundsLegacyAndCommandArraysByEscapedUtf8Bytes() {
        String expensive = "\u2028".repeat(8150);
        List<String> rows = java.util.stream.IntStream.range(0, 500)
                .mapToObj(index -> index + " " + expensive).toList();
        JsonObject legacy = new JsonObject();
        legacy.addProperty("total", 500);
        var legacyLines = ConsoleOutput.legacy(rows, ConsoleOutput.budget(legacy));
        legacy.add("lines", legacyLines.rows());
        assertTrue(legacyLines.truncated());
        assertTrue(legacyLines.rows().get(0).getAsString().contains("omitted"));
        assertTrue(legacyLines.rows().get(legacyLines.rows().size() - 1).getAsString().startsWith("499 "));
        assertBounded(legacy);

        JsonObject command = new JsonObject();
        command.addProperty("command", "test");
        var output = ConsoleOutput.command(String.join("\n", rows), ConsoleOutput.budget(command));
        command.add("output", output.rows());
        command.addProperty("response_truncated", output.truncated());
        assertTrue(output.truncated());
        assertTrue(output.rows().get(output.rows().size() - 1).getAsString().startsWith("499 "));
        assertBounded(command);
    }

    private static void assertBounded(JsonObject result) {
        JsonObject response = new JsonObject();
        response.add("result", result);
        response.add("error", null);
        assertTrue(response.toString().getBytes(StandardCharsets.UTF_8).length + 28 <= ConsoleOutput.RESPONSE_BYTES);
    }
}
