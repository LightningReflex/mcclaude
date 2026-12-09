package com.mcclaude.plugin.handlers;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.config.Config;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.RetainingLogHandler;
import org.bukkit.plugin.Plugin;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

final class Skript217Runtime implements SkriptRuntime, AutoCloseable {
    private final Skript skript;
    private final SkriptStartup startup;
    private final AtomicReference<ScriptLoader.ScriptLoadEvent> activeListener = new AtomicReference<>();
    private final ReentrantLock completion = new ReentrantLock();
    private volatile boolean retired;
    private CompletableFuture<?> observation;
    private CompletableFuture<?> continuation;
    private CompletableFuture<Load> pendingLoad;
    private Path carrier;

    Skript217Runtime(Plugin plugin) {
        skript = (Skript) plugin;
        startup = new SkriptStartup();
    }

    String startupUnavailableReason() {
        return startup.unavailableReason();
    }

    boolean prepareCarrier(Path serverDirectory, SkriptFiles scripts) throws IOException {
        if (carrier != null) {
            return !carrier.startsWith(scripts.root()) && !carrier.startsWith(serverDirectory.toRealPath());
        }
        Path temp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        if (temp.startsWith(serverDirectory.toRealPath()) || temp.startsWith(scripts.root())
                || !temp.getRoot().equals(scriptsRoot().toAbsolutePath().getRoot())) {
            return false;
        }
        carrier = SkriptCarrier.prepare(temp);
        return true;
    }

