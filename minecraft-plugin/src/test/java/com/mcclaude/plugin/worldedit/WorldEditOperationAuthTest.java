package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static com.mcclaude.plugin.worldedit.WorldEditOperations.CANCEL;
import static com.mcclaude.plugin.worldedit.WorldEditOperations.STATUS;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditOperationAuthTest {
    private static final String SERVER = UUID.randomUUID().toString();
    private static final String DIFFERENT_SERVER = UUID.randomUUID().toString();
    private final AtomicLong time = new AtomicLong(1_800_000_000_000L);
    private final WorldEditOperationAuth auth = new WorldEditOperationAuth(time::get);

    @Test void authenticatesRequestActionServerAndIdBeforeConsumingNonce() throws Exception {
        var client = key();
        String id = operationId();
        var signed = sign(client, SERVER, STATUS, id);
        assertEquals("worldedit_identity_invalid", auth.verify(DIFFERENT_SERVER, STATUS, id, signed).error());
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, CANCEL, id, signed).error());
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, STATUS, operationId(), signed).error());
        var changedKey = signed.deepCopy();
        changedKey.add("public_key", sign(key(), SERVER, STATUS, id).get("public_key"));
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, STATUS, id, changedKey).error());
        assertNotNull(auth.verify(SERVER, STATUS, id, signed).owner());
        assertEquals("worldedit_identity_replayed", auth.verify(SERVER, STATUS, id, signed).error());
        time.addAndGet(61_000);
        assertEquals("worldedit_identity_expired", auth.verify(SERVER, STATUS, id, signed).error());
        time.addAndGet(-61_000);
        assertEquals("worldedit_identity_expired", auth.verify(SERVER, STATUS, id, signed).error());
    }

    @Test void rpcProtectsOwnerAcrossConnectionsAndDistinguishesRestarts() throws Exception {
        var ownerKey = key();
        var strangerKey = key();
        var registry = new WorldEditOperationRegistry();
        var rpc = new WorldEditOperations(registry, auth);
        String fixture = operationId();
        String owner = auth.verify(SERVER, STATUS, fixture, sign(ownerKey, SERVER, STATUS, fixture)).owner();
        var start = registry.admit(owner, uuid(), "a".repeat(64), Duration.ofMinutes(1), 1);
        String id = start.operation().operationId();
        assertTrue(start.lease().claim());

        assertEquals("worldedit_operation_not_found", error(call(rpc, strangerKey, CANCEL, id)));
        assertFalse(start.lease().stopRequested());
        var signed = request(STATUS, id, sign(ownerKey, SERVER, STATUS, id));
        assertEquals("running", rpc.handle(SERVER, STATUS, signed, 512).get("state").getAsString());
        var reconnected = new WorldEditOperations(registry, auth);
        assertEquals("worldedit_identity_replayed", error(reconnected.handle(SERVER, STATUS, signed, 512)));
        var stop = call(reconnected, ownerKey, CANCEL, id);
        assertEquals("cancel_requested", stop.get("state").getAsString());
        assertFalse(stop.get("quiesced").getAsBoolean());
        assertTrue(start.lease().stopRequested());
        assertTrue(start.lease().settle(WorldEditOperationRegistry.Evidence.STOPPED));
        assertEquals("cancelled", call(reconnected, ownerKey, STATUS, id).get("state").getAsString());
        var restarted = new WorldEditOperations(new WorldEditOperationRegistry(), new WorldEditOperationAuth(time::get));
        assertEquals("worldedit_operation_epoch_unavailable", error(call(restarted, ownerKey, STATUS, id)));
    }

    @Test void versionTwoSignsExactActionAndPayloadDigest() throws Exception {
        var client = key();
        String payload = "{\"idempotency_key\":\"" + uuid() + "\",\"timeout_ms\":1000}";
        String hash = WorldEditOperationAuth.digest(payload);
        var signed = sign(client, SERVER, WorldEditOperations.EXECUTE, hash, 2);
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, WorldEditOperations.EXECUTE,
                WorldEditOperationAuth.digest(payload.replace("1000", "1001")), signed, 2).error());
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, WorldEditOperations.UNDO, hash, signed, 2).error());
        assertEquals("worldedit_identity_invalid", auth.verify(SERVER, WorldEditOperations.EXECUTE, hash, signed).error());
        assertNotNull(auth.verify(SERVER, WorldEditOperations.EXECUTE, hash, signed, 2).owner());
    }

    @Test void rpcRejectsMissingProofUnrecognizedFieldsAndOversizedRequests() throws Exception {
        var rpc = new WorldEditOperations();
        String id = operationId();
        assertEquals("worldedit_identity_required", error(rpc.handle(SERVER, STATUS, request(STATUS, id, null), 256)));
        var signed = request(CANCEL, id, sign(key(), SERVER, CANCEL, id));
        assertEquals("worldedit_operation_invalid", error(rpc.handle(SERVER, CANCEL, signed, 2049)));
        signed.getAsJsonObject("data").addProperty("owner", "claimed owner");
        assertEquals("worldedit_operation_invalid", error(rpc.handle(SERVER, CANCEL, signed, 512)));
        signed.getAsJsonObject("data").remove("owner");
        signed.getAsJsonObject("operation_auth").addProperty("version", "1");
        assertEquals("worldedit_identity_invalid", error(rpc.handle(SERVER, CANCEL, signed, 512)));
    }

    private JsonObject call(WorldEditOperations rpc, KeyPair client, String type, String id) throws Exception {
        return rpc.handle(SERVER, type, request(type, id, sign(client, SERVER, type, id)), 512);
    }

    private JsonObject sign(KeyPair key, String server, String type, String id) throws Exception {
        return sign(key, server, type, id, 1);
    }

    private JsonObject sign(KeyPair key, String server, String type, String id, int version) throws Exception {
        String nonce = uuid();
        String timestamp = Long.toString(time.get());
        String message = String.join("\n", "mcclaude/worldedit-operation/v" + version, server, type, id, timestamp, nonce);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(message.getBytes(StandardCharsets.UTF_8));
        byte[] publicDer = key.getPublic().getEncoded();
        var envelope = new JsonObject();
        envelope.addProperty("version", version);
        envelope.addProperty("public_key", HexFormat.of().formatHex(Arrays.copyOfRange(publicDer, publicDer.length - 32, publicDer.length)));
        envelope.addProperty("nonce", nonce);
        envelope.addProperty("issued_at", timestamp);
        envelope.addProperty("signature", HexFormat.of().formatHex(signer.sign()));
        return envelope;
    }

    private static JsonObject request(String type, String id, JsonObject auth) {
        var request = new JsonObject();
        request.addProperty("type", type);
        var data = new JsonObject();
        data.addProperty("operation_id", id);
        request.add("data", data);
        if (auth != null) request.add("operation_auth", auth);
        return request;
    }

    private static String error(JsonObject result) { return result.getAsJsonObject("error").get("code").getAsString(); }
    private static String operationId() { return uuid() + "." + uuid(); }
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static KeyPair key() throws Exception { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
}
