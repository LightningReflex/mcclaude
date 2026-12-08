package com.mcclaude.plugin.handlers;

import ch.njol.skript.Skript;
import ch.njol.skript.events.EvtSkript;
import ch.njol.skript.events.bukkit.SkriptStartEvent;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.Literal;
import ch.njol.skript.lang.SkriptParser.ParseResult;
import ch.njol.skript.lang.Trigger;
import org.bukkit.event.Event;

import java.util.List;

final class SkriptStartup implements AutoCloseable {
    private final StartTrigger observer;
    private volatile boolean attested;

    SkriptStartup() {
        observer = Skript.isAcceptRegistrations() ? new StartTrigger(() -> attested = true) : null;
    }

    String unavailableReason() {
        if (attested) {
            return null;
        }
        if (observer == null) {
            // The current loader size says nothing about work already accepted by a worker.
            return "skript_startup_unobserved";
        }
        return Skript.isAcceptRegistrations() ? "skript_initializing" : "skript_startup_unknown";
    }

    @Override
    public void close() {
        if (observer != null && !attested) {
            observer.unload();
        }
    }

    /** A Java trigger for Skript's built-in "on skript start" event. */
    private static final class StartTrigger extends EvtSkript {
        StartTrigger(Runnable attest) {
            init(new Literal<?>[0], 0, new ParseResult("skript start", new Expression<?>[0]));
            trigger = new Trigger(null, "McClaude startup observer", this, List.of()) {
                @Override
                public boolean execute(Event event) {
                    if (event instanceof SkriptStartEvent) {
                        attest.run();
                    }
                    return true;
                }
            };
            // In 2.17.2 this event executes after the initial loader future completes.
            postLoad();
        }
    }
}
