package com.mcclaude.smoke;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.lang.Literal;
import ch.njol.skript.lang.SkriptParser.ParseResult;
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
        Skript.registerStructure(Probe.class, null, NodeType.SIMPLE, "mcclaude smoke startup barrier",
                "mcclaude smoke reload barrier", "mcclaude smoke parser exception");
        ScriptLoader.eventRegistry().register(ScriptLoader.ScriptInitEvent.class, script -> {
            if (script.getConfig().getFileName().endsWith("init-exception.sk")) {
                mark("init-exception");
                throw new IllegalStateException("mcclaude smoke async init exception");
            }
        });
    }

    public static final class Probe extends Structure {
        @Override
        public boolean init(Literal<?>[] args, int matchedPattern, ParseResult parseResult, EntryContainer entries) {
            if (matchedPattern == 2) {
                mark("parser-exception");
                throw new IllegalStateException("mcclaude smoke parser exception");
            }
            String phase = matchedPattern == 0 ? "startup" : "reload";
            mark(phase + "-entered");
            try {
                long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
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

    private static void mark(String name) {
        try {
            Files.createDirectories(fixtures);
            Files.writeString(fixtures.resolve(name), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
