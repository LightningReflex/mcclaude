package com.mcclaude.plugin;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonIOException;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonWriter;
import okhttp3.WebSocket;
import okio.ByteString;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/** Callers serialize all enqueue operations on the same connection. */
final class RpcFrames {
    static final long NORMAL_QUEUE_BYTES = 14L * 1024 * 1024;
    static final long EMERGENCY_QUEUE_BYTES = 15L * 1024 * 1024;
    private static final int GCM_OVERHEAD = 12 + 16;
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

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
        byte[] plaintext = encode(response, NORMAL_QUEUE_BYTES - socket.queueSize() - framing);
        boolean limited = plaintext == null;
        if (limited) {
            JsonObject failure = new JsonObject();
            failure.add("result", JsonNull.INSTANCE);
            failure.addProperty("error", "Response could not fit the connection budget after request handling. "
                    + "The operation may have run. Verify its state before repeating it.");
            if (!encrypted) {
                failure.addProperty("id", id);
            }
            plaintext = encode(failure, EMERGENCY_QUEUE_BYTES - socket.queueSize() - framing);
            if (plaintext == null) return Outcome.REJECTED;
        }

        boolean accepted;
        if (encrypted) {
            byte[] body = crypto.encryptRaw(plaintext);
            accepted = socket.send(start) && socket.send(ByteString.of(body)) && socket.send(end);
        } else {
            accepted = socket.send(new String(plaintext, StandardCharsets.UTF_8));
        }
        return !accepted ? Outcome.REJECTED : limited ? Outcome.LIMITED : Outcome.SENT;
    }

    private static String marker(String id, String stage) {
        JsonObject marker = new JsonObject();
        marker.addProperty("id", id);
        marker.addProperty("stream", stage);
        return marker.toString();
    }

    private static byte[] encode(JsonObject response, long limit) {
        if (limit < 2) return null;
        var buffer = new ByteArrayOutputStream();
        OutputStream bounded = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                if (buffer.size() == limit) throw new FrameLimit();
                buffer.write(value);
            }

            @Override
            public void write(byte[] bytes, int start, int count) throws IOException {
                if (count > limit - buffer.size()) throw new FrameLimit();
                buffer.write(bytes, start, count);
            }
        };
        try (JsonWriter writer = new JsonWriter(new ChunkedWriter(bounded, limit))) {
            JSON.toJson(response, writer);
        } catch (FrameLimit e) {
            return null;
        } catch (JsonIOException e) {
            if (e.getCause() instanceof FrameLimit) return null;
            throw e;
        } catch (IOException e) {
            throw new JsonIOException(e);
        }
        return buffer.toByteArray();
    }

    private static final class FrameLimit extends IOException {}

    private static final class ChunkedWriter extends Writer {
        private final OutputStreamWriter output;
        private final char[] chars = new char[1024];
        private long remaining;

        ChunkedWriter(OutputStream stream, long limit) {
            output = new OutputStreamWriter(stream, StandardCharsets.UTF_8);
            remaining = limit;
        }

        @Override
        public void write(String value, int offset, int length) throws IOException {
            check(length);
            while (length > 0) {
                int count = Math.min(chars.length, length);
                value.getChars(offset, offset + count, chars, 0);
                output.write(chars, 0, count);
                offset += count;
                length -= count;
            }
        }

        @Override
        public void write(char[] values, int offset, int length) throws IOException {
            check(length);
            output.write(values, offset, length);
        }

        private void check(int length) throws IOException {
            if (length > remaining) throw new FrameLimit();
            remaining -= length;
        }

        @Override public void flush() throws IOException { output.flush(); }
        @Override public void close() throws IOException { output.close(); }
    }

    private static int utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
