package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

interface SkriptRuntime {
    record RegisteredScript(Path file, String sourceName, Object identity) {}
    record Snapshot(List<RegisteredScript> loaded, Set<Path> disabled, List<?> pathIdentities, Object nameIdentity) {}
    record Diagnostic(String severity, String message, Integer line) {}
    record Load(int reportedFiles, boolean completed, Object identity, boolean previousUnloaded,
                List<Diagnostic> diagnostics) {}
    record Unload(boolean completed, List<Diagnostic> diagnostics) {}

    Path scriptsRoot();
    Snapshot snapshot(Path lookup);
    CompletableFuture<Load> load(SkriptFiles files, Path path, Object previous, Runnable unloaded) throws IOException;
    Unload unload(Object previous);
}
