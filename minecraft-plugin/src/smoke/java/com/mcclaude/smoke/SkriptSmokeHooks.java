package com.mcclaude.smoke;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.lang.Literal;
import ch.njol.skript.lang.SkriptParser.ParseResult;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.skriptlang.skript.lang.entry.EntryContainer;
import org.skriptlang.skript.lang.structure.Structure;
import org.skriptlang.skript.registration.DefaultSyntaxInfos.Structure.NodeType;
import org.bukkit.event.Event;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Disposable Paper test addon. This source set is never included in McClaude.jar. */
public final class SkriptSmokeHooks extends JavaPlugin {
    private static Path fixtures;

    @Override
    @SuppressWarnings("removal")
    public void onEnable() {
        fixtures = getDataFolder().toPath();
        getCommand("mcclaude-smoke-console").setExecutor((sender, command, label, args) -> {
            int count = Integer.parseInt(args[0]);
            String marker = "console-test " + args[1];
            String suffix = args.length == 3 && args[2].equals("long") ? "\u2028".repeat(8150) : "";
            for (int i = 0; i < count; i++) {
                getLogger().info(marker + " " + i + suffix);
            }
            if (count == 1) {
                Bukkit.getScheduler().runTaskLater(this, () -> Bukkit.getLogger().warning(marker + " independent"), 1L);
            }
            return true;
        });
        getCommand("mcclaude-smoke-gui-metrics").setExecutor((sender, command, label, args) -> {
            if (!(sender instanceof ConsoleCommandSender) || args.length == 0) return true;
            switch (args[0]) {
                case "stall" -> {
                    getLogger().info("metrics-stall-start");
                    try {
                        Thread.sleep(7000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    getLogger().info("metrics-stall-end");
                }
                case "meta" -> {
                    var player = Bukkit.getPlayerExact(args[1]);
                    var inv = player.getOpenInventory().getTopInventory();
                    int slot = Integer.parseInt(args[2]);
                    var item = inv.getItem(slot);
                    item.editMeta(meta -> meta.getPersistentDataContainer().set(
                            new NamespacedKey(this, "smoke_item"), PersistentDataType.INTEGER, 1));
                    inv.setItem(slot, item);
                    getLogger().info("gui-meta-changed");
                }
                case "disable" -> Bukkit.getPluginManager().disablePlugin(this);
                default -> throw new IllegalArgumentException(args[0]);
            }
            return true;
        });
        Skript.registerStructure(Probe.class, null, NodeType.SIMPLE, "mcclaude smoke startup barrier",
                "mcclaude smoke reload barrier", "mcclaude smoke parser exception");
        ScriptLoader.eventRegistry().register(ScriptLoader.ScriptInitEvent.class, script -> {
            if (script.getConfig().getFileName().endsWith("startup.sk")) {
                script.eventRegistry().register(ScriptLoader.ScriptLoadEvent.class, (parser, loaded) -> {
                    barrier("final");
                    if (Files.exists(fixtures.resolve("fail-startup"))) {
                        mark("startup-failed");
                        throw new IllegalStateException("mcclaude smoke startup failure");
                    }
                });
            }
            if (script.getConfig().getFileName().endsWith("init-exception.sk")) {
                mark("init-exception");
                throw new IllegalStateException("mcclaude smoke async init exception");
            }
        });
        ScriptLoader.eventRegistry().register(ScriptLoader.ScriptLoadEvent.class, (parser, script) -> {
            if (script.getConfig().getFileName().endsWith("first-disable.sk")
                    && ScriptLoader.getLoadedScripts().contains(script)) {
                mark("cold-load-registered");
            }
            if (script.getConfig().getFileName().endsWith("load-callback-exception.sk")) {
                mark("load-callback-exception");
                throw new IllegalStateException("mcclaude smoke load callback exception");
            }
        });
        Bukkit.getScheduler().runTaskTimer(this, this::control, 1L, 1L);
    }

    private void control() {
        var plugins = Bukkit.getPluginManager();
        try {
            if (Files.deleteIfExists(fixtures.resolve("attach"))) {
                ScriptLoader.setAsyncLoaderSize(0);
                Plugin plugin = plugins.loadPlugin(fixtures.resolve("late.jar").toFile());
                plugins.enablePlugin(plugin);
                mark("attached");
            }
            if (Files.deleteIfExists(fixtures.resolve("restore-async"))) {
                ScriptLoader.setAsyncLoaderSize(1);
                mark("async-restored");
            }
            if (Files.deleteIfExists(fixtures.resolve("reconnect"))) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mcclaude reload");
                mark("reconnected");
            }
            if (Files.deleteIfExists(fixtures.resolve("reenable"))) {
                Plugin plugin = plugins.getPlugin("McClaude");
                plugins.disablePlugin(plugin);
                plugins.enablePlugin(plugin);
                mark("reenabled");
            }
        } catch (Exception e) {
            throw new IllegalStateException("Smoke lifecycle control failed", e);
        }
    }

    public static final class Probe extends Structure {
        @Override
        public boolean init(Literal<?>[] args, int matchedPattern, ParseResult parseResult, EntryContainer entries) {
            if (matchedPattern == 2) {
                mark("parser-exception");
                throw new IllegalStateException("mcclaude smoke parser exception");
            }
            String phase = matchedPattern == 0 ? "startup" : "reload";
            barrier(phase);
            return true;
        }

        @Override
        public boolean load() {
            return true;
        }

        @Override
        public String toString(Event event, boolean debug) {
            return "McClaude smoke probe";
        }
    }

    private static void barrier(String phase) {
        mark(phase + "-entered");
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
            while (!Files.exists(fixtures.resolve(phase + "-release"))) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Smoke runner did not release " + phase);
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void mark(String name) {
        try {
            Files.createDirectories(fixtures);
            Files.writeString(fixtures.resolve(name), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
