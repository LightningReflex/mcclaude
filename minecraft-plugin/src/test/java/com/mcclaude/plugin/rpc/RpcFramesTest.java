package com.mcclaude.plugin.rpc;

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
        JsonObject failure = decrypt(socket);
        assertEquals("rpc_response_too_large", failure.get("error_code").getAsString());
        assertTrue(failure.get("error").getAsString().contains("operation may have run"));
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
        for (String text : List.of("日".repeat(1500), "x".repeat(1 << 20), "\n".repeat(1 << 20),
                "YWJjZA+/".repeat(1 << 17) + "==")) {
            JsonObject response = new JsonObject();
            response.addProperty("result", text);
            assertFalse(RpcFrames.fitsJson(response, 2500));
            assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(socket, "id", response, crypto));
            JsonObject failure = decrypt(socket);
            assertEquals("rpc_response_too_large", failure.get("error_code").getAsString());
            assertTrue(failure.get("result").isJsonNull());
            socket.frames.clear();
        }
    }

    @Test
    void preflightMatchesEscapedAndMultibyteJsonAtTheExactQueueBoundary() {
        JsonObject response = new JsonObject();
        response.addProperty("key\"\u2029", "<foo>日🌎\u2028\n\t\0\\");
        response.add("values", JsonParser.parseString("[1e-27,false,null,{\"x\":[true,0]}]"));
        int bytes = response.toString().getBytes(StandardCharsets.UTF_8).length;
        assertTrue(RpcFrames.fitsJson(response, bytes));
        assertFalse(RpcFrames.fitsJson(response, bytes - 1));

        Socket clean = new Socket();
        assertEquals(RpcFrames.Outcome.SENT, RpcFrames.send(clean, "id", response, crypto));
        long framedBytes = clean.frames.stream().mapToLong(frame -> frame instanceof ByteString binary
                ? binary.size() : ((String) frame).getBytes(StandardCharsets.UTF_8).length).sum();
        Socket packed = new Socket();
        packed.queued = RpcFrames.NORMAL_QUEUE_BYTES - framedBytes;
        assertEquals(RpcFrames.Outcome.SENT, RpcFrames.send(packed, "id", response, crypto));
        assertEquals(response, decrypt(packed));
        packed.frames.clear();
        packed.queued++;
        assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(packed, "id", response, crypto));
        assertEquals("rpc_response_too_large", decrypt(packed).get("error_code").getAsString());
    }

    @Test
    void malformedTextReturnsAnErrorWithoutSubstitutingCharacters() {
        Socket socket = new Socket();
        JsonObject response = new JsonObject();
        response.addProperty("result", "exact" + (char) 0xD800 + "value");
        assertEquals(RpcFrames.Outcome.LIMITED, RpcFrames.send(socket, "id", response, crypto));
        JsonObject failure = decrypt(socket);
        assertTrue(failure.get("result").isJsonNull());
        assertEquals("rpc_response_encoding_invalid", failure.get("error_code").getAsString());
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
