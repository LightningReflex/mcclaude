package com.mcclaude.plugin.handlers;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.config.Config;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Watches the initial batch from McClaude's soft-dependency enable through its last load event. */
final class SkriptStartup implements AutoCloseable {
    private final boolean observedBeforeStartup = Skript.isAcceptRegistrations();
    private final Set<Config> pending = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean sawBatch;

    private final ScriptLoader.ScriptPreInitEvent arriving = configs -> {
        synchronized (this) {
            if (observedBeforeStartup && !Skript.isAcceptRegistrations() && !sawBatch) {
                sawBatch = true;
                pending.addAll(configs);
            }
        }
    };
    private final ScriptLoader.ScriptLoadEvent loaded = (parser, script) -> {
        synchronized (this) {
            pending.remove(script.getConfig());
        }
    };

    SkriptStartup() {
        ScriptLoader.eventRegistry().register(arriving);
        ScriptLoader.eventRegistry().register(loaded);
    }

    synchronized String unavailableReason() {
        if (Skript.isAcceptRegistrations() || !pending.isEmpty()) {
            return "skript_initializing";
        }
        if (!observedBeforeStartup && ScriptLoader.isAsync()) {
            return "skript_startup_unobserved";
        }
        // The scheduled startup call cannot be interleaved by an RPC on the server thread.
        // An empty batch emits no pre-init event and has no async work.
        return null;
    }

    @Override
    public void close() {
        ScriptLoader.eventRegistry().unregister(arriving);
        ScriptLoader.eventRegistry().unregister(loaded);
    }
}
