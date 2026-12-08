package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The mount and Skript tools use the same path and filename policy. */
final class FileAccess {
    private static final Path SCRIPTS_ALIAS = Path.of("plugins", "Skript", "scripts");
    private final Path world;
    private final List<Path> allowed;
    private final List<String> blocked;
    private final Path externalRoot;

    FileAccess(Path world, List<String> allowedPaths, List<String> blocked, String externalRoot) throws IOException {
        this.world = world.toRealPath();
        this.blocked = List.copyOf(blocked);
        allowed = new ArrayList<>();
        for (String value : allowedPaths) {
            try {
                Path path = Path.of(value.replace('\\', '/')).normalize();
                if (!path.isAbsolute() && !path.startsWith("..")) {
                    allowed.add(path);
                }
            } catch (InvalidPathException ignored) {
                // Invalid configuration entries grant no access.
            }
        }
        this.externalRoot = approvedExternalRoot(externalRoot);
    }

    private static Path approvedExternalRoot(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            Path requested = Path.of(value);
            if (requested.isAbsolute() && requested.equals(requested.toRealPath()) && Files.isDirectory(requested)) {
                return requested;
            }
        } catch (IOException | InvalidPathException ignored) {
            // External access requires the exact real directory on the local server.
        }
        return null;
    }

    Path mountPath(String input) throws IOException {
        String path = input.replace('\\', '/');
        if (path.equals("/")) {
            path = "";
        }
        Path logical = Path.of(path);
        if (logical.isAbsolute()) {
            throw denied();
        }
        for (Path component : logical) {
            if (component.toString().equals("..")) {
                throw denied();
            }
        }
        logical = logical.normalize();
        Path requested = world.resolve(logical);
        Path canonical = resolveExistingPrefix(requested);
        Path canonicalPolicy = policyPath(logical, canonical);
        if (!permitted(logical) || !permitted(canonicalPolicy)) {
            throw denied();
        }
        // Preserve the mount's existing ability to rename an internal link itself.
        // Only the explicitly approved external alias is redirected to its real target.
        return canonical.startsWith(world) ? requested : canonical;
    }

    private static Path resolveExistingPrefix(Path path) throws IOException {
        Path existing = path;
        while (true) {
            try {
                return existing.toRealPath().resolve(existing.relativize(path));
            } catch (NoSuchFileException e) {
                if (existing.getParent() == null || Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                    throw e;
                }
                existing = existing.getParent();
            }
        }
    }

    boolean protectedAnchor(Path file) {
        return externalRoot != null && externalRoot.equals(file);
    }

    ScriptScope scripts(Path configured, Path real) throws IOException {
        Path logical = configured.toAbsolutePath().normalize();
        // The configured scripts path is normally relative to the server's working directory.
        if (!logical.startsWith(world)) {
            logical = logical.toFile().getParentFile().getCanonicalFile().toPath().resolve(logical.getFileName());
        }
        if (!logical.startsWith(world)) {
            throw denied();
        }
        Path alias = world.relativize(logical);
        return new ScriptScope(alias, policyPath(alias, real));
    }

    private Path policyPath(Path logical, Path canonical) throws IOException {
        if (canonical.startsWith(world)) {
            return world.relativize(canonical);
        }
        if (externalRoot != null && logical.startsWith(SCRIPTS_ALIAS)
                && Files.isSameFile(world.resolve(SCRIPTS_ALIAS), externalRoot)
                && canonical.equals(externalRoot.resolve(SCRIPTS_ALIAS.relativize(logical)))) {
            return logical;
        }
        throw denied();
    }

    private boolean permitted(Path path) {
        return namesAllowed(path) && allowed.stream().anyMatch(prefix -> prefix.toString().isEmpty() || path.startsWith(prefix));
    }

    private boolean canTraverse(Path path) {
        return namesAllowed(path) && (permitted(path) || allowed.stream().anyMatch(prefix -> prefix.startsWith(path)));
    }

    private boolean namesAllowed(Path path) {
        for (Path component : path) {
            for (String name : blocked) {
                if (component.toString().equalsIgnoreCase(name)) {
                    return false;
                }
            }
        }
        return true;
    }

    static AccessDeniedException denied() {
        return new AccessDeniedException("Denied by McClaude file access policy");
    }

    final class ScriptScope {
        private final Path alias;
        private final Path canonicalPolicy;

        private ScriptScope(Path alias, Path canonicalPolicy) {
            this.alias = alias;
            this.canonicalPolicy = canonicalPolicy;
        }

        boolean contains(Path relative) {
            return permitted(alias.resolve(relative)) && permitted(canonicalPolicy.resolve(relative));
        }

        boolean traverse(Path relative) {
            return canTraverse(alias.resolve(relative)) && canTraverse(canonicalPolicy.resolve(relative));
        }
    }
}
