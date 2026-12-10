package com.mcclaude.plugin.handlers;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.extension.platform.Capability;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static com.mcclaude.plugin.handlers.WorldEditOperationRegistry.Evidence.*;
import static com.mcclaude.plugin.handlers.WorldEditOperations.*;
import static com.mcclaude.plugin.handlers.WorldEditPlan.*;

/** I/O runs on a bounded worker slot. Only the server thread publishes decoded clipboards. */
final class WorldEditSchematicService {
    private record Settings(Path root, int version, Object editor, long revision) {}
    private record Outcome(WorldEditOperationRegistry.Evidence evidence, String detail,
                           WorldEditClipboards.Blocks blocks, boolean saved) {}

    private final McClaudePlugin plugin;
    private final WorldEditOperationRegistry registry;
    private final WorldEditPlanService plans;
    private final AtomicBoolean ioBusy = new AtomicBoolean();
    private volatile boolean closed;
    private Pending waiting;

    WorldEditSchematicService(McClaudePlugin plugin, WorldEditOperationRegistry registry, WorldEditPlanService plans) {
        this.plugin = plugin;
        this.registry = registry;
        this.plans = plans;
    }

    private Settings settings() {
        var editor = WorldEditAccess.inspect(plugin, plugin.getWorldEditInventory());
        if (closed || !editor.canEdit()) throw invalid("A verified, enabled schematic backend is required.");
        var we = WorldEdit.getInstance();
        int dataVersion = we.getPlatformManager().queryCapability(Capability.WORLD_EDITING).getDataVersion();
        if (dataVersion <= 0) throw invalid("The editor could not verify the current Minecraft data version.");
        return new Settings(we.getWorkingDirectoryPath(we.getConfiguration().saveDir), dataVersion,
                editor.backend(), plugin.getWorldEditPolicyRevision());
    }

