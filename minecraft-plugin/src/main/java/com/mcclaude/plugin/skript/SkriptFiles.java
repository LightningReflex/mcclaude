package com.mcclaude.plugin.skript;

import com.mcclaude.plugin.files.FileAccess;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class SkriptFiles {
    private final Path configuredRoot;
    private final Path root;
    private final SecureScriptDirectory directory;
    private final FileAccess.ScriptScope scope;

    SkriptFiles(Path configuredRoot) throws IOException {
        this(configuredRoot, null);
    }

    SkriptFiles(Path configuredRoot, FileAccess access) throws IOException {
        this.configuredRoot = configuredRoot.toAbsolutePath().normalize();
        root = this.configuredRoot.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("Skript's scripts root is not a directory");
        }
        directory = new SecureScriptDirectory(root);
        scope = access == null ? null : access.scripts(this.configuredRoot, root);
    }

    Path root() {
        return root;
    }

    static final class UnsafePath extends IOException {
        UnsafePath() {
            super("Script paths cannot use links or traverse outside the scripts folder");
        }
    }

    static Path requestedPath(String input) {
        if (input == null || input.isBlank() || input.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Expected a scripts-folder-relative .sk path");
        }
        try {
            String[] components = input.replace('\\', '/').split("/", -1);
            for (String component : components) {
                if (ignored(component)) {
                    throw new IllegalArgumentException("Invalid script path component");
                }
            }
            Path relative = Path.of(String.join("/", components));
            if (relative.isAbsolute() || !isScript(relative)) {
                throw new IllegalArgumentException("Expected a scripts-folder-relative .sk path");
            }
            return key(relative);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid script path");
        }
    }

    static Path key(Path relative) {
        String name = relative.getFileName().toString();
        if (name.startsWith("-") && !name.startsWith("--") && !ignored(name.substring(1))) {
            Path active = relative.resolveSibling(name.substring(1));
            if (isScript(active)) {
                return active;
            }
        }
        return relative;
    }

    static Path disabledName(Path relative) {
        return relative.resolveSibling("-" + relative.getFileName());
    }

    static boolean disabledDirectory(Path relative) {
        Path parent = relative.getParent();
        if (parent == null) {
            return false;
        }
        for (Path name : parent) {
            if (name.toString().startsWith("-")) {
                return true;
            }
        }
        return false;
    }

    static String display(Path relative) {
        return relative.toString().replace(relative.getFileSystem().getSeparator(), "/");
    }

    static boolean isDisabled(Path relative) {
        return relative.getFileName().toString().startsWith("-") || disabledDirectory(relative);
    }

    List<Path> list() throws IOException {
        verifyRoot();
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (!directory.equals(root) && (ignored(directory.getFileName().toString()) || !visibleDirect(directory)
                        || !mayList(root.relativize(directory)))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile() && isScript(file) && visibleDirect(file) && allowed(root.relativize(file))) {
                    files.add(root.relativize(file));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                if (!file.equals(root) && error instanceof NoSuchFileException) {
                    return FileVisitResult.CONTINUE;
                }
                throw error;
            }
        });
        verifyRoot();
        return files;
    }

    void verifyRoot() throws IOException {
        if (!configuredRoot.toRealPath().equals(root)) {
            throw new UnsafePath();
        }
        directory.verifyRoot();
    }

    // Skript can store either canonical files or paths under its configured (symlinked) root.
    Path runtimePath(Path file, String sourceName, Path only) throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        if (sourceName != null && !configuredRoot.equals(root)) {
            try {
                Path name = Path.of(sourceName);
                Path source = configuredRoot.resolve(name).normalize();
                // Skript 2.17.2 records the lexical relative name even when it canonicalizes
                // the Config file incorrectly after traversing the linked root and "..".
                if (!name.isAbsolute() && source.startsWith(root) && configuredRoot.relativize(source).equals(name)) {
                    absolute = source;
                }
            } catch (InvalidPathException e) {
                // Continue with the file supplied by the registry.
            }
        }
        Path relative;
        if (absolute.startsWith(root)) {
            relative = root.relativize(absolute);
        } else if (absolute.startsWith(configuredRoot)) {
            relative = configuredRoot.relativize(absolute);
        } else {
            return null;
        }
        for (Path part : relative) {
            if (ignored(part.toString())) {
                return null;
            }
        }
        if (!isScript(relative) || !allowed(relative) || (only != null && !key(relative).equals(only))) {
            return null;
        }
        try {
            Path location = checkedPath(relative);
            if (sourceName == null && Files.isDirectory(location, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return relative;
        } catch (UnsafePath e) {
            return null;
        }
    }

    private Path checkedPath(Path relative) throws IOException {
        Path current = root;
        for (Path component : relative) {
            current = current.resolve(component);
            try {
                Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!visibleDirect(current)) {
                    throw new UnsafePath();
                }
            } catch (NoSuchFileException e) {
                // Missing paths are needed to report scripts that remain in Skript's registry.
                return root.resolve(relative);
            }
        }
        return current;
    }

    private Path matchingFile(Path relative) throws IOException {
        Path file = checkedPath(relative);
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || Files.isHidden(file)) {
                throw new IllegalArgumentException("Expected a regular, visible .sk file");
            }
            return file;
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    boolean exists(Path relative) throws IOException {
        return matchingFile(relative) != null;
    }

    boolean visibleFile(Path relative) throws IOException {
        try {
            return allowed(relative) && exists(relative);
        } catch (UnsafePath | IllegalArgumentException ignored) {
            return false;
        }
    }

    void move(Path from, Path to, Runnable committed) throws IOException {
        require(from);
        require(to);
        verifyRoot();
        regularFile(from);
        directory.move(from, to, committed);
    }

    <T> T read(Path relative, SecureScriptDirectory.Reader<T> reader) throws IOException {
        require(relative);
        verifyRoot();
        regularFile(relative);
        return directory.read(relative, reader);
    }

    boolean supportsSecureChanges() {
        try {
            return directory.supported();
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    boolean mayList(Path relative) {
        return scope == null || scope.traverse(relative);
    }

    boolean allowed(Path relative) {
        return scope == null || scope.contains(relative);
    }

    void require(Path relative) throws IOException {
        if (!allowed(relative)) {
            throw FileAccess.denied();
        }
    }

    Path regularFile(Path relative) throws IOException {
        Path file = matchingFile(relative);
        if (file == null) {
            throw new NoSuchFileException(display(relative));
        }
        return file;
    }

    boolean canLoad() {
        // Skript 2.17.2 relativizes the canonical source against the configured root.
        // Windows Path.relativize does not support paths on different volumes.
        return configuredRoot.getRoot().equals(root.getRoot());
    }

    private static boolean isDirect(Path file) throws IOException {
        // The real-path comparison also detects Windows junctions.
        return !Files.isSymbolicLink(file) && file.toRealPath().equals(file);
    }

    private static boolean visibleDirect(Path file) throws IOException {
        try {
            return !Files.isHidden(file) && isDirect(file);
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    private static boolean isScript(Path path) {
        String name = path.getFileName().toString();
        return !ignored(name) && name.length() > 3 && name.toLowerCase(Locale.ROOT).endsWith(".sk");
    }

    private static boolean ignored(String name) {
        return name.isBlank() || name.startsWith(".") || name.startsWith("#")
                || name.startsWith("~") || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || (FileSystems.getDefault().getSeparator().equals("\\")
                    && (name.endsWith(".") || !name.equals(name.stripTrailing())));
    }
}
