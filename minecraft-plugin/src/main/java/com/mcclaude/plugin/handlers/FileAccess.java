package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The mount and Skript tools use the same path and filename policy. */
final class FileAccess {
    private static final Path SCRIPTS_ALIAS = Path.of("plugins", "Skript", "scripts");
    private static final boolean WINDOWS = FileSystems.getDefault().getSeparator().equals("\\");
    private static final Set<String> WINDOWS_DEVICES = Set.of("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$");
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
    private final List<Path> privateConfigPaths;
    private final Path realConfig;

    FileAccess(Path world, List<String> allowedPaths, List<String> blocked, Path externalRoot,
               Path configurationPath) throws IOException {
        this.world = world.toRealPath();
        this.externalRoot = externalRoot;
        Path config = configurationPath.toAbsolutePath().normalize();
        Path canonicalEntry = resolveExistingPrefix(config.getParent()).resolve(config.getFileName());
        Path real;
        try {
            real = config.toRealPath();
        } catch (NoSuchFileException e) {
            real = null;
        }
        realConfig = real;
        privateConfigPaths = real == null ? List.of(config, canonicalEntry) : List.of(config, canonicalEntry, real);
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
    }

    Path mountPath(String input) throws IOException {
        return entry(requestPath(input)).path();
    }

    Path mountWritePath(String input) throws IOException {
        Entry entry = entry(requestPath(input));
        requireConfigAncestorMutable(entry);
        return entry.path();
    }

    private static Path requestPath(String input) throws AccessDeniedException {
        return relativePath(input.equals("/") ? "" : input).normalize();
    }

    private static Path relativePath(String input) throws AccessDeniedException {
        String path = input.replace('\\', '/');
        // Check the raw components before the provider parses the request. An
        // unresolved Win32 suffix must mean the same name to policy and to I/O.
        for (String component : path.split("/", -1)) {
            if (component.equals("..") || ambiguousWindowsName(component)) {
                throw denied();
            }
        }
        Path logical = Path.of(path);
        if (logical.getRoot() != null) {
            throw denied();
        }
        return logical;
    }

    private static boolean ambiguousWindowsName(String component) {
        if (!WINDOWS || component.isEmpty() || component.equals(".")) {
            return false;
        }
        if (component.endsWith(".") || component.endsWith(" ") || component.indexOf(':') >= 0) {
            return true;
        }
        int dot = component.indexOf('.');
        String stem = (dot < 0 ? component : component.substring(0, dot)).stripTrailing().toUpperCase(Locale.ROOT);
        return WINDOWS_DEVICES.contains(stem) || stem.length() == 4
                && (stem.startsWith("COM") || stem.startsWith("LPT"))
                && "123456789¹²³".indexOf(stem.charAt(3)) >= 0;
    }

    private Entry entry(Path logical) throws IOException {
        Path requested = world.resolve(logical);
        if (privateConfigPaths.stream().anyMatch(requested::startsWith)) {
            throw denied();
        }
        Path canonical = resolveExistingPrefix(requested);
        Path canonicalPolicy = policyPath(logical, canonical);
        if (!permitted(logical) || !permitted(canonicalPolicy)) {
            throw denied();
        }
        requirePublicConfigPath(canonical);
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
        requireMutable(source);
        Entry destination = entry(requestPath(to));
        requireMutable(destination);
        if (Files.exists(destination.path(), LinkOption.NOFOLLOW_LINKS)) {
            throw new java.nio.file.FileAlreadyExistsException("The destination already exists");
        }
        boolean movingTree = !isLink(source) && Files.isDirectory(source.path(), LinkOption.NOFOLLOW_LINKS);
        if (movingTree && destination.canonical().startsWith(source.canonical())) {
            throw new FileSystemException(from, to, "Cannot move a directory into itself");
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
                    linked = movingTree
                            ? prospectiveLinkTarget(source.canonical(), destination.canonical(), target.canonical().getParent(), link)
                            : target.canonical().getParent().resolve(link).toRealPath();
                } else if (movingTree && linked.startsWith(source.canonical())) {
                    // A junction's absolute target would stay at its old path.
                    throw denied();
                }
                if (!permitted(policyPath(target.logical(), linked))) {
                    throw denied();
                }
                requirePublicConfigPath(linked);
            }
        }, null);
        return new Rename(source.path(), destination.path());
    }

    private static Path prospectiveLinkTarget(Path source, Path destination, Path futureParent, Path link) throws IOException {
        var remaining = new ArrayDeque<Path>();
        link.forEach(remaining::addLast);
        Path current = link.isAbsolute() ? link.getRoot() : futureParent;
        if (!link.isAbsolute() && link.getRoot() != null) {
            throw denied();
        }
        int followedLinks = 0;
        while (!remaining.isEmpty()) {
            Path component = remaining.removeFirst();
            String name = component.toString();
            if (name.equals(".") || name.isEmpty()) {
                continue;
            }
            if (name.equals("..")) {
                if (current.getParent() != null) {
                    current = current.getParent();
                }
                continue;
            }
            if (ambiguousWindowsName(name)) {
                throw denied();
            }
            Path candidate = current.resolve(component);
            if (candidate.startsWith(source)) {
                throw new NoSuchFileException(candidate.toString());
            }
            // In the prospective tree, read the corresponding entry from its
            // current location. Expand a link before interpreting any later "..".
            Path physical = candidate.startsWith(destination)
                    ? source.resolve(destination.relativize(candidate)) : candidate;
            if (Files.isSymbolicLink(physical)) {
                if (++followedLinks > 40) {
                    throw new FileSystemLoopException(candidate.toString());
                }
                Path nested = Files.readSymbolicLink(physical);
                if (nested.isAbsolute()) {
                    current = nested.getRoot();
                } else if (nested.getRoot() != null) {
                    throw denied();
                }
                for (int i = nested.getNameCount() - 1; i >= 0; i--) {
                    remaining.addFirst(nested.getName(i));
                }
            } else {
                Path real = physical.toRealPath();
                if (!remaining.isEmpty() && !Files.isDirectory(real)) {
                    throw new java.nio.file.NotDirectoryException(candidate.toString());
                }
                if (!real.equals(physical) && real.startsWith(source)) {
                    throw denied();
                }
                current = real.equals(physical) ? candidate : real;
            }
        }
        return current;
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
        requireConfigAncestorMutable(entry);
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

    private void requireConfigAncestorMutable(Entry entry) throws AccessDeniedException {
        Path requested = world.resolve(entry.logical());
        if (privateConfigPaths.stream().anyMatch(config ->
                config.startsWith(requested) || config.startsWith(entry.canonical()))) {
            throw denied();
        }
    }

    private void requirePublicConfigPath(Path canonical) throws IOException {
        if (privateConfigPaths.stream().anyMatch(canonical::startsWith)) {
            throw denied();
        }
        try {
            if (realConfig != null && Files.isSameFile(realConfig, canonical)) {
                throw denied();
            }
        } catch (NoSuchFileException ignored) {
            // A missing entry cannot be a hard link to the configuration.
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
                if (!linked.equals(externalRoot) || !Files.isDirectory(linked, LinkOption.NOFOLLOW_LINKS)) {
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
            if (ambiguousWindowsName(component.toString())) {
                return false;
            }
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
