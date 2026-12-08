package com.mcclaude.plugin.handlers;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Reuse the same private pathname even when Bukkit creates a new adapter in this JVM. */
final class SkriptCarrier {
    private static final String CONTENT = "# McClaude load carrier\n";

    static Path prepare(Path temp) throws IOException {
        ProcessHandle process = ProcessHandle.current();
        long start = process.info().startInstant().orElseThrow(() -> new IOException("Unknown process start")).toEpochMilli();
        Path directory = temp.resolve("mcclaude-skript-" + process.pid() + "-" + start);
        Path file = directory.resolve("carrier.sk");
        var owner = temp.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        Set<PosixFilePermission> directoryMode = PosixFilePermissions.fromString("rwx------");
        Set<PosixFilePermission> fileMode = PosixFilePermissions.fromString("rw-------");
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(directoryMode));
        } catch (FileAlreadyExistsException ignored) {
            // A previous enable cycle may already own the carrier.
        }
        PosixFileAttributes directoryAttrs = Files.readAttributes(directory, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!directoryAttrs.isDirectory() || !directoryAttrs.owner().equals(owner)
                || !directoryAttrs.permissions().equals(directoryMode) || !directory.toRealPath().equals(directory)) {
            throw new IOException("The loader carrier directory is not private");
        }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(fileMode));
            Files.writeString(file, CONTENT);
        } catch (FileAlreadyExistsException ignored) {
            // Validate ownership, type, permissions and contents before reuse.
        }
        PosixFileAttributes fileAttrs = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!fileAttrs.isRegularFile() || !fileAttrs.owner().equals(owner)
                || !fileAttrs.permissions().equals(fileMode) || !Files.readString(file).equals(CONTENT)) {
            throw new IOException("The loader carrier is not private");
        }
        // Skript tracks the original path and untracks the replacement Config. Keep the
        // pathname stable until process exit so disable/re-enable cannot add another key.
        directory.toFile().deleteOnExit();
        file.toFile().deleteOnExit();
        return file;
    }

    private SkriptCarrier() {}
}
