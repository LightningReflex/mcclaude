package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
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
    private record Entry(Path logical, Path path, Path canonical) {}
    record Rename(Path source, Path destination) {}

    @FunctionalInterface
    private interface EntryCheck {
        void check(Entry entry) throws IOException;
    }

    private final Path world;
    private final List<Path> allowed;
    private final boolean unrestricted;
    private final List<String> blocked;
    private final Path externalRoot;

    FileAccess(Path world, List<String> allowedPaths, List<String> blocked, String externalRoot) throws IOException {
        this.world = world.toRealPath();
        this.blocked = List.copyOf(blocked);
        unrestricted = allowedPaths.contains("");
        allowed = new ArrayList<>();
        for (String value : allowedPaths) {
            try {
                Path path = relativePath(value).normalize();
                if (!path.toString().isBlank()) {
                    allowed.add(path);
                }
            } catch (AccessDeniedException | InvalidPathException ignored) {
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
        return entry(requestPath(input)).path();
    }

    private static Path requestPath(String input) throws AccessDeniedException {
        return relativePath(input.equals("/") ? "" : input).normalize();
    }

    private static Path relativePath(String input) throws AccessDeniedException {
        Path logical = Path.of(input.replace('\\', '/'));
        if (logical.getRoot() != null) {
            throw denied();
        }
        for (Path component : logical) {
            if (component.toString().equals("..")) {
                throw denied();
            }
        }
        return logical;
    }

    private Entry entry(Path logical) throws IOException {
        Path requested = world.resolve(logical);
        Path canonical = resolveExistingPrefix(requested);
        Path canonicalPolicy = policyPath(logical, canonical);
        if (!permitted(logical) || !permitted(canonicalPolicy)) {
            throw denied();
        }
        // Preserve the mount's existing ability to rename an internal link itself.
        // Only the explicitly approved external alias is redirected to its real target.
        return new Entry(logical, canonical.startsWith(world) ? requested : canonical, canonical);
    }

    List<Path> visibleChildren(String input) throws IOException {
        Entry parent = entry(requestPath(input));
        List<Path> visible = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(parent.path())) {
            for (Path child : children) {
                try {
                    visible.add(entry(parent.logical().resolve(child.getFileName())).path());
                } catch (IOException ignored) {
                    // Skip unauthorized children before requesting their metadata.
                }
            }
        }
        return visible;
    }

    List<Path> deletionPlan(String input) throws IOException {
        List<Path> plan = new ArrayList<>();
        walk(entry(requestPath(input)), this::requireMutable, plan);
        return plan;
    }

    Rename preflightRename(String from, String to) throws IOException {
        Entry source = entry(requestPath(from));
        Entry destination = entry(requestPath(to));
        requireMutable(destination);
        if (Files.exists(destination.path(), LinkOption.NOFOLLOW_LINKS)) {
            throw new java.nio.file.FileAlreadyExistsException("The destination already exists");
        }
        walk(source, child -> {
            requireMutable(child);
            Path relative = source.logical().relativize(child.logical());
            Entry target = entry(destination.logical().resolve(relative));
            requireMutable(target);
            if (isLink(child)) {
                Path linked = child.canonical();
                if (Files.isSymbolicLink(child.path())) {
                    Path link = Files.readSymbolicLink(child.path());
                    linked = target.canonical().getParent().resolve(link).toRealPath();
                }
                if (!permitted(policyPath(target.logical(), linked))) {
                    throw denied();
                }
            }
        }, null);
        return new Rename(source.path(), destination.path());
    }

    private void walk(Entry entry, EntryCheck check, List<Path> deletionPlan) throws IOException {
        check.check(entry);
        if (!isLink(entry) && Files.isDirectory(entry.path(), LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(entry.path())) {
                for (Path child : children) {
                    walk(entry(entry.logical().resolve(child.getFileName())), check, deletionPlan);
                }
            }
        }
        if (deletionPlan != null) {
            deletionPlan.add(entry.path());
        }
    }

    private static boolean isLink(Entry entry) throws IOException {
        Path parent = entry.path().getParent();
        return Files.isSymbolicLink(entry.path()) || parent != null && !entry.canonical().equals(
                parent.toRealPath().resolve(entry.path().getFileName()));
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

    private void requireMutable(Entry entry) throws IOException {
        Path alias = world.resolve(SCRIPTS_ALIAS);
        Path target;
        try {
            target = resolveExistingPrefix(alias);
        } catch (NoSuchFileException e) {
            target = null;
        }
        boolean protectedTree = target == null || !target.startsWith(world);
        if (protectedTree && (entry.logical().toString().isEmpty()
                || SCRIPTS_ALIAS.startsWith(entry.logical())
                || resolveExistingPrefix(alias.getParent()).startsWith(entry.canonical())
                || entry.canonical().equals(target))) {
            throw denied();
        }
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
        if (logical.startsWith(SCRIPTS_ALIAS)) {
            Path linked = resolveExistingPrefix(world.resolve(SCRIPTS_ALIAS));
            Path relative = SCRIPTS_ALIAS.relativize(logical);
            if (!canonical.equals(linked.resolve(relative))) {
                throw denied();
            }
            Path componentPath = linked;
            for (Path component : relative) {
                componentPath = componentPath.resolve(component);
                if (Files.isSymbolicLink(componentPath)
                        || !resolveExistingPrefix(componentPath).equals(componentPath)) {
                    throw denied();
                }
            }
            if (!linked.startsWith(world)) {
                if (!linked.equals(externalRoot)) {
                    throw denied();
                }
                return logical;
            }
        }
        if (canonical.startsWith(world)) {
            return world.relativize(canonical);
        }
        throw denied();
    }

    private boolean permitted(Path path) {
        return namesAllowed(path) && (unrestricted || allowed.stream().anyMatch(path::startsWith));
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
