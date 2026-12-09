import { createRequire } from "node:module";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";

const [mineflayer, port, version, username] = process.argv.slice(2);
const { createBot } = createRequire(import.meta.url)(mineflayer);
const bot = createBot({ host: "127.0.0.1", port: Number(port), version, username, auth: "offline" });
const input = createInterface({ input: process.stdin });
const emit = value => process.stdout.write(JSON.stringify(value) + "\n");

bot.once("spawn", () => emit({ status: "ready" }));
bot.on("error", error => emit({ status: "error", message: String(error) }));
bot.on("kicked", reason => emit({ status: "error", message: String(reason) }));
bot.once("end", () => input.close());

try {
  for await (const line of input) {
    const [action, from, to] = JSON.parse(line);
    if (action === "quit") break;
    if (action === "move" || action === "close") {
      for (let i = 0; i < 100 && !bot.currentWindow; i++) await delay(50);
      if (!bot.currentWindow) throw new Error("The design window was not received");
    }
    if (action === "move") {
      await bot.clickWindow(from, 0, 0);
      await bot.clickWindow(to, 0, 0);
    } else if (action === "close") {
      bot.closeWindow(bot.currentWindow);
    } else if (action === "chat") {
      bot.chat(from);
    } else {
      throw new Error(`Unknown smoke player action ${action}`);
    }
    emit({ status: "ok" });
  }
} catch (error) {
  emit({ status: "error", message: String(error) });
  process.exitCode = 1;
} finally {
  bot.quit();
  input.close();
}
