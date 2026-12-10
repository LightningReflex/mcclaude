// Preload for the disposable smoke only. Production keeps its configured listener.
const net = require("node:net");
const { appendFileSync } = require("node:fs");
const { resolve } = require("node:path");

if (resolve(process.argv[1] || "") === resolve(__dirname, "../intermediate-server/dist/index.js")) {
  const listen = net.Server.prototype.listen;
  net.Server.prototype.listen = function (port, ...args) {
    if (!Number.isInteger(port) || port < 1024 || port !== Number(process.env.PORT)) {
      throw new Error("Unexpected disposable relay port");
    }
    this.once("listening", () => {
      const { address, port: boundPort } = this.address();
      if (address !== "127.0.0.1" || boundPort !== port) {
        this.close();
        throw new Error("Disposable relay must bind loopback");
      }
      appendFileSync(process.env.MCCLAUDE_SMOKE_BIND_LOG, `relay ${process.pid} ${address}:${boundPort}\n`);
    });
    return listen.call(this, port, "127.0.0.1", ...args);
  };
}
