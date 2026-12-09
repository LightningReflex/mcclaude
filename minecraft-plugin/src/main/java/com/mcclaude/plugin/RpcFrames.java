package com.mcclaude.plugin;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import okhttp3.WebSocket;
import okio.ByteString;

import java.nio.charset.StandardCharsets;

/** Callers serialize all enqueue operations on the same connection. */
final class RpcFrames {
    static final long NORMAL_QUEUE_BYTES = 14L * 1024 * 1024;
    static final long EMERGENCY_QUEUE_BYTES = 15L * 1024 * 1024;
    private static final int GCM_OVERHEAD = 12 + 16;

    enum Outcome { SENT, LIMITED, REJECTED }

    private RpcFrames() {}

    static Outcome send(WebSocket socket, String id, JsonObject response, CryptoUtil crypto) {
        boolean encrypted = crypto != null;
        if (!encrypted) {
            response.addProperty("id", id);
        }
        String start = encrypted ? marker(id, "start") : "";
        String end = encrypted ? marker(id, "end") : "";
        int framing = utf8(start) + utf8(end) + (encrypted ? GCM_OVERHEAD : 0);
        String json = response.toString();
        byte[] plaintext = json.getBytes(StandardCharsets.UTF_8);
        boolean limited = !fits(socket.queueSize(), (long) framing + plaintext.length, NORMAL_QUEUE_BYTES);
        if (limited) {
            JsonObject failure = new JsonObject();
            failure.add("result", JsonNull.INSTANCE);
            failure.addProperty("error", "Response could not fit the connection budget after request handling. "
                    + "The operation may have run. Verify its state before repeating it.");
            if (!encrypted) {
                failure.addProperty("id", id);
            }
            json = failure.toString();
            plaintext = json.getBytes(StandardCharsets.UTF_8);
            if (!fits(socket.queueSize(), (long) framing + plaintext.length, EMERGENCY_QUEUE_BYTES)) {
                return Outcome.REJECTED;
            }
        }

        boolean accepted;
        if (encrypted) {
            byte[] body = crypto.encryptRaw(plaintext);
            accepted = socket.send(start) && socket.send(ByteString.of(body)) && socket.send(end);
        } else {
            accepted = socket.send(json);
        }
        return !accepted ? Outcome.REJECTED : limited ? Outcome.LIMITED : Outcome.SENT;
    }

    private static String marker(String id, String stage) {
        JsonObject marker = new JsonObject();
        marker.addProperty("id", id);
        marker.addProperty("stream", stage);
        return marker.toString();
    }

    private static boolean fits(long queued, long bytes, long limit) {
        return bytes <= limit && queued <= limit - bytes;
    }

    private static int utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
