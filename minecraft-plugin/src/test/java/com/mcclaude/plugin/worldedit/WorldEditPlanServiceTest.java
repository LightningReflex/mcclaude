package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import org.bukkit.block.data.BlockData;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static com.mcclaude.plugin.worldedit.WorldEditOperations.*;
import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditPlanServiceTest {
    private static final String OWNER = "installation-a";
    private static final BlockData AIR = block("minecraft:air");
    private static final BlockData STONE = block("minecraft:stone");
    private static final Point FIRST = new Point(0, 100, 0);
    private static final Point LAST = new Point(64, 100, 0);

    @Test void queuedTerrainCancellationWaitsForCloseAndVerifiesPartialWrites() {
        var fixture = new Fixture();
        fixture.terrain = true;
        var future = new java.util.concurrent.CompletableFuture<WorldEditPlanService.Receipt>();
        fixture.queue = (world, rows, cancelled) -> {
            assertEquals(128, rows.size());
            assertFalse(cancelled.getAsBoolean());
            fixture.world.blocks.put(FIRST, STONE);
            return future;
        };
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick();
        fixture.registry.lookup(OWNER, id, true);
        fixture.service.tick();
        assertFalse(fixture.status(id).get("quiesced").getAsBoolean());
        assertEquals(1, fixture.registry.activeCount());
        future.complete(new WorldEditPlanService.Receipt(1, false));
        fixture.service.tick();
        var status = fixture.status(id);
        assertEquals("cancelled", status.get("state").getAsString());
        assertEquals(1, status.get("changed_blocks").getAsInt());
        assertTrue(status.get("history_available").getAsBoolean());
        assertEquals(0, fixture.registry.activeCount());
    }

    @Test void largeDisjointTerrainRetainsExactHistoryAndBounds() {
        var fixture = new Fixture();
        fixture.terrain = true;
        fixture.terrainHeight = 40;
        fixture.queue = (world, rows, cancelled) -> {
            for (var row : rows) fixture.world.blocks.put(row.point(), row.target());
            return java.util.concurrent.CompletableFuture.completedFuture(
                    new WorldEditPlanService.Receipt(rows.size(), false));
        };
        String id = fixture.start().get("operation_id").getAsString();
        for (int i = 0; i < 32; i++) fixture.service.tick();
        assertEquals(10240, fixture.status(id).get("changed_blocks").getAsInt());
        assertEquals(new Bounds(FIRST, FIRST.offset(63, 39, 3)), fixture.service.viewFrame(OWNER, id).bounds());
        String undo = fixture.undo(id).get("operation_id").getAsString();
        for (int i = 0; i < 32; i++) fixture.service.tick();
        assertEquals(10240, fixture.status(undo).get("changed_blocks").getAsInt());
        assertSame(AIR, fixture.world.read(FIRST));
        assertSame(AIR, fixture.world.read(FIRST.offset(63, 39, 3)));
    }

    @Test void unsettledQueueKeepsWorldInterlockedOnFailureOrDisable() {
        for (boolean disable : new boolean[]{true, false}) {
            var fixture = new Fixture();
            fixture.terrain = true;
            var future = new java.util.concurrent.CompletableFuture<WorldEditPlanService.Receipt>();
            fixture.queue = (world, rows, cancelled) -> future;
            String id = fixture.start().get("operation_id").getAsString();
            fixture.service.tick();
            if (disable) fixture.service.shutdown();
            else {
                future.completeExceptionally(new IllegalStateException("unknown close"));
                fixture.service.tick();
            }
            assertEquals("outcome_uncertain", fixture.status(id).get("state").getAsString());
            assertFalse(fixture.status(id).get("quiesced").getAsBoolean());
            assertEquals("worldedit_quiescence_unknown", error(new Fixture(fixture.world, fixture.clock).start()));
        }
    }

    @Test void queuedSuccessRequiresReadback() {
        var fixture = new Fixture();
        fixture.terrain = true;
        fixture.queue = (world, rows, cancelled) -> java.util.concurrent.CompletableFuture.completedFuture(
                new WorldEditPlanService.Receipt(rows.size(), false));
        String id = fixture.start().get("operation_id").getAsString();
        fixture.complete();
        assertEquals("failed", fixture.status(id).get("state").getAsString());
        assertFalse(fixture.service.historyAvailable(id));
    }

    @Test void cancellingOrInvalidatingDuringTerrainCaptureLeavesNoWrites() {
        for (boolean invalidated : new boolean[]{true, false}) {
            var fixture = new Fixture();
            fixture.terrain = true;
            String id = fixture.start().get("operation_id").getAsString();
            fixture.service.tick();
            assertEquals(0, fixture.world.writes);
            if (invalidated) fixture.world.chunksReady = false;
            else fixture.registry.lookup(OWNER, id, true);
            fixture.service.tick();
            var status = fixture.status(id);
            assertEquals(invalidated ? "failed" : "cancelled", status.get("state").getAsString());
            assertEquals(0, status.get("changed_blocks").getAsInt());
            assertFalse(status.get("history_available").getAsBoolean());
            assertEquals(0, fixture.registry.activeCount());
        }
    }

    @Test void terrainTimeoutRetainsVerifiedPartialTileAfterCapture() {
        var fixture = new Fixture();
        fixture.terrain = true;
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick(); // First half of capture.
        fixture.service.tick(); // Capture completes and one bounded batch writes.
        assertEquals(64, fixture.world.writes);
        fixture.clock.set(Duration.ofSeconds(30).toNanos());
        fixture.service.tick();
        var timedOut = fixture.status(id);
        assertTrue(timedOut.get("timed_out").getAsBoolean());
        assertTrue(timedOut.get("quiesced").getAsBoolean());
        assertTrue(timedOut.get("history_available").getAsBoolean());
        assertEquals(0, timedOut.get("steps_completed").getAsInt());
        assertEquals(64, timedOut.get("changed_blocks").getAsInt());
        String undo = fixture.undo(id).get("operation_id").getAsString();
        fixture.complete();
        assertEquals(64, fixture.status(undo).get("changed_blocks").getAsInt());
        assertSame(AIR, fixture.world.read(FIRST));
    }

    @Test void laterTerrainTilesReadTheSameCaptureAndRejectInterveningWrites() {
        var fixture = new Fixture();
        fixture.terrain = true;
        fixture.terrainBrush = (sample, point) -> point.x() < 32 ? STONE : sample.read(FIRST);
        String id = fixture.start().get("operation_id").getAsString();
        for (int i = 0; i < 8; i++) fixture.service.tick();
        assertSame(STONE, fixture.world.read(FIRST));
        assertSame(AIR, fixture.world.read(FIRST.offset(32, 0, 0)));
        assertEquals(128, fixture.status(id).get("changed_blocks").getAsInt());

        var conflict = new Fixture();
        conflict.terrain = true;
        String conflicting = conflict.start().get("operation_id").getAsString();
        conflict.service.tick();
        conflict.service.tick();
        conflict.service.tick();
        Point later = FIRST.offset(32, 0, 0);
        var external = block("minecraft:granite");
        conflict.world.blocks.put(later, external);
        conflict.service.tick();
        var outcome = conflict.status(conflicting);
        assertEquals("failed", outcome.get("state").getAsString());
        assertEquals("placement_failed", outcome.get("detail").getAsString());
        assertEquals(128, outcome.get("changed_blocks").getAsInt());
        assertTrue(outcome.get("history_available").getAsBoolean());
        assertSame(external, conflict.world.read(later));
    }

    @Test void uncertainCloseBlocksNewServicesAndPluginClassloaders() throws Exception {
        var fixture = new Fixture();
        var replacement = new Fixture(fixture.world, fixture.clock);
        fixture.onClose = () -> {
            assertEquals("worldedit_quiescence_unknown", error(replacement.start()));
            throw new IllegalStateException("fixture refuses close");
        };
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick();
        var snapshot = fixture.status(id);
        assertEquals("outcome_uncertain", snapshot.get("state").getAsString());
        assertFalse(snapshot.get("quiesced").getAsBoolean());
        assertTrue(snapshot.get("changed_blocks").isJsonNull());
        assertFalse(snapshot.get("history_available").getAsBoolean());
        assertEquals("session_close_unconfirmed", snapshot.get("detail").getAsString());
        assertEquals(1, fixture.registry.activeCount());
        assertEquals(64, fixture.world.writes);
        fixture.registry.lookup(OWNER, id, true);
        fixture.clock.set(Duration.ofMinutes(31).toNanos());
        fixture.policy++;
        assertEquals("worldedit_quiescence_unknown", error(fixture.start()));
        fixture.service.shutdown();
        assertEquals(1, fixture.registry.activeCount());
        assertEquals("worldedit_quiescence_unknown", error(replacement.start()));
        assertEquals("worldedit_operation_epoch_unavailable", error(replacement.status(id)));
        assertEquals(0, replacement.registry.activeCount());

        URL classes = WorldEditProcessInterlock.class.getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new URLClassLoader(new URL[]{classes}, ClassLoader.getPlatformClassLoader())) {
            var reloaded = Class.forName(WorldEditProcessInterlock.class.getName(), true, loader);
            assertNotSame(WorldEditProcessInterlock.class, reloaded);
            var acquire = reloaded.getDeclaredMethod("acquire", UUID.class);
            acquire.setAccessible(true);
            assertNull(acquire.invoke(null, fixture.world.id()));
        }
    }

    @Test void reentrantDisableKeepsReservationUntilCloseActuallyReturns() {
        var fixture = new Fixture();
        var replacement = new Fixture(fixture.world, fixture.clock);
        fixture.onClose = () -> {
            fixture.service.shutdown();
            assertEquals("worldedit_quiescence_unknown", error(replacement.start()));
            assertEquals(1, fixture.registry.activeCount());
        };
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick();
        assertEquals(0, fixture.registry.activeCount());
        var snapshot = fixture.status(id);
        assertEquals("cancelled", snapshot.get("state").getAsString());
        assertTrue(snapshot.get("quiesced").getAsBoolean());
        assertEquals(64, snapshot.get("changed_blocks").getAsInt());
        assertFalse(snapshot.get("history_available").getAsBoolean());
        assertTrue(replacement.start().get("success").getAsBoolean());
        replacement.service.shutdown();
    }

    @Test void invalidationBetweenBatchesKeepsOnlyTheVerifiedPartialUndo() {
        var fixture = new Fixture();
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick();
        fixture.world.loaded = false;
        fixture.service.tick();
        assertEquals(64, fixture.world.writes);
        assertSame(AIR, fixture.world.blocks.getOrDefault(LAST, AIR));
        var partial = fixture.status(id);
        assertEquals("failed", partial.get("state").getAsString());
        assertEquals(1, partial.get("steps_completed").getAsInt());
        assertEquals(2, partial.get("steps_total").getAsInt());
        assertEquals("prerequisites_changed", partial.get("detail").getAsString());
        assertTrue(partial.get("quiesced").getAsBoolean());
        assertTrue(partial.get("history_available").getAsBoolean());
        assertEquals(64, partial.get("changed_blocks").getAsInt());
        assertEquals(0, fixture.registry.activeCount());
        assertEquals("worldedit_plan_invalid", error(fixture.undo(id)));
        fixture.world.loaded = true; // Deterministic prerequisite restoration, not a Bukkit unload/reload.
        String inverse = fixture.undo(id).get("operation_id").getAsString();
        fixture.complete();
        assertEquals(64, fixture.status(inverse).get("changed_blocks").getAsInt());
        assertSame(AIR, fixture.world.read(FIRST));
        assertEquals(0, fixture.registry.activeCount());
    }

    @Test void stopBetweenStagesRetainsOnlyTheCompletedStageChanges() {
        var fixture = new Fixture();
        String id = fixture.start().get("operation_id").getAsString();
        fixture.service.tick();
        assertEquals(1, fixture.status(id).get("steps_completed").getAsInt());
        fixture.registry.lookup(OWNER, id, true);
        fixture.service.tick();
        var stopped = fixture.status(id);
        assertEquals("cancelled", stopped.get("state").getAsString());
        assertTrue(stopped.get("quiesced").getAsBoolean());
        assertTrue(stopped.get("history_available").getAsBoolean());
        assertEquals(64, stopped.get("changed_blocks").getAsInt());
        assertEquals(1, stopped.get("steps_completed").getAsInt());
        assertSame(AIR, fixture.world.read(LAST));
        String inverse = fixture.undo(id).get("operation_id").getAsString();
        fixture.complete();
        assertEquals(64, fixture.status(inverse).get("changed_blocks").getAsInt());
        assertEquals(0, fixture.registry.activeCount());
    }

    @Test void placementFailureInLaterStageReportsOnlyVerifiedEarlierChanges() {
        var fixture = new Fixture();
        fixture.refusedPoint = LAST;
        String id = fixture.start().get("operation_id").getAsString();
        fixture.complete();
        var failed = fixture.status(id);
        assertEquals("placement_failed", failed.get("detail").getAsString());
        assertEquals(1, failed.get("steps_completed").getAsInt());
        assertEquals(64, failed.get("changed_blocks").getAsInt());
        assertTrue(failed.get("history_available").getAsBoolean());
        assertSame(AIR, fixture.world.read(LAST));
        assertEquals(0, fixture.registry.activeCount());
    }

    @Test void historyOutlivesStatusAndExpiresAtThirtyMinutes() {
        var fixture = new Fixture();
        String first = fixture.start().get("operation_id").getAsString();
        fixture.complete();
        fixture.clock.set(Duration.ofMinutes(15).plusSeconds(1).toNanos());
        assertEquals("worldedit_operation_not_found", error(fixture.status(first)));
        assertTrue(fixture.service.historyAvailable(first));
        assertEquals("worldedit_history_unavailable", error(fixture.service.handle("other", UNDO, request("operation_id", first))));
        String undone = fixture.undo(first).get("operation_id").getAsString();
        fixture.complete();
        assertEquals(65, fixture.status(undone).get("changed_blocks").getAsInt());
        assertFalse(fixture.service.historyAvailable(first));

        long finishedAt = fixture.clock.get();
        fixture.clock.set(finishedAt + Duration.ofMinutes(30).minusNanos(1).toNanos());
        assertTrue(fixture.service.historyAvailable(undone));
        fixture.clock.incrementAndGet();
        assertFalse(fixture.service.historyAvailable(undone));
        assertEquals("worldedit_history_unavailable", error(fixture.service.handle(OWNER, REDO, request("operation_id", undone))));
    }

    @Test void rejectedPreviewReleasesItsTransformBudgetAndClipboardPin() {
        var fixture = new Fixture();
        var storage = fixture.service.clipboards;
        var blocks = new WorldEditClipboards.Blocks(new WorldEditClipboards.Dimensions(1, 1, 1),
                List.of("minecraft:stone"), List.of(0));
        try (var budget = storage.reserve(1, 0)) {
            fixture.rejectClipboard = storage.publish(OWNER, blocks, null, budget).id();
        }
        var input = WorldEditPlan.parsePayload("{\"steps\":[{\"type\":\"paste\"}]}");
        assertEquals("worldedit_plan_invalid", error(fixture.service.handle(OWNER, PREVIEW, input)));
        assertEquals(0, storage.chargedTransforms());
        fixture.clock.set(WorldEditClipboards.LIFETIME.toNanos());
        fixture.service.tick();
        assertEquals(0, storage.chargedCells());
    }

    @Test void stalePolicyBackendAndWorldRetireEvenWithoutAnAttemptAtThePreview() {
        List<java.util.function.Consumer<Fixture>> invalidators = List.of(
                f -> f.policy++, f -> f.backendIdentity = new Object(), f -> f.world.loaded = false,
                f -> f.world.chunksReady = false);
        for (var invalidate : invalidators) {
            var fixture = new Fixture();
            var storage = fixture.service.clipboards;
            String id = fixture.pastePreview();
            assertEquals(256, storage.chargedTransforms());
            invalidate.accept(fixture);
            fixture.clock.addAndGet(Duration.ofSeconds(1).toNanos());
            fixture.service.tick();
            assertEquals(0, storage.chargedTransforms());
            assertEquals("worldedit_preview_stale", error(fixture.service.handle(OWNER, EXECUTE, request("plan_id", id))));
            assertEquals("worldedit_plan_not_found", error(fixture.service.handle("other", EXECUTE, request("plan_id", id))));
            fixture.world.loaded = true;
            fixture.world.chunksReady = true;
            assertNotEquals(id, fixture.pastePreview());
            fixture.service.shutdown();
            assertEquals(0, storage.chargedTransforms());
            assertEquals(0, storage.chargedCells());
        }
    }

    @Test void clipboardExpiryAndPreviewTtlFreeAllocationForNewWork() {
        var fixture = new Fixture();
        var storage = fixture.service.clipboards;
        fixture.setClipboard();
        fixture.clock.set(WorldEditClipboards.LIFETIME.minusSeconds(1).toNanos());
        String expiredSource = fixture.pastePreview();
        fixture.clock.addAndGet(Duration.ofSeconds(1).toNanos());
        fixture.service.tick();
        assertEquals(0, storage.chargedCells());
        assertEquals(0, storage.chargedTransforms());
        assertEquals("worldedit_clipboard_unavailable", error(fixture.service.handle(OWNER, EXECUTE, request("plan_id", expiredSource))));
        fixture.setClipboard();
        String expiredPreview = fixture.pastePreview();
        fixture.clock.addAndGet(Duration.ofSeconds(WorldEditPlanService.PREVIEW_SECONDS).toNanos());
        fixture.service.tick();
        assertEquals(0, storage.chargedTransforms());
        assertEquals("worldedit_plan_not_found", error(fixture.service.handle(OWNER, EXECUTE, request("plan_id", expiredPreview))));
        assertNotNull(fixture.pastePreview());
        fixture.service.shutdown();
        assertEquals(0, storage.chargedCells());
    }

    @Test void admittedJobKeepsPinsAndRetainedRetryAfterPreviewConsumptionAndSourceExpiry() {
        var fixture = new Fixture();
        var storage = fixture.service.clipboards;
        fixture.setClipboard();
        fixture.clock.set(WorldEditClipboards.LIFETIME.minusSeconds(1).toNanos());
        String plan = fixture.pastePreview();
        var input = request("plan_id", plan);
        String operation = fixture.service.handle(OWNER, EXECUTE, input).get("operation_id").getAsString();
        assertEquals("worldedit_plan_consumed", error(fixture.service.handle(OWNER, EXECUTE, request("plan_id", plan))));
        fixture.service.tick();
        assertEquals(64, fixture.world.writes);
        fixture.clock.addAndGet(Duration.ofSeconds(1).toNanos());
        storage.sweep();
        assertNull(storage.owned(OWNER, fixture.pasteClipboard));
        assertEquals(1, storage.chargedCells());
        assertEquals(256, storage.chargedTransforms());
        fixture.service.tick();
        assertEquals(65, fixture.world.writes);
        assertEquals(0, storage.chargedCells());
        assertEquals(0, storage.chargedTransforms());
        fixture.policy++;
        fixture.clock.addAndGet(Duration.ofSeconds(WorldEditPlanService.PREVIEW_SECONDS).toNanos());
        assertEquals(operation, fixture.service.handle(OWNER, EXECUTE, input).get("operation_id").getAsString());
    }

    @Test void queuedStopReleasesTheConsumedPlansReferences() {
        var fixture = new Fixture();
        var storage = fixture.service.clipboards;
        String plan = fixture.pastePreview();
        String operation = fixture.service.handle(OWNER, EXECUTE, request("plan_id", plan)).get("operation_id").getAsString();
        fixture.registry.lookup(OWNER, operation, true);
        fixture.service.tick();
        fixture.service.tick();
        assertEquals(0, storage.chargedTransforms());
        fixture.clock.set(WorldEditClipboards.LIFETIME.toNanos());
        fixture.service.tick();
        assertEquals(0, storage.chargedCells());
        assertEquals(0, fixture.world.writes);
    }

    private static final class FakeTarget implements Target {
        final UUID id = UUID.randomUUID();
        final Map<Point, BlockData> blocks = new HashMap<>();
        boolean loaded = true;
        boolean chunksReady = true;
        int writes;

        @Override public UUID id() { return id; }
        @Override public boolean loaded() { return loaded; }
        @Override public void check(Bounds bounds, Set<Long> chunks) {
            if (!loaded || !chunksReady) throw invalid("Fixture world or chunks are unavailable.");
        }
        @Override public BlockData read(Point point) { return loaded ? blocks.getOrDefault(point, AIR) : null; }
    }

    private static final class Fixture implements WorldEditPlanService.Environment {
        final FakeTarget world;
        final AtomicLong clock;
        final WorldEditOperationRegistry registry;
        final WorldEditPlanService service;
        Runnable onClose = () -> {};
        Point refusedPoint;
        long policy;
        String rejectClipboard;
        String pasteClipboard;
        WorldEditPlanService.Queue queue;
        boolean terrain;
        int terrainHeight = 1;
        Brush terrainBrush = (sample, point) -> STONE;
        Object backendIdentity = this;

        Fixture() { this(new FakeTarget(), new AtomicLong()); }
        Fixture(FakeTarget world, AtomicLong clock) {
            this.world = world;
            this.clock = clock;
            registry = new WorldEditOperationRegistry(clock::get, 256, WorldEditOperationRegistry.RETENTION);
            service = new WorldEditPlanService(this, registry, clock::get);
        }

        @Override public WorldEditPlanService.Backend backend() {
            return new WorldEditPlanService.Backend(backendIdentity, (target, maxBlocks) -> new WorldEditPlanService.Session() {
                @Override public boolean set(Point point, BlockData value) {
                    if (point.equals(refusedPoint)) return false;
                    world.writes++;
                    world.blocks.put(point, value);
                    return true;
                }
                @Override public void close() { onClose.run(); }
            }, null, queue);
        }
        @Override public long policy() { return policy; }
        @Override public int maxVolume() { return MAX_VOLUME; }
        @Override public int maxConcurrent() { return 1; }
        @Override public WorldEditPlan prepare(JsonObject input, int maxVolume,
                java.util.function.Function<String, WorldEditClipboards.Clip> clips) {
            if (terrain) {
                var area = new Bounds(FIRST, FIRST.offset(63, terrainHeight - 1, 3));
                var stage = new WorldEditTerrain.Stage(area);
                var tiles = WorldEditTerrain.tiles(area).stream().map(tile ->
                        new Step(tile, (s, p) -> true, terrainBrush, false, area, "terrain", null, List.of(), stage)).toList();
                return new WorldEditPlan(world, tiles, area, (int) area.volume(), "a".repeat(64));
            }
            if (rejectClipboard != null) {
                assertNotNull(clips.apply(rejectClipboard));
                throw invalid("Deliberately reject a preview after pinning its source.");
            }
            var first = new Bounds(FIRST, FIRST.offset(63, 0, 0));
            var second = new Bounds(LAST, LAST);
            var references = pasteClipboard == null ? List.<WorldEditClipboards.Clip>of() : List.of(clips.apply(pasteClipboard));
            var plan = new WorldEditPlan(world, List.of(new Step(first, (s, p) -> true, (s, p) -> STONE),
                    new Step(second, (s, p) -> true, (s, p) -> STONE)), first.merge(second), 65, "a".repeat(64), references);
            plan.checkLoaded();
            return plan;
        }
        void setClipboard() {
            var blocks = new WorldEditClipboards.Blocks(new WorldEditClipboards.Dimensions(1, 1, 1),
                    List.of("minecraft:stone"), List.of(0));
            try (var budget = service.clipboards.reserve(1, 0)) {
                pasteClipboard = service.clipboards.publish(OWNER, blocks, null, budget).id();
            }
        }
        String pastePreview() {
            if (pasteClipboard == null) setClipboard();
            var input = WorldEditPlan.parsePayload("{\"steps\":[{\"type\":\"paste\"}]}");
            return service.handle(OWNER, PREVIEW, input).get("plan_id").getAsString();
        }
        @Override public BlockData blockData(String canonical) { return canonical.equals("minecraft:air") ? AIR : STONE; }
        JsonObject start() {
            var preview = service.handle(OWNER, PREVIEW, new JsonObject());
            return service.handle(OWNER, EXECUTE, request("plan_id", preview.get("plan_id").getAsString()));
        }
        JsonObject undo(String id) { return service.handle(OWNER, UNDO, request("operation_id", id)); }
        JsonObject status(String id) { return result(registry.lookup(OWNER, id, false), service.historyAvailable(id)); }
        void complete() { for (int i = 0; i < 6; i++) service.tick(); }
    }

    private static BlockData block(String name) {
        return (BlockData) Proxy.newProxyInstance(BlockData.class.getClassLoader(), new Class<?>[]{BlockData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAsString", "toString" -> name;
                    case "clone" -> proxy;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static JsonObject request(String field, String id) {
        var request = new JsonObject();
        request.addProperty(field, id);
        request.addProperty("timeout_ms", 30_000);
        request.addProperty("idempotency_key", UUID.randomUUID().toString());
        return request;
    }
    private static String error(JsonObject result) { return result.getAsJsonObject("error").get("code").getAsString(); }
}
