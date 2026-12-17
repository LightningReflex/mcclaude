package com.mcclaude.plugin.files;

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
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The mount and Skript tools use the same path and filename policy. */
public final class FileAccess {
    private static final Path SCRIPTS_ALIAS = Path.of("plugins", "Skript", "scripts");
    private static final boolean WINDOWS = FileSystems.getDefault().getSeparator().equals("\\");
    private static final Set<String> WINDOWS_DEVICES = Set.of("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$");
    private record Entry(Path logical, Path path, Path canonical) {}
    record VisibleChild(String name, Path statPath) {}
    record Rename(Path source, Path destination) {}

    @FunctionalInterface
    private interface EntryCheck {
        void check(Entry entry) throws IOException;
    }

    @FunctionalInterface
    interface JunctionTarget {
        Path read(Path path) throws IOException;
    }

    private static final class JunctionInspectionException extends IOException {
        JunctionInspectionException(Path path, IOException cause) {
            super("Cannot inspect the directory reparse point for " + path, cause);
        }
    }

    private final Path world;
    private final List<Path> allowed;
    private final boolean unrestricted;
    private final List<String> blocked;
    private final Path externalRoot;
    private final List<Path> privateConfigPaths;
    private final Path realConfig;

    public FileAccess(Path world, List<String> allowedPaths, List<String> blocked, Path externalRoot,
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

    List<VisibleChild> visibleChildren(String input) throws IOException {
        Entry parent = entry(requestPath(input));
        List<VisibleChild> visible = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(parent.path())) {
            for (Path child : children) {
                try {
                    Path name = child.getFileName();
                    Entry authorized = entry(parent.logical().resolve(name));
                    visible.add(new VisibleChild(name.toString(), authorized.canonical()));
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
        return preflightRename(from, to, WindowsJunction::target);
    }

    Rename preflightRename(String from, String to, JunctionTarget junctionTarget) throws IOException {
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
        DirectoryMove move = movingTree ? new DirectoryMove(source.canonical(), destination.canonical(), junctionTarget) : null;
        Map<Path, Path> directoryLinks = new HashMap<>();
        walk(source, child -> {
            requireMutable(child);
            Path relative = source.logical().relativize(child.logical());
            Entry target = entry(destination.logical().resolve(relative));
            requireMutable(target);
            if (isLink(child)) {
                Path linked = child.canonical();
                if (move != null) {
                    linked = move.resolveLink(target.canonical().getParent(), target.canonical().getFileName());
                } else if (Files.isSymbolicLink(child.path())) {
                    Path link = Files.readSymbolicLink(child.path());
                    linked = target.canonical().getParent().resolve(link).toRealPath();
                }
                if (!permitted(policyPath(target.logical(), linked))) {
                    throw denied();
                }
                requirePublicConfigPath(linked);
                if (move != null && move.isDirectory(linked)) {
                    directoryLinks.put(target.canonical(), linked);
                }
            }
        }, null);
        // A cycle through the moved tree must return from a directory link's
        // target to the future directory that contains that link.
        for (var link : directoryLinks.entrySet()) {
            rejectAncestryCycle(move, directoryLinks, link.getKey(), link.getValue());
        }
        if (move != null) {
            rejectCyclesThroughStationaryLinks(move, directoryLinks);
        }
        return new Rename(source.path(), destination.path());
    }

    private void rejectCyclesThroughStationaryLinks(DirectoryMove move, Map<Path, Path> links) throws IOException {
        // A link outside the moved tree can become usable when the destination appears.
        var pending = new ArrayDeque<Path>();
        pending.add(world);
        while (!pending.isEmpty()) {
            Path directory = pending.removeFirst();
            try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
                for (Path child : children) {
                    if (child.equals(move.source()) || !canTraverse(world.relativize(child))
                            || privateConfigPaths.stream().anyMatch(child::startsWith)) {
                        continue;
                    }
                    BasicFileAttributes attrs;
                    try {
                        attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (AccessDeniedException | NoSuchFileException ignored) {
                        continue;
                    }
                    if (attrs.isSymbolicLink() || isDirectoryReparsePoint(attrs)) {
                        Path target = reachableDirectory(move, directory, child, child);
                        if (target != null && move.isDirectory(target) && !currentlyResolvesTo(child, target)) {
                            rejectAncestryCycle(move, links, child, target);
                        }
                    } else if (attrs.isDirectory()) {
                        pending.add(child);
                    }
                }
            } catch (AccessDeniedException | NoSuchFileException ignored) {
                // This directory cannot be traversed from the mount.
            }
        }
    }

    private static boolean currentlyResolvesTo(Path link, Path target) {
        try {
            return link.toRealPath().equals(target);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean isDirectoryReparsePoint(BasicFileAttributes attrs) {
        return WINDOWS && attrs.isOther() && attrs.isDirectory();
    }

    private void rejectAncestryCycle(DirectoryMove move, Map<Path, Path> links, Path link, Path target) throws IOException {
        Path parent = link.getParent();
        var pending = new ArrayDeque<Path>();
        var visited = new HashSet<Path>();
        pending.add(target);
        while (!pending.isEmpty()) {
            Path directory = pending.removeFirst();
            if (parent.startsWith(directory)) {
                throw new FileSystemLoopException(link.toString());
            }
            if (!visited.add(directory)) {
                continue;
            }
            if (move.destination().startsWith(directory) && !move.destination().equals(directory)) {
                Path added = directory.resolve(directory.relativize(move.destination()).getName(0));
                if ((added.equals(move.destination()) || move.newParents().contains(added))
                        && permitted(world.relativize(added))) {
                    pending.add(added);
                }
            }
            if (move.newParents().contains(directory)) {
                continue;
            }
            try (DirectoryStream<Path> children = Files.newDirectoryStream(move.physicalPath(directory))) {
                for (Path physical : children) {
                    Path child = directory.resolve(physical.getFileName());
                    Path next = directory.startsWith(move.destination())
                            ? links.getOrDefault(child, child) : reachableDirectory(move, directory, child, physical);
                    if (next != null && move.isDirectory(next)) {
                        pending.add(next);
                    }
                }
            } catch (AccessDeniedException ignored) {
                // The mount cannot list this directory and traverse its children.
            }
        }
    }

    private Path reachableDirectory(DirectoryMove move, Path directory, Path child, Path physical) throws IOException {
        if (child.equals(move.source()) || !permitted(world.relativize(child))
                || !Files.isDirectory(physical, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(physical)) {
            return null;
        }
        try {
            Path target = move.resolveLink(directory, child.getFileName());
            if (target.startsWith(world) && permitted(policyPath(world.relativize(child), target))) {
                requirePublicConfigPath(target);
                return target;
            }
        } catch (JunctionInspectionException e) {
            throw e;
        } catch (IOException ignored) {
            // A stationary entry that still cannot be resolved contributes no traversal edge.
        }
        return null;
    }

    record DirectoryMove(Path source, Path destination, Set<Path> newParents, JunctionTarget junctionTarget) {
        DirectoryMove(Path source, Path destination) throws IOException {
            this(source, destination, WindowsJunction::target);
        }

        DirectoryMove(Path source, Path destination, JunctionTarget junctionTarget) throws IOException {
            this(source, destination, missingParents(destination), junctionTarget);
        }

        private Path inspectJunction(Path path) throws JunctionInspectionException {
            try {
                return junctionTarget.read(path);
            } catch (IOException e) {
                throw new JunctionInspectionException(path, e);
            }
        }

        private static Set<Path> missingParents(Path destination) throws IOException {
            var missing = new HashSet<Path>();
            for (Path parent = destination.getParent(); parent != null; parent = parent.getParent()) {
                try {
                    if (!Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                        throw new NotDirectoryException(parent.toString());
                    }
                    break;
                } catch (NoSuchFileException e) {
                    missing.add(parent);
                }
            }
            return Set.copyOf(missing);
        }

        private Path physicalPath(Path future) throws IOException {
            if (future.startsWith(source)) {
                throw new NoSuchFileException(future.toString());
            }
            return future.startsWith(destination) ? source.resolve(destination.relativize(future)) : future;
        }

        private boolean isDirectory(Path future) throws IOException {
            return newParents.contains(future) || Files.isDirectory(physicalPath(future), LinkOption.NOFOLLOW_LINKS);
        }

        Path resolveLink(Path futureParent, Path link) throws IOException {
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
                if (newParents.contains(candidate)) {
                    current = candidate;
                    continue;
                }
                // In the prospective tree, read the corresponding entry from its
                // current location. Expand a link before interpreting any later "..".
                Path physical = physicalPath(candidate);
                BasicFileAttributes attrs = Files.readAttributes(physical, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                Path nested = attrs.isSymbolicLink() ? Files.readSymbolicLink(physical)
                        : isDirectoryReparsePoint(attrs) ? inspectJunction(physical) : null;
                if (nested != null) {
                    if (++followedLinks > 40) {
                        throw new FileSystemLoopException(candidate.toString());
                    }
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
                        throw new NotDirectoryException(candidate.toString());
                    }
                    if (!real.equals(physical) && real.startsWith(source)) {
                        throw denied();
                    }
                    current = real.equals(physical) ? candidate : real;
                }
            }
            return current;
        }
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

    public ScriptScope scripts(Path configured, Path real) throws IOException {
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
            if (!linked.startsWith(world)) {
                Path relative = SCRIPTS_ALIAS.relativize(logical);
                if (!linked.equals(externalRoot) || !Files.isDirectory(linked, LinkOption.NOFOLLOW_LINKS)
                        || !canonical.equals(linked.resolve(relative))) {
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

    public static AccessDeniedException denied() {
        return new AccessDeniedException("Denied by McClaude file access policy");
    }

    public final class ScriptScope {
        private final Path alias;
        private final Path canonicalPolicy;

        private ScriptScope(Path alias, Path canonicalPolicy) {
            this.alias = alias;
            this.canonicalPolicy = canonicalPolicy;
        }

        public boolean contains(Path relative) {
            return permitted(alias.resolve(relative)) && permitted(canonicalPolicy.resolve(relative));
        }

        public boolean traverse(Path relative) {
            return canTraverse(alias.resolve(relative)) && canTraverse(canonicalPolicy.resolve(relative));
        }
    }
}