    void list(JsonObject input, Consumer<JsonObject> reply) {
        Settings setting;
        try {
            fields(input);
            setting = settings();
        } catch (RuntimeException | LinkageError e) {
            reply.accept(ToolResponse.error("worldedit_schematic_unavailable", "Could not resolve the configured schematic directory."));
            return;
        }
        if (!ioBusy.compareAndSet(false, true)) {
            reply.accept(busy());
            return;
        }
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    if (closed || plugin.getWorldEditPolicyRevision() != setting.revision()) {
                        reply.accept(error("worldedit_schematic_unavailable"));
                        return;
                    }
                    var result = SchematicFiles.list(setting.root());
                    result.addProperty("success", true);
                    reply.accept(result);
                } catch (IOException | RuntimeException | LinkageError e) {
                    reply.accept(error("worldedit_schematic_unavailable"));
                } finally {
                    ioBusy.set(false);
                }
            });
        } catch (RuntimeException e) {
            ioBusy.set(false);
            reply.accept(error("worldedit_schematic_unavailable"));
        }
    }

    JsonObject start(String owner, String type, JsonObject input) {
        boolean save = type.equals(SAVE);
        try {
            if (save) fields(input, "name", "clipboard_id", "idempotency_key", "timeout_ms", "epoch");
            else fields(input, "name", "idempotency_key", "timeout_ms", "epoch");
            String name = string(input, "name");
            String key = string(input, "idempotency_key");
            String epoch = string(input, "epoch");
            String clipId = save ? string(input, "clipboard_id") : "";
            var timeout = Duration.ofMillis(integer(input.get("timeout_ms"), 250, WorldEditPlanService.MAX_TIMEOUT));
            if (!registry.epoch().equals(epoch)) return error("worldedit_operation_epoch_unavailable");
            if (!SchematicFiles.validName(name) || !key.matches(WorldEditOperationRegistry.UUID_TEXT)
                    || save && !WorldEditClipboards.validId(clipId)) return error("worldedit_schematic_invalid");
            String reference = type + ":" + name + ":" + clipId;
            var retry = registry.retry(owner, key, reference, timeout);
            if (retry != null) return admission(retry);
            WorldEditClipboards.Clip clip = save ? plans.clipboards.owned(owner, clipId) : null;
            if (save && clip == null) return error("worldedit_clipboard_unavailable");
            var setting = settings();
            if (!ioBusy.compareAndSet(false, true)) return busy();
            boolean transferred = false;
            try {
                String digest = WorldEditOperationAuth.digest(reference + "\n" + setting.version() + "\n" + setting.revision());
                var accepted = registry.admit(owner, key, digest, reference, timeout, plugin.getWorldEditMaxConcurrentOperations());
                if (accepted.lease() == null) return admission(accepted);
                var pending = new Pending(owner, name, accepted.lease(), setting, clip);
                waiting = pending;
                try {
                    plugin.getServer().getScheduler().runTaskAsynchronously(plugin, pending::run);
                    transferred = true;
                } catch (RuntimeException e) {
                    waiting = null;
                    if (pending.lease.claim()) pending.lease.settle(FAILED, 0, "schematic_scheduling_failed");
                    return result(registry.lookup(owner, accepted.operation().operationId(), false), false);
                }
                return admission(accepted);
            } finally {
                if (!transferred) ioBusy.set(false);
            }
        } catch (IllegalArgumentException ex) {
            return ToolResponse.error("worldedit_schematic_invalid", ex.getMessage());
        } catch (RuntimeException | LinkageError ex) {
            return error("worldedit_schematic_unavailable");
        }
    }

    private static JsonObject admission(WorldEditOperationRegistry.Admission admission) {
        if (admission.error() != null) return error(admission.error());
        return result(new WorldEditOperationRegistry.Lookup(admission.operation(), null), false);
    }

    private static JsonObject error(String code) {
        return ToolResponse.error(code, switch (code) {
            case "worldedit_operation_epoch_unavailable" -> "The server lifetime changed. Check capabilities before starting again.";
            case "worldedit_clipboard_unavailable" -> "Clipboard expired or is unavailable to this installation.";
            case "worldedit_schematic_invalid" -> "Invalid schematic action or file name.";
            default -> "The schematic request could not be completed.";
        });
    }

    private static JsonObject busy() {
        return ToolResponse.error("worldedit_operation_busy", "The schematic I/O slot is occupied.");
    }

    void tick() {
        var pending = waiting;
        if (pending == null) return;
        synchronized (pending) {
            var outcome = pending.output;
            if (outcome == null) return;
            waiting = null;
            try {
                if (outcome.blocks == null) {
                    pending.finish(outcome, null);
                } else if (pending.stopped()) {
                    pending.finish(new Outcome(STOPPED, "stop_requested", null, false), null);
                } else {
                    if (!pending.setting.equals(settings()) || outcome.blocks.size().volume() > plans.maxVolume()) {
                        pending.finish(new Outcome(FAILED, "schematic_prerequisites_changed", null, false), null);
                        return;
                    }
                    var states = WorldEditClipboards.validatePalette(outcome.blocks.palette()).stream()
                            .map(block -> block.getAsString()).toList();
                    if (new HashSet<>(states).size() != states.size()) throw invalid("Schematic palette contains aliased states.");
                    if (pending.stopped()) {
                        pending.finish(new Outcome(STOPPED, "stop_requested", null, false), null);
                        return;
                    }
                    var blocks = new WorldEditClipboards.Blocks(outcome.blocks.size(), states, outcome.blocks.indices());
                    var clip = plans.clipboards.publish(pending.owner, blocks, pending.name);
                    pending.finish(clip == null ? new Outcome(FAILED, "clipboard_capacity", null, false) : outcome, clip);
                }
            } catch (RuntimeException | LinkageError e) {
                pending.finish(new Outcome(FAILED, "schematic_state_unsupported", null, false), null);
            } finally {
                ioBusy.set(false);
            }
        }
    }

    void shutdown() {
        closed = true;
        var pending = waiting;
        if (pending == null) return;
        synchronized (pending) {
            waiting = null;
            if (pending.output != null) {
                var outcome = pending.output;
                pending.finish(outcome.saved ? outcome : new Outcome(STOPPED, "plugin_disabled", null, false), null);
                ioBusy.set(false);
            }
        }
    }

    private final class Pending {
        final String owner;
        final String name;
        final WorldEditOperationRegistry.Lease lease;
        final Settings setting;
        final WorldEditClipboards.Clip clip;
        Outcome output;

        Pending(String owner, String name, WorldEditOperationRegistry.Lease lease, Settings setting, WorldEditClipboards.Clip clip) {
            this.owner = owner;
            this.name = name;
            this.lease = lease;
            this.setting = setting;
            this.clip = clip;
        }

        boolean stopped() { return closed || lease.stopRequested(); }
        boolean mayCommit() {
            if (stopped() || plugin.getWorldEditPolicyRevision() != setting.revision()) return false;
            var check = plugin.getServer().getScheduler().callSyncMethod(plugin,
                    () -> !stopped() && setting.equals(settings()));
            try {
                return check.get(2, TimeUnit.SECONDS) && !stopped()
                        && plugin.getWorldEditPolicyRevision() == setting.revision();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ex) {
                return false;
            } finally {
                check.cancel(false);
            }
        }

        void run() {
            Outcome outcome;
            if (!lease.claim() || stopped()) {
                outcome = new Outcome(STOPPED, "stop_requested", null, false);
            } else {
                try {
                    if (clip == null) {
                        var blocks = SpongeSchematic.read(SchematicFiles.read(setting.root(), name), setting.version());
                        outcome = new Outcome(COMPLETED, null, blocks, false);
                    } else {
                        var bytes = SpongeSchematic.write(clip.blocks(), setting.version());
                        if (SchematicFiles.save(setting.root(), name, bytes, this::mayCommit)) {
                            outcome = new Outcome(COMPLETED, null, null, true);
                        } else outcome = new Outcome(STOPPED, "schematic_commit_stopped", null, false);
                    }
                } catch (FileAlreadyExistsException e) {
                    outcome = new Outcome(FAILED, "schematic_already_exists", null, false);
                } catch (IOException | RuntimeException | LinkageError ex) {
                    outcome = new Outcome(FAILED, "schematic_io_or_format_unsupported", null, false);
                }
            }
            synchronized (this) {
                if (closed) {
                    finish(outcome.saved ? outcome : new Outcome(STOPPED, "plugin_disabled", null, false), null);
                    ioBusy.set(false);
                } else output = outcome;
            }
        }

        void finish(Outcome outcome, WorldEditClipboards.Clip published) {
            lease.settle(outcome.evidence, 0, outcome.detail,
                    published == null ? null : published.id(),
                    outcome.saved || published != null ? name : null);
        }
    }
}
