import { writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { join } from "node:path";

// Keep the upgrade pending until the client cancels its own socket.
const work = process.env.SMOKE_WORK;
const server = createServer(socket => {
  socket.once("data", request => {
    if (!request.toString("ascii").startsWith("GET ")) {
      socket.destroy(new Error("Expected a WebSocket upgrade"));
      return;
    }
    writeFileSync(join(work, "upgrade-held"), "");
  });
  socket.on("error", () => {});
  socket.once("close", () => writeFileSync(join(work, "upgrade-cancelled"), ""));
});
server.listen(Number(process.env.PORT), "127.0.0.1");
