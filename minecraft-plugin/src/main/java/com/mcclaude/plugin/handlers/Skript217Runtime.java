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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.stream.Collectors;

final class Skript217Runtime implements SkriptRuntime {
    private final Skript skript;

    Skript217Runtime(Plugin plugin) {
        skript = (Skript) plugin;
    }

    @Override
    public Path scriptsRoot() {
        return skript.getScriptsFolder().toPath();
    }

    @Override
    public Snapshot snapshot() {
        List<RegisteredScript> loaded = new ArrayList<>();
        for (Script script : ScriptLoader.getLoadedScripts()) {
            Config config = script.getConfig();
            File file = config.getFile();
            if (file != null) {
                loaded.add(new RegisteredScript(file.toPath(), config.getFileName(), script));
            }
        }
        Set<Path> disabled = ScriptLoader.getDisabledScripts().stream().map(File::toPath).collect(Collectors.toSet());
        return new Snapshot(loaded, disabled);
    }

    @Override
    public CompletableFuture<Load> load(Path file, Object previous) throws IOException {
        LoadLog log = new LoadLog();
        SkriptFiles scripts = new SkriptFiles(scriptsRoot());
        String loaderName = scripts.loaderRelativeName(file);
        CompletableFuture<ScriptLoader.ScriptInfo> loading;
        // Config reads and the unload half of reload happen on the caller before the future is returned.
        try (RetainingLogHandler initial = new RetainingLogHandler().start()) {
            try {
                if (scripts.loaderNeedsPathCorrection(file, loaderName)) {
                    loading = loadThroughLinkedRoot(file, (Script) previous, log, scripts, loaderName);
                } else {
                    loading = previous == null ? ScriptLoader.loadScripts(file.toFile(), log)
                            : ScriptLoader.reloadScript((Script) previous, log);
                }
            } catch (RuntimeException e) {
                loading = CompletableFuture.failedFuture(e);
            } finally {
                log.collect(initial);
            }
        }
        return loading.handle((info, error) -> {
            if (error != null) {
                log.error("Skript's loader raised " + error.getClass().getSimpleName());
            } else if (info.files == 1) {
                for (Script script : ScriptLoader.getLoadedScripts()) {
                    if (file.toFile().equals(script.getConfig().getFile()) && script.getStructures().size() < info.structures) {
                        log.error("Skript discarded one or more structures during loading");
                        break;
                    }
                }
            }
            return new Load(info == null ? 0 : info.files, error == null, log.diagnostics());
        });
    }

    private CompletableFuture<ScriptLoader.ScriptInfo> loadThroughLinkedRoot(
            Path file, Script previous, LoadLog log, SkriptFiles scripts, String loaderName) {
        // The 2.17.2 loader can register a path outside the actual root on Unix. Use the
        // public pre-init event to correct this one Config before Skript starts parsing it.
        if (previous != null && ScriptLoader.unloadScript(previous).files != 1) {
            log.error("Skript did not confirm the unload before reloading");
            return CompletableFuture.completedFuture(new ScriptLoader.ScriptInfo());
        }

        Thread callingThread = Thread.currentThread();
        ScriptLoader.ScriptPreInitEvent fix = configs -> {
            if (Thread.currentThread() != callingThread || configs.size() != 1
                    || !loaderName.equals(configs.iterator().next().getFileName())) {
                return;
            }
            try {
                Path relative = scripts.root().relativize(file);
                Path source = scripts.regularFile(relative);
                Config corrected = new Config(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS),
                        relative.toString(), source.toFile(), true, false, ":");
                configs.clear();
                configs.add(corrected);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        var registry = ScriptLoader.eventRegistry();
        registry.register(fix);
        try {
            // The Set overload supplies a mutable collection to ScriptPreInitEvent.
            return ScriptLoader.loadScripts(Set.of(file.toFile()), log);
        } finally {
            registry.unregister(fix);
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
