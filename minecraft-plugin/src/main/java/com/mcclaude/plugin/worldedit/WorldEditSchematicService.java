package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.McClaudePlugin;
import com.mcclaude.plugin.rpc.ToolResponse;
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

import static com.mcclaude.plugin.worldedit.WorldEditOperationRegistry.Evidence.*;
import static com.mcclaude.plugin.worldedit.WorldEditOperations.*;
import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** I/O runs on a bounded worker slot. Only the server thread publishes decoded clipboards. */
final class WorldEditSchematicService {
    private static final long HEALTH_TTL = Duration.ofSeconds(5).toNanos();
    private record Settings(Path root, int version, Object editor, long revision) {}
    private record RootObservation(Settings settings, SchematicFiles.Health health, long observedAt) {}
    private record Outcome(WorldEditOperationRegistry.Evidence evidence, String detail,
                           WorldEditClipboards.Blocks blocks, boolean saved) {}

    private final McClaudePlugin plugin;
    private final WorldEditOperationRegistry registry;
    private final WorldEditPlanService plans;
    private final AtomicBoolean ioBusy = new AtomicBoolean();
    private final AtomicBoolean probeBusy = new AtomicBoolean();
    private volatile RootObservation rootObservation;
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

    void describe(JsonObject tools, JsonObject files, boolean canEdit) {
        SchematicFiles.Health health;
        if (!canEdit) {
            health = new SchematicFiles.Health("worldedit_edit_backend_unavailable", "worldedit_edit_backend_unavailable");
        } else {
            try {
                health = observed(settings());
            } catch (RuntimeException | LinkageError e) {
                health = new SchematicFiles.Health("worldedit_schematic_root_inaccessible", "worldedit_schematic_root_inaccessible");
            }
        }
        for (String tool : new String[]{LIST, LOAD, SAVE}) {
            String reason = tool.equals(SAVE) ? health.writeReason() : health.readReason();
            var status = new JsonObject();
            status.addProperty("available", reason == null);
            status.addProperty("unavailable_reason", reason);
            status.addProperty("requires_installation_identity", true);
            tools.add(tool, status);
        }
        files.addProperty("root_probe_max_age_seconds", HEALTH_TTL / 1_000_000_000);
        files.addProperty("root_read_unavailable_reason", health.readReason());
        files.addProperty("root_write_unavailable_reason", health.writeReason());
        files.addProperty("darwin_verified", SchematicFiles.darwinVerified());
    }

