package com.mcclaude.plugin;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Request;
import okhttp3.WebSocket;
import okio.ByteString;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RpcFramesTest {
    private final CryptoUtil crypto = new CryptoUtil("disposable-fixture");

    @Test
    void plaintextAndEncryptedTreesBothIncludeNulls() {
        JsonObject page = new JsonObject();
        page.add("gap", JsonNull.INSTANCE);
        page.add("oldest_sequence", JsonNull.INSTANCE);
        Socket text = new Socket();
        Socket encrypted = new Socket();
        assertEquals(RpcFrames.Outcome.SENT, RpcFrames.send(text, "id", page.deepCopy(), null));
        assertEquals(RpcFrames.Outcome.SENT, RpcFrames.send(encrypted, "id", page.deepCopy(), crypto));
        JsonObject plain = JsonParser.parseString((String) text.frames.getFirst()).getAsJsonObject();
        assertEquals("id", plain.remove("id").getAsString());
        assertEquals(page, plain);
        assertEquals(page, decrypt(encrypted));
    }

    @Test
    void pressureUsesReservedSpaceForFailureWithoutClosingOrRetrying() {
        Socket socket = new Socket();
        socket.queued = RpcFrames.NORMAL_QUEUE_BYTES - 20;
        JsonObject response = new JsonObject();
        response.addProperty("result", "some command output");
        assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(socket, "id", response, crypto));
        assertTrue(decrypt(socket).get("error").getAsString().contains("operation may have run"));
        assertEquals(3, socket.frames.size());
        socket.frames.clear();
        socket.queued = RpcFrames.EMERGENCY_QUEUE_BYTES;
        assertEquals(RpcFrames.Outcome.REJECTED, RpcFrames.send(socket, "id", response, crypto));
        assertTrue(socket.frames.isEmpty());
        assertFalse(socket.closed);
    }

    @Test
    void stopsEnqueueAfterARejectedBinaryFrame() {
        Socket socket = new Socket();
        socket.rejectBinary = true;
        assertEquals(RpcFrames.Outcome.REJECTED, RpcFrames.send(socket, "id", new JsonObject(), crypto));
        assertEquals(1, socket.frames.size());
        assertFalse(socket.closed);
    }

    @Test
    void encodingUsesTheRemainingUtf8BudgetForLongStrings() {
        Socket socket = new Socket();
        socket.queued = RpcFrames.NORMAL_QUEUE_BYTES - 2500;
        JsonObject response = new JsonObject();
        response.addProperty("result", "日".repeat(1500));
        assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(socket, "id", response, crypto));
        assertTrue(decrypt(socket).has("error"));
        socket.frames.clear();
        response.addProperty("result", "x".repeat(1 << 20));
        assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(socket, "id", response, crypto));
        assertTrue(decrypt(socket).has("error"));
    }

    private JsonObject decrypt(Socket socket) {
        byte[] raw = ((ByteString) socket.frames.get(1)).toByteArray();
        return JsonParser.parseString(new String(crypto.decryptRaw(raw), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static final class Socket implements WebSocket {
        final List<Object> frames = new ArrayList<>();
        long queued;
        boolean rejectBinary;
        boolean closed;

        @Override public Request request() { throw new UnsupportedOperationException(); }
        @Override public long queueSize() { return queued; }
        @Override public boolean send(String text) { frames.add(text); return true; }
        @Override public boolean send(ByteString data) {
            if (rejectBinary) return false;
            frames.add(data);
            return true;
        }
        @Override public boolean close(int code, String reason) { closed = true; return true; }
        @Override public void cancel() { closed = true; }
    }
}
