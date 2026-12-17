package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

final class WorldEditOperationAuth {
    static final int MAX_REQUEST_BYTES = 2048;
    private static final long MAX_AGE_MS = 60_000;
    private static final long MAX_FUTURE_MS = 5_000;
    private static final int MAX_NONCES = 4096;
    private static final Pattern NONCE = Pattern.compile(WorldEditOperationRegistry.UUID_TEXT);
    private static final Pattern TIMESTAMP = Pattern.compile("[1-9][0-9]{0,12}");
    private static final Pattern PUBLIC_KEY = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SIGNATURE = Pattern.compile("[0-9a-f]{128}");
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] SPKI_PREFIX = HEX.parseHex("302a300506032b6570032100");
    private static final UUID SERVER_NAMESPACE = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8");

    record Proof(String owner, String nonce, String error) {}

    private final Map<String, Long> nonces = new HashMap<>();
    private final LongSupplier wallTime;
    private long newestTime;

    WorldEditOperationAuth() { this(System::currentTimeMillis); }

    WorldEditOperationAuth(LongSupplier wallTime) { this.wallTime = wallTime; }

    Proof verify(String server, String type, String operationId, JsonElement auth) {
        return verify(server, type, operationId, auth, 1);
    }

    Proof verify(String server, String type, String subject, JsonElement auth, int protocol) {
        String nonce = nonce(auth);
        if (auth == null || !auth.isJsonObject()) return new Proof(null, null, "worldedit_identity_required");
        JsonObject envelope = auth.getAsJsonObject();
        String key = string(envelope, "public_key");
        String time = string(envelope, "issued_at");
        String signature = string(envelope, "signature");
        if (envelope.size() != 5 || envelope.get("version") == null
                || !envelope.get("version").isJsonPrimitive() || !envelope.getAsJsonPrimitive("version").isNumber()
                || !Integer.toString(protocol).equals(envelope.get("version").getAsString())
                || !matches(PUBLIC_KEY, key) || !matches(TIMESTAMP, time)
                || !matches(SIGNATURE, signature) || nonce == null) {
            return new Proof(null, nonce, "worldedit_identity_invalid");
        }
        long issuedAt = Long.parseLong(time);
        synchronized (this) {
            if (!fresh(issuedAt)) return new Proof(null, nonce, "worldedit_identity_expired");
        }
        try {
            byte[] raw = HEX.parseHex(key);
            byte[] encodedKey = ByteBuffer.allocate(SPKI_PREFIX.length + raw.length).put(SPKI_PREFIX).put(raw).array();
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encodedKey)));
            String message = String.join("\n", "mcclaude/worldedit-operation/v" + protocol, server, type, subject, time, nonce);
            verifier.update(message.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(HEX.parseHex(signature))) return new Proof(null, nonce, "worldedit_identity_invalid");
            String owner = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            return accept(owner, nonce, issuedAt);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return new Proof(null, nonce, "worldedit_identity_invalid");
        }
    }

    static String digest(String text) {
        return HEX.formatHex(newDigest().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private synchronized Proof accept(String owner, String nonce, long issuedAt) {
        if (!fresh(issuedAt)) return new Proof(null, nonce, "worldedit_identity_expired");
        nonces.values().removeIf(expiry -> expiry < newestTime);
        String replayKey = owner + nonce;
        if (nonces.containsKey(replayKey)) return new Proof(null, nonce, "worldedit_identity_replayed");
        if (nonces.size() >= MAX_NONCES) return new Proof(null, nonce, "worldedit_identity_busy");
        nonces.put(replayKey, issuedAt + MAX_AGE_MS);
        return new Proof(owner, nonce, null);
    }

    private boolean fresh(long issuedAt) {
        newestTime = Math.max(newestTime, wallTime.getAsLong());
        return issuedAt >= newestTime - MAX_AGE_MS && issuedAt <= newestTime + MAX_FUTURE_MS;
    }

    static String nonce(JsonElement auth) {
        if (auth == null || !auth.isJsonObject()) return null;
        String nonce = string(auth.getAsJsonObject(), "nonce");
        return matches(NONCE, nonce) ? nonce : null;
    }

    static String string(JsonObject record, String field) {
        var value = record.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    // Same UUIDv5 namespace and input as the relay, computed locally rather than trusting a relay label.
    static String serverId(String tokenHash, String displayName) {
        try {
            var digest = MessageDigest.getInstance("SHA-1");
            digest.update(ByteBuffer.allocate(16).putLong(SERVER_NAMESPACE.getMostSignificantBits())
                    .putLong(SERVER_NAMESPACE.getLeastSignificantBits()).array());
            byte[] bytes = digest.digest((tokenHash + ":" + displayName).getBytes(StandardCharsets.UTF_8));
            bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x50);
            bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
            var buffer = ByteBuffer.wrap(bytes);
            return new UUID(buffer.getLong(), buffer.getLong()).toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("UUIDv5 unavailable", e);
        }
    }
}
