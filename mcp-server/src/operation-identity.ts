import { createPrivateKey, createPublicKey, randomUUID, sign } from "node:crypto";
import { constants, lstatSync, openSync, fstatSync, readSync, closeSync } from "node:fs";
import { fileURLToPath } from "node:url";

export type OperationRpc = "worldedit_operation_status" | "worldedit_cancel_operation";
export type PlanRpc = "worldedit_preview_plan" | "worldedit_execute_plan"
  | "worldedit_undo_operation" | "worldedit_redo_operation" | "worldedit_get_context"
  | "worldedit_list_schematics" | "worldedit_load_schematic" | "worldedit_save_schematic" | "worldedit_analyze_region"
  | "capture_world_view";

const PKCS8_PREFIX = Buffer.from("302e020100300506032b657004220420", "hex");
const MAX_IDENTITY_BYTES = 512;

function readIdentity(path: string) {
  if (!lstatSync(path).isFile()) throw new Error("Invalid operation identity");
  const fd = openSync(path, constants.O_RDONLY | (process.platform === "win32" ? 0 : constants.O_NOFOLLOW));
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || stat.nlink !== 1 || stat.size > MAX_IDENTITY_BYTES
        || (process.getuid && (stat.uid !== process.getuid() || (stat.mode & 0o077) !== 0))) {
      throw new Error("Invalid operation identity");
    }
    const bytes = Buffer.alloc(MAX_IDENTITY_BYTES + 1);
    let length = 0;
    while (length < bytes.length) {
      const count = readSync(fd, bytes, length, bytes.length - length, null);
      if (count === 0) break;
      length += count;
    }
    if (length > MAX_IDENTITY_BYTES) throw new Error("Invalid operation identity");
    const record = JSON.parse(bytes.toString("utf8", 0, length));
    if (typeof record?.seed !== "string" || record.seed.length !== 64 || !/^[a-f0-9]{64}$/.test(record.seed)) {
      throw new Error("Invalid operation identity");
    }
    return createPrivateKey({
      key: Buffer.concat([PKCS8_PREFIX, Buffer.from(record.seed, "hex")]),
      format: "der", type: "pkcs8",
    });
  } finally {
    closeSync(fd);
  }
}

export function signOperation(server: string, type: OperationRpc | PlanRpc, subject: string, version = 1) {
  const path = process.env.MCCLAUDE_OPERATION_IDENTITY_FILE
    ?? fileURLToPath(new URL("./mcp-operation-identity.json", import.meta.url));
  const key = readIdentity(path);
  const publicKey = createPublicKey(key).export({ type: "spki", format: "der" }).subarray(-32).toString("hex");
  const nonce = randomUUID();
  const issuedAt = String(Date.now());
  const message = [`mcclaude/worldedit-operation/v${version}`, server, type, subject, issuedAt, nonce].join("\n");
  return {
    version, public_key: publicKey, nonce, issued_at: issuedAt,
    signature: sign(null, Buffer.from(message, "utf8"), key).toString("hex"),
  };
}
