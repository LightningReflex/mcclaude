package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Opens every component relative to an already-open directory and refuses links at each hop. */
final class SecureScriptDirectory {
    @FunctionalInterface
    interface Reader<T> {
        T read(InputStream source) throws IOException;
    }

    @FunctionalInterface
    private interface DirectoryAction<T> {
        T run(SecureDirectoryStream<Path> directory) throws IOException;
    }

    private final Path root;
    private final Object rootKey;

    SecureScriptDirectory(Path root) throws IOException {
        this.root = root;
        rootKey = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    boolean supported() throws IOException {
        if (rootKey == null) {
            return false;
        }
        try (DirectoryStream<Path> directory = Files.newDirectoryStream(root.getRoot())) {
            if (!(directory instanceof SecureDirectoryStream<Path> secure)) {
                return false;
            }
            return descend(secure, root.getRoot().relativize(root), current -> rootKey.equals(
                    current.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey()));
        }
    }

    void verifyRoot() throws IOException {
        Object current = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        if (rootKey != null && !rootKey.equals(current)) {
            throw new SkriptFiles.UnsafePath();
        }
    }

    <T> T read(Path relative, Reader<T> reader) throws IOException {
        return withParent(relative, directory -> {
            Path name = relative.getFileName();
            BasicFileAttributes before = regular(directory, name);
            try (InputStream input = Channels.newInputStream(directory.newByteChannel(name,
                    Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
                verifySame(before, regular(directory, name));
                T result = reader.read(input);
                verifySame(before, regular(directory, name));
                return result;
            }
        });
    }

    void move(Path from, Path to, Runnable committed) throws IOException {
        if (!java.util.Objects.equals(from.getParent(), to.getParent())) {
            throw new SkriptFiles.UnsafePath();
        }
        withParent(from, directory -> {
            BasicFileAttributes source = regular(directory, from.getFileName());
            try {
                attributes(directory, to.getFileName());
                throw new FileAlreadyExistsException(to.toString());
            } catch (NoSuchFileException expected) {
                // Both names are in the same pinned directory.
            }
            verifySame(source, regular(directory, from.getFileName()));
            directory.move(from.getFileName(), directory, to.getFileName());
            committed.run();
            verifySame(source, regular(directory, to.getFileName()));
            return null;
        });
    }

    private <T> T withParent(Path relative, DirectoryAction<T> action) throws IOException {
        Path parent = relative.getParent();
        return descend(root, root.getRoot(), directory -> {
            if (rootKey == null || !rootKey.equals(directory.getFileAttributeView(BasicFileAttributeView.class)
                    .readAttributes().fileKey())) {
                throw new SkriptFiles.UnsafePath();
            }
            if (parent == null) {
                return action.run(directory);
            }
            return descend(directory, parent, action);
        });
    }

    private static <T> T descend(Path path, Path filesystemRoot, DirectoryAction<T> action) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(filesystemRoot)) {
            if (!(stream instanceof SecureDirectoryStream<Path> directory)) {
                throw new IOException("Secure directory handles are unavailable");
            }
            return descend(directory, filesystemRoot.relativize(path), action);
        }
    }

    private static <T> T descend(SecureDirectoryStream<Path> start, Path relative, DirectoryAction<T> action) throws IOException {
        List<SecureDirectoryStream<Path>> opened = new ArrayList<>();
        try {
            SecureDirectoryStream<Path> current = start;
            for (Path name : relative) {
                if (!name.toString().isEmpty()) {
                    BasicFileAttributes before = attributes(current, name);
                    if (!before.isDirectory() || before.fileKey() == null) {
                        throw new SkriptFiles.UnsafePath();
                    }
                    current = current.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
                    opened.add(current);
                    Object actual = current.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                    if (!before.fileKey().equals(actual)) {
                        throw new SkriptFiles.UnsafePath();
                    }
                }
            }
            return action.run(current);
        } finally {
            IOException closeFailure = null;
            for (SecureDirectoryStream<Path> directory : opened.reversed()) {
                try {
                    directory.close();
                } catch (IOException e) {
                    if (closeFailure == null) {
                        closeFailure = e;
                    } else {
                        closeFailure.addSuppressed(e);
                    }
                }
            }
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        return directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    private static BasicFileAttributes regular(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        BasicFileAttributes attributes = attributes(directory, name);
        if (!attributes.isRegularFile() || attributes.fileKey() == null) {
            throw new SkriptFiles.UnsafePath();
        }
        return attributes;
    }

    private static void verifySame(BasicFileAttributes before, BasicFileAttributes after) throws IOException {
        if (!before.fileKey().equals(after.fileKey()) || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
            throw new SkriptFiles.UnsafePath();
        }
    }
}
