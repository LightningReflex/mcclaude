import assert from "node:assert/strict";
import { decryptRaw, encryptRaw } from "../mcp-server/dist/crypto.js";

// Same public fixture as CryptoUtilTest and test_rpc_crypto.py.
const token = "mcclaude-interop-☃";
const frame = Buffer.from("AAECAwQFBgcICQoL7KIlZULQpksbAyMYH+fizpm5+twEdLFY", "base64");
assert.equal(decryptRaw(token, frame).toString(), "RPC test");
const payload = Buffer.from([0, 255]);
assert.deepEqual(decryptRaw(token, encryptRaw(token, payload)), payload);
frame[frame.length - 1] ^= 1;
assert.throws(() => decryptRaw(token, frame));
console.log("RPC encryption checks passed");