    @Override
    public void close() {
        retired = true;
        startup.close();
        ScriptLoader.ScriptLoadEvent listener = activeListener.getAndSet(null);
        if (listener != null) {
            ScriptLoader.eventRegistry().unregister(listener);
        }
        if (continuation != null) {
            // Cancel our dependent work and JDK observation, never Skript's own future.
            continuation.cancel(false);
            observation.cancel(false);
        }
        try {
            if (completion.tryLock(1, TimeUnit.SECONDS)) {
                completion.unlock();
            } else {
                Logger.getLogger("McClaude").severe("McClaude could not confirm Skript callback quiescence within the teardown budget.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Logger.getLogger("McClaude").severe("McClaude's Skript callback shutdown was interrupted.");
        }
        if (pendingLoad != null) {
            pendingLoad.cancel(false);
        }
    }

    @Override
    public Path scriptsRoot() {
        return skript.getScriptsFolder().toPath();
    }

    @Override
    public Snapshot snapshot(Path lookup) {
        List<RegisteredScript> loaded = new ArrayList<>();
        Set<Script> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Script> pathIdentities = List.copyOf(ScriptLoader.getLoadedScripts());
        for (Script script : pathIdentities) {
            addRegistration(loaded, seen, script);
            // Skript's path-sorted set can retain an earlier Script when a concurrent load
            // overwrites the name index. Preserve both identities for reconciliation.
            addRegistration(loaded, seen, ScriptLoader.getLoadedScriptFromName(script.getConfig().getFileName()));
        }
        Script indexed = lookup == null ? null : ScriptLoader.getLoadedScriptFromName(lookup.toString());
        addRegistration(loaded, seen, indexed);
        Set<Path> disabled = ScriptLoader.getDisabledScripts().stream().map(File::toPath).collect(Collectors.toSet());
        return new Snapshot(loaded, disabled, pathIdentities, indexed);
    }

    private static void addRegistration(List<RegisteredScript> loaded, Set<Script> seen, Script script) {
        if (script != null && seen.add(script)) {
            Config config = script.getConfig();
            File file = config.getFile();
            if (file != null) {
                loaded.add(new RegisteredScript(file.toPath(), config.getFileName(), script));
            }
        }
    }

    @Override
    public CompletableFuture<Load> load(SkriptFiles files, Path path, Object previous, Runnable unloadedPrevious) throws IOException {
        LoadLog log = new LoadLog();
        Path file = files.root().resolve(path);
        String carrierName = scriptsRoot().toAbsolutePath().relativize(carrier).toString();
        Config source;
        boolean previousUnloaded = false;
        AtomicReference<Script> loadedIdentity = new AtomicReference<>();
        // The verified carrier represents one Config. Skript opens and closes this handler
        // for its parse and structure phases, which run sequentially for the single load.
        RetainingLogHandler nativeLog = new RetainingLogHandler();
        CompletableFuture<ScriptLoader.ScriptInfo> loading;
        try (RetainingLogHandler initial = new RetainingLogHandler().start()) {
            try {
                // Skript's path overload reopens the input and can load a directory. Feed it
                // a private, regular carrier, then use the public pre-init event to supply the
                // Config built from the already-verified directory-relative source.
                source = files.read(path, input -> new Config(input, path.toString(), file.toFile(), true, false, ":"));
                if (previous != null) {
                    if (ScriptLoader.unloadScript((Script) previous).files != 1) {
                        log.error("Skript did not confirm the unload before reloading");
                        return CompletableFuture.completedFuture(new Load(0, false, null, false, log.diagnostics()));
                    }
                    previousUnloaded = true;
                    unloadedPrevious.run();
                }
                loading = loadConfig(source, carrierName, nativeLog, loadedIdentity);
            } catch (RuntimeException e) {
                loading = CompletableFuture.failedFuture(e);
            } finally {
                log.collect(initial);
            }
        }
        boolean unloaded = previousUnloaded;
        var result = new CompletableFuture<Load>();
        pendingLoad = result;
        // The native future only holds a JDK relay. Our cancelable copy owns the plugin callback.
        var observed = loading.copy();
        observation = observed;
        continuation = observed.whenComplete((info, error) -> {
            if (retired) {
                return;
            }
            completion.lock();
            try {
                if (retired) {
                    return;
                }
                var listener = activeListener.getAndSet(null);
                if (listener != null) {
                    ScriptLoader.eventRegistry().unregister(listener);
                }
                log.collect(nativeLog);
                Script loaded = loadedIdentity.get();
                if (error != null) {
                    log.error("Skript's loader raised " + error.getClass().getSimpleName());
                } else if (loaded != null && loaded.getStructures().size() < info.structures) {
                    log.error("Skript discarded one or more structures during loading");
                }
                result.complete(new Load(info == null ? 0 : info.files, error == null, loaded, unloaded, log.diagnostics()));
            } catch (RuntimeException | LinkageError e) {
                result.completeExceptionally(e);
            } finally {
                completion.unlock();
            }
        });
        return result;
    }

    private CompletableFuture<ScriptLoader.ScriptInfo> loadConfig(Config source, String carrierName,
            RetainingLogHandler log, AtomicReference<Script> identity) {
        Thread callingThread = Thread.currentThread();
        ScriptLoader.ScriptPreInitEvent replace = configs -> {
            if (!retired && Thread.currentThread() == callingThread && configs.size() == 1
                    && carrierName.equals(configs.iterator().next().getFileName())) {
                configs.clear();
                configs.add(source);
            }
        };
        ScriptLoader.ScriptLoadEvent loaded = (parser, script) -> {
            if (retired) {
                return;
            }
            completion.lock();
            try {
                if (!retired && script.getConfig() == source) {
                    identity.set(script);
                }
            } finally {
                completion.unlock();
            }
        };
        var registry = ScriptLoader.eventRegistry();
        registry.register(replace);
        activeListener.set(loaded);
        registry.register(loaded);
        try {
            return ScriptLoader.loadScripts(Set.of(carrier.toFile()), log);
        } catch (RuntimeException | LinkageError e) {
            clearListener(loaded);
            throw e;
        } finally {
            registry.unregister(replace);
        }
    }

    private void clearListener(ScriptLoader.ScriptLoadEvent listener) {
        if (activeListener.compareAndSet(listener, null)) {
            ScriptLoader.eventRegistry().unregister(listener);
        }
    }

    @Override
    public Unload unload(Object previous) {
        LoadLog log = new LoadLog();
        boolean unloaded;
        try (RetainingLogHandler handler = new RetainingLogHandler().start()) {
            try {
                unloaded = ScriptLoader.unloadScript((Script) previous).files == 1;
            } catch (RuntimeException e) {
                unloaded = false;
                log.error("Skript's loader raised " + e.getClass().getSimpleName());
            } finally {
                log.collect(handler);
            }
        }
        return new Unload(unloaded, log.diagnostics());
    }

    private static final class LoadLog {
        private final List<Diagnostic> diagnostics = new ArrayList<>();

        void collect(RetainingLogHandler handler) {
            for (LogEntry entry : handler.getLog()) {
                int severity = entry.getLevel().intValue();
                if (severity >= Level.WARNING.intValue()) {
                    diagnostics.add(new Diagnostic(severity >= Level.SEVERE.intValue() ? "error" : "warning",
                            entry.getMessage(), entry.node == null || entry.node.getLine() < 1 ? null : entry.node.getLine()));
                }
            }
        }

        List<Diagnostic> diagnostics() {
            return List.copyOf(diagnostics);
        }

        void error(String message) {
            diagnostics.add(new Diagnostic("error", message, null));
        }
    }
}
