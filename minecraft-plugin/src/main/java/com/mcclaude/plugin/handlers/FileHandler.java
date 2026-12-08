package com.mcclaude.plugin.handlers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.WebSocketClient;
import org.bukkit.Bukkit;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.logging.Level;

public class FileHandler {

    private final McClaudePlugin plugin;

    public FileHandler(McClaudePlugin plugin) {
        this.plugin = plugin;
    }

    public void handleFileList(String id, JsonObject data, WebSocketClient client) {
        String path = data.has("path") ? data.get("path").getAsString() : "";

        runFileTask(() -> {
            try {
                String validationError = validatePath(path);
                if (validationError != null) {
                    client.sendError(id, validationError);
                    return;
                }

                File dir = resolveFile(path);
                if (!dir.exists()) {
                    client.sendError(id, "Path does not exist: " + path);
                    return;
                }
                if (!dir.isDirectory()) {
                    client.sendError(id, "Path is not a directory: " + path);
                    return;
                }

                File[] files = dir.listFiles();
                JsonObject result = new JsonObject();
                JsonArray entries = new JsonArray();

                if (files != null) {
                    // Sort: directories first, then files, both alphabetical
                    Arrays.sort(files, Comparator
                            .<File, Boolean>comparing(f -> !f.isDirectory())
                            .thenComparing(f -> f.getName().toLowerCase()));

                    for (File file : files) {
                        // Skip blocked files
                        if (isBlockedFile(file.getName())) {
                            continue;
                        }

                        JsonObject entry = new JsonObject();
                        entry.addProperty("name", file.getName());
                        entry.addProperty("type", file.isDirectory() ? "directory" : "file");
                        entry.addProperty("size", file.length());
                        entry.addProperty("modified", file.lastModified());
                        entries.add(entry);
                    }
                }

                result.add("entries", entries);
                result.addProperty("path", path);
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error listing files: " + path, e);
                client.sendError(id, "Error listing files: " + e.getMessage());
            }
        });
    }

    public void handleFileRead(String id, JsonObject data, WebSocketClient client) {
        String path = data.has("path") ? data.get("path").getAsString() : "";

        runFileTask(() -> {
            try {
                String validationError = validatePath(path);
                if (validationError != null) {
                    client.sendError(id, validationError);
                    return;
                }

                File file = resolveFile(path);
                if (!file.exists()) {
                    client.sendError(id, "File does not exist: " + path);
                    return;
                }
                if (!file.isFile()) {
                    client.sendError(id, "Path is not a file: " + path);
                    return;
                }

                // Check file name against blocked list
                if (isBlockedFile(file.getName())) {
                    client.sendError(id, "File is blocked: " + file.getName());
                    return;
                }

                // Check file size
                long fileSizeKb = file.length() / 1024;
                if (fileSizeKb > plugin.getMaxFileSizeKb()) {
                    client.sendError(id, "File too large: " + fileSizeKb + "KB (max: " + plugin.getMaxFileSizeKb() + "KB)");
                    return;
                }

                byte[] rawBytes = Files.readAllBytes(file.toPath());

                JsonObject result = new JsonObject();
                result.addProperty("path", path);
                result.addProperty("size", rawBytes.length);
                result.addProperty("content_base64", Base64.getEncoder().encodeToString(rawBytes));
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error reading file: " + path, e);
                client.sendError(id, "Error reading file: " + e.getMessage());
            }
        });
    }

    public void handleFileWrite(String id, JsonObject data, WebSocketClient client) {
        String path = data.has("path") ? data.get("path").getAsString() : "";
        final String content = data.has("content") ? data.get("content").getAsString() : null;
        final String contentB64 = data.has("content_base64") ? data.get("content_base64").getAsString() : null;
        final String encoding = data.has("encoding") ? data.get("encoding").getAsString() : "utf-8";

        if (content == null && contentB64 == null) {
            client.sendError(id, "No content provided");
            return;
        }

        runFileTask(() -> {
            try {
                String validationError = validatePath(path);
                if (validationError != null) {
                    client.sendError(id, validationError);
                    return;
                }

                File file = resolveFile(path);

                // Check blocked files
                if (isBlockedFile(file.getName())) {
                    client.sendError(id, "File is blocked: " + file.getName());
                    return;
                }

                // Create parent directories if needed
                File parentDir = file.getParentFile();
                if (parentDir != null && !parentDir.exists()) {
                    if (!parentDir.mkdirs()) {
                        client.sendError(id, "Failed to create parent directories for: " + path);
                        return;
                    }
                }

                byte[] fileBytes;
                if (contentB64 != null) {
                    fileBytes = Base64.getDecoder().decode(contentB64);
                } else if ("base64".equals(encoding)) {
                    fileBytes = Base64.getDecoder().decode(content);
                } else {
                    fileBytes = content.getBytes(StandardCharsets.UTF_8);
                }
                Files.write(file.toPath(), fileBytes);

                JsonObject result = new JsonObject();
                result.addProperty("path", path);
                result.addProperty("size", file.length());
                result.addProperty("success", true);
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error writing file: " + path, e);
                client.sendError(id, "Error writing file: " + e.getMessage());
            }
        });
    }

