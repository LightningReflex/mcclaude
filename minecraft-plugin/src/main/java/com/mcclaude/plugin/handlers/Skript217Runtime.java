package com.mcclaude.plugin.handlers;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.config.Config;
import ch.njol.skript.log.LogEntry;
import ch.njol.skript.log.RetainingLogHandler;
import ch.njol.util.OpenCloseable;
import org.bukkit.plugin.Plugin;
import org.skriptlang.skript.lang.script.Script;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.stream.Collectors;

final class Skript217Runtime implements SkriptRuntime, AutoCloseable {
    private final Skript skript;
    private final SkriptStartup startup;
    private final AtomicReference<ScriptLoader.ScriptLoadEvent> activeListener = new AtomicReference<>();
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
        Path directory = Files.createTempDirectory(temp, "mcclaude-skript-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            carrier = Files.writeString(directory.resolve("carrier.sk"), "# McClaude load carrier\n");
        } catch (IOException e) {
            Files.deleteIfExists(directory);
            throw e;
        }
        return true;
    }

    @Override
    public void close() {
        startup.close();
        ScriptLoader.ScriptLoadEvent listener = activeListener.getAndSet(null);
        if (listener != null) {
            ScriptLoader.eventRegistry().unregister(listener);
        }
        if (carrier != null) {
            try {
                Files.deleteIfExists(carrier);
                Files.deleteIfExists(carrier.getParent());
            } catch (IOException e) {
                skript.getLogger().log(Level.FINE, "Could not remove the McClaude load carrier", e);
            }
            carrier = null;
        }
    }

    @Override
    public Path scriptsRoot() {
        return skript.getScriptsFolder().toPath();
    }

    @Override
    public Snapshot snapshot() {
        List<RegisteredScript> loaded = new ArrayList<>();
        Set<Script> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Script script : ScriptLoader.getLoadedScripts()) {
            addRegistration(loaded, seen, script);
            // Skript's path-sorted set can retain an earlier Script when a concurrent load
            // overwrites the name index. Preserve both identities for reconciliation.
            addRegistration(loaded, seen, ScriptLoader.getLoadedScriptFromName(script.getConfig().getFileName()));
        }
        Set<Path> disabled = ScriptLoader.getDisabledScripts().stream().map(File::toPath).collect(Collectors.toSet());
        return new Snapshot(loaded, disabled);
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
    public CompletableFuture<Load> load(SkriptFiles files, Path path, Object previous) throws IOException {
        LoadLog log = new LoadLog();
        Path file = files.root().resolve(path);
        String carrierName = scriptsRoot().toAbsolutePath().relativize(carrier).toString();
        Config source;
        boolean previousUnloaded = false;
        AtomicReference<Script> loadedIdentity = new AtomicReference<>();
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
                }
                loading = loadConfig(source, carrierName, log, loadedIdentity);
            } catch (RuntimeException e) {
                loading = CompletableFuture.failedFuture(e);
            } finally {
                log.collect(initial);
            }
        }
        boolean unloaded = previousUnloaded;
        return loading.handle((info, error) -> {
            Script loaded = loadedIdentity.get();
            if (error != null) {
                log.error("Skript's loader raised " + error.getClass().getSimpleName());
            } else if (loaded != null && loaded.getStructures().size() < info.structures) {
                log.error("Skript discarded one or more structures during loading");
            }
            Object identity = loaded != null && ScriptLoader.getLoadedScriptFromName(path.toString()) == loaded ? loaded : null;
            return new Load(info == null ? 0 : info.files, error == null, identity, unloaded, log.diagnostics());
        });
    }

    private CompletableFuture<ScriptLoader.ScriptInfo> loadConfig(Config source, String carrierName,
            LoadLog log, AtomicReference<Script> identity) {
        Thread callingThread = Thread.currentThread();
        ScriptLoader.ScriptPreInitEvent replace = configs -> {
            if (Thread.currentThread() == callingThread && configs.size() == 1
                    && carrierName.equals(configs.iterator().next().getFileName())) {
                configs.clear();
                configs.add(source);
            }
        };
        ScriptLoader.ScriptLoadEvent loaded = (parser, script) -> {
            if (script.getConfig() == source) {
                identity.set(script);
            }
        };
        var registry = ScriptLoader.eventRegistry();
        registry.register(replace);
        activeListener.set(loaded);
        registry.register(loaded);
        try {
            return ScriptLoader.loadScripts(Set.of(carrier.toFile()), log)
                    .whenComplete((result, error) -> clearListener(loaded));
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

    private static final class LoadLog implements OpenCloseable {
        // Skript installs log handlers per thread. The loader can open this on its worker thread
        // for parsing and again for the structure lifecycle, even when called from the server thread.
        private final ThreadLocal<RetainingLogHandler> handlers = new ThreadLocal<>();
        private final List<Diagnostic> diagnostics = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void open() {
            handlers.set(new RetainingLogHandler().start());
        }

        @Override
        public void close() {
            try (RetainingLogHandler handler = handlers.get()) {
                collect(handler);
            } finally {
                handlers.remove();
            }
        }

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