    private SchematicFiles.Health observed(Settings setting) {
        if (SchematicFiles.platformReason() != null) {
            String reason = SchematicFiles.platformReason();
            return new SchematicFiles.Health(reason, reason);
        }
        var known = rootObservation;
        if (known != null && known.settings.equals(setting) && System.nanoTime() - known.observedAt < HEALTH_TTL) return known.health;
        if (probeBusy.compareAndSet(false, true)) {
            try {
                plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                    try {
                        probe(setting);
                    } finally {
                        probeBusy.set(false);
                    }
                });
            } catch (RuntimeException e) {
                probeBusy.set(false);
                return new SchematicFiles.Health("worldedit_schematic_root_inaccessible", "worldedit_schematic_root_inaccessible");
            }
        }
        return new SchematicFiles.Health("worldedit_schematic_root_pending", "worldedit_schematic_root_pending");
    }

    private SchematicFiles.Health probe(Settings setting) {
        long began = System.nanoTime();
        var health = SchematicFiles.probe(setting.root());
        synchronized (this) {
            if (rootObservation == null || began - rootObservation.observedAt >= 0) {
                rootObservation = new RootObservation(setting, health, began);
            }
        }
        return health;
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
                    var health = probe(setting);
                    if (health.readReason() != null) {
                        reply.accept(error(health.readReason()));
                        return;
                    }
                    var result = SchematicFiles.list(setting.root());
                    result.addProperty("success", true);
                    reply.accept(result);
                } catch (DarwinSchematicIo.MountPolicyException e) {
                    reply.accept(error(e.reason()));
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
            String platform = SchematicFiles.platformReason();
            if (platform != null) return error(platform);
            if (!ioBusy.compareAndSet(false, true)) return busy();
            boolean transferred = false;
            WorldEditClipboards.Pin pin = null;
            WorldEditClipboards.Budget budget = null;
            try {
                if (save) {
                    pin = plans.clipboards.pin(clip);
                    if (pin == null) return error("worldedit_clipboard_unavailable");
                } else {
                    budget = plans.clipboards.reserve(plans.maxVolume(), 0);
                    if (budget == null) return error("worldedit_clipboard_capacity");
                }
                String digest = WorldEditOperationAuth.digest(reference + "\n" + setting.version() + "\n" + setting.revision());
                var accepted = registry.admit(owner, key, digest, reference, timeout, plugin.getWorldEditMaxConcurrentOperations());
                if (accepted.lease() == null) return admission(accepted);
                var pending = new Pending(owner, name, accepted.lease(), setting, clip, pin, budget, plans.maxVolume());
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
                if (!transferred) {
                    if (pin != null) pin.close();
                    if (budget != null) budget.close();
                    ioBusy.set(false);
                }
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
            case "worldedit_schematic_darwin_unverified" -> "Schematic I/O on macOS requires a native Apple Silicon JVM.";
            case "worldedit_schematic_darwin_ownership_ignored" -> "The Darwin volume is mounted with ownership checks disabled.";
            case "worldedit_schematic_darwin_ownership_unverified" -> "Could not verify ownership enforcement on the pinned Darwin volume.";
            case "worldedit_schematic_darwin_volume_unsupported" -> "Darwin schematic I/O requires a local APFS volume.";
            case "worldedit_schematic_root_missing" -> "The editor's configured schematic directory does not exist.";
            case "worldedit_schematic_root_inaccessible" -> "The editor's configured schematic directory could not be verified and read.";
            case "worldedit_schematic_root_not_writable" -> "The editor's configured schematic directory is not writable.";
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
                    if (!pending.lease.beginPublication()) {
                        pending.finish(new Outcome(STOPPED, "stop_requested", null, false), null);
                        return;
                    }
                    var clip = plans.clipboards.publish(pending.owner, blocks, pending.name, pending.budget);
                    pending.finish(clip == null ? new Outcome(FAILED, "clipboard_capacity", null, false) : outcome, clip);
                }
            } catch (RuntimeException | LinkageError e) {
                pending.finish(new Outcome(FAILED, "schematic_state_unsupported", null, false), null);
            } finally {
                pending.release();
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
                pending.finish(outcome.blocks == null ? outcome : new Outcome(STOPPED, "plugin_disabled", null, false), null);
                pending.release();
                ioBusy.set(false);
            } else if (!pending.started) {
                pending.release();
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
        final WorldEditClipboards.Pin pin;
        final WorldEditClipboards.Budget budget;
        final int reservedVolume;
        boolean started;
        Outcome output;

        Pending(String owner, String name, WorldEditOperationRegistry.Lease lease, Settings setting,
                WorldEditClipboards.Clip clip, WorldEditClipboards.Pin pin, WorldEditClipboards.Budget budget, int reservedVolume) {
            this.owner = owner;
            this.name = name;
            this.lease = lease;
            this.setting = setting;
            this.clip = clip;
            this.pin = pin;
            this.budget = budget;
            this.reservedVolume = reservedVolume;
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
            synchronized (this) {
                if (closed) return;
                started = true;
            }
            Outcome outcome;
            if (!lease.claim() || stopped()) {
                outcome = new Outcome(STOPPED, "stop_requested", null, false);
            } else {
                try {
                    var health = probe(setting);
                    String unavailable = clip == null ? health.readReason() : health.writeReason();
                    if (unavailable != null) {
                        outcome = new Outcome(FAILED, unavailable, null, false);
                    } else if (clip == null) {
                        var blocks = SpongeSchematic.read(SchematicFiles.read(setting.root(), name), setting.version(), reservedVolume);
                        outcome = new Outcome(COMPLETED, null, blocks, false);
                    } else {
                        var bytes = SpongeSchematic.write(clip.blocks(), setting.version());
                        var publication = SchematicFiles.save(setting.root(), name, bytes, this::mayCommit, lease::beginPublication);
                        if (publication.committed()) {
                            outcome = new Outcome(COMPLETED, publication.detail(), null, true);
                        } else outcome = new Outcome(STOPPED, "schematic_commit_stopped", null, false);
                    }
                } catch (FileAlreadyExistsException e) {
                    outcome = new Outcome(FAILED, "schematic_already_exists", null, false);
                } catch (DarwinSchematicIo.MountPolicyException ex) {
                    outcome = new Outcome(FAILED, ex.reason(), null, false);
                } catch (IOException | RuntimeException | LinkageError ex) {
                    outcome = new Outcome(FAILED, "schematic_io_or_format_unsupported", null, false);
                }
            }
            synchronized (this) {
                if (closed) {
                    finish(outcome.blocks == null ? outcome : new Outcome(STOPPED, "plugin_disabled", null, false), null);
                    release();
                    ioBusy.set(false);
                } else output = outcome;
            }
        }

        void release() {
            if (pin != null) pin.close();
            if (budget != null) budget.close();
        }

        void finish(Outcome outcome, WorldEditClipboards.Clip published) {
            lease.settle(outcome.evidence, 0, outcome.detail,
                    published == null ? null : published.id(),
                    outcome.saved || published != null ? name : null);
        }
    }
}