    public void handleFileDelete(String id, JsonObject data, WebSocketClient client) {
        String path = data.has("path") ? data.get("path").getAsString() : "";

        runFileTask(() -> {
            try {
                String validationError = validatePath(path);
                if (validationError != null) {
                    client.sendError(id, validationError);
                    return;
                }

                File file = resolveFile(path, true);
                if (!file.exists()) {
                    client.sendError(id, "File does not exist: " + path);
                    return;
                }

                // Check blocked files
                if (isBlockedFile(file.getName())) {
                    client.sendError(id, "File is blocked: " + file.getName());
                    return;
                }

                boolean deleted;
                if (file.isDirectory()) {
                    deleted = deleteRecursive(file);
                } else {
                    deleted = file.delete();
                }
                if (!deleted) {
                    client.sendError(id, "Failed to delete file: " + path);
                    return;
                }

                JsonObject result = new JsonObject();
                result.addProperty("path", path);
                result.addProperty("success", true);
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error deleting file: " + path, e);
                client.sendError(id, "Error deleting file: " + e.getMessage());
            }
        });
    }

    public void handleMkdir(String id, JsonObject data, WebSocketClient client) {
        String path = data.has("path") ? data.get("path").getAsString() : "";

        runFileTask(() -> {
            try {
                String validationError = validatePath(path);
                if (validationError != null) {
                    client.sendError(id, validationError);
                    return;
                }

                File dir = resolveFile(path);
                if (dir.exists()) {
                    client.sendError(id, "Path already exists: " + path);
                    return;
                }

                boolean created = dir.mkdirs();
                if (!created) {
                    client.sendError(id, "Failed to create directory: " + path);
                    return;
                }

                JsonObject result = new JsonObject();
                result.addProperty("path", path);
                result.addProperty("success", true);
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error creating directory: " + path, e);
                client.sendError(id, "Error creating directory: " + e.getMessage());
            }
        });
    }

    public void handleRename(String id, JsonObject data, WebSocketClient client) {
        String from = data.has("from") ? data.get("from").getAsString() : "";
        String to = data.has("to") ? data.get("to").getAsString() : "";

        runFileTask(() -> {
            try {
                String fromError = validatePath(from);
                if (fromError != null) {
                    client.sendError(id, "Source: " + fromError);
                    return;
                }
                String toError = validatePath(to);
                if (toError != null) {
                    client.sendError(id, "Destination: " + toError);
                    return;
                }

                File srcFile = resolveFile(from, true);
                File destFile = resolveFile(to, true);

                if (!srcFile.exists()) {
                    client.sendError(id, "Source does not exist: " + from);
                    return;
                }
                if (destFile.exists()) {
                    client.sendError(id, "Destination already exists: " + to);
                    return;
                }

                // Create parent dirs if needed
                File destParent = destFile.getParentFile();
                if (destParent != null && !destParent.exists()) {
                    destParent.mkdirs();
                }

                boolean renamed = srcFile.renameTo(destFile);
                if (!renamed) {
                    // renameTo can fail across filesystems, try copy+delete
                    Files.move(srcFile.toPath(), destFile.toPath());
                }

                JsonObject result = new JsonObject();
                result.addProperty("from", from);
                result.addProperty("to", to);
                result.addProperty("success", true);
                client.sendResult(id, result);

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Error renaming: " + from + " -> " + to, e);
                client.sendError(id, "Error renaming: " + e.getMessage());
            }
        });
    }

    private void runFileTask(Runnable action) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            var lock = plugin.getFileLock();
            lock.lock();
            try {
                action.run();
            } finally {
                lock.unlock();
            }
        });
    }

    private String validatePath(String path) {
        try {
            resolveFile(path);
            return null;
        } catch (IOException | IllegalArgumentException e) {
            return "Path denied by McClaude file access policy";
        }
    }

    private File resolveFile(String path) throws IOException {
        return resolveFile(path, false);
    }

    private File resolveFile(String path, boolean changesDirectoryEntry) throws IOException {
        FileAccess access = new FileAccess(plugin.getServer().getWorldContainer().toPath(),
                plugin.getAllowedPaths(), plugin.getBlockedFiles(), plugin.getExternalSkriptRoot());
        Path file = access.mountPath(path);
        if (changesDirectoryEntry && access.protectedAnchor(file)) {
            throw FileAccess.denied();
        }
        return file.toFile();
    }

    /**
     * Checks if a filename is in the blocked files list.
     */
    private boolean deleteRecursive(File file) throws IOException {
        Path path = file.toPath();
        Path parent = path.getParent();
        boolean link = Files.isSymbolicLink(path) || parent != null && !path.toRealPath().equals(
                parent.toRealPath().resolve(path.getFileName()));
        if (file.isDirectory() && !link) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursive(child)) {
                        return false;
                    }
                }
            }
        }
        return Files.deleteIfExists(path);
    }

    private boolean isBlockedFile(String fileName) {
        for (String blocked : plugin.getBlockedFiles()) {
            if (fileName.equalsIgnoreCase(blocked)) {
                return true;
            }
        }
        return false;
    }
}
