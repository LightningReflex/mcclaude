package com.mcclaude.plugin.worldedit;

import com.mcclaude.plugin.worldedit.WorldEditOperationRegistry.Evidence;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;


import static com.mcclaude.plugin.worldedit.WorldEditOperationRegistry.Evidence.STOPPED;
import static com.mcclaude.plugin.worldedit.WorldEditOperationRegistry.State.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldEditOperationRegistryTest {
    private static final String DIGEST = "a".repeat(64);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final AtomicLong time = new AtomicLong();
    private final WorldEditOperationRegistry registry = new WorldEditOperationRegistry(time::get, 3, Duration.ofSeconds(2));

    @Test void stopAndDeadlineBeforePublicationPreventCommit() {
        var first = registry.admit("owner-a", uuid(), DIGEST, TIMEOUT, 1);
        assertTrue(first.lease().claim());
        registry.lookup("owner-a", first.operation().operationId(), true);
        assertFalse(first.lease().beginPublication());
        assertTrue(first.lease().settle(STOPPED));
        var second = registry.admit("owner-a", uuid(), DIGEST, TIMEOUT, 1);
        assertTrue(second.lease().claim());
        time.addAndGet(TIMEOUT.toNanos());
        assertFalse(second.lease().beginPublication());
        assertTrue(second.lease().settle(STOPPED));
    }

    @Test void admittedPublicationOutlivesLateStopAndKeepsItsSlotUntilEvidence() {
        var attempt = registry.admit("owner-a", uuid(), DIGEST, TIMEOUT, 1);
        assertTrue(attempt.lease().claim());
        assertTrue(attempt.lease().beginPublication());
        time.addAndGet(TIMEOUT.toNanos());
        var status = registry.lookup("owner-a", attempt.operation().operationId(), true).operation();
        assertEquals(PUBLISHING, status.state());
        assertTrue(status.stopRequested());
        assertTrue(status.timedOut());
        assertFalse(status.quiesced());
        assertEquals(1, registry.activeCount());
        assertFalse(attempt.lease().settle(STOPPED));
        assertTrue(attempt.lease().settle(Evidence.COMPLETED, 0, null, "clip", null));
        status = registry.lookup("owner-a", attempt.operation().operationId(), false).operation();
        assertEquals(COMPLETED, status.state());
        assertEquals("clip", status.clipboardId());
        assertTrue(status.publicationAdmitted());
        assertEquals(0, registry.activeCount());
    }

    @Test void ownerScopedIdempotencyValidatesPayloadAndRetainsResults() {
        String key = uuid();
        var first = registry.admit("owner-a", key, DIGEST, TIMEOUT, 1);
        assertNotNull(first.lease());
        String id = first.operation().operationId();
        var retry = registry.admit("owner-a", key, DIGEST, TIMEOUT, 1);
        assertEquals(id, retry.operation().operationId());
        assertNull(retry.lease());
        assertEquals("worldedit_idempotency_mismatch",
                registry.admit("owner-a", key, "b".repeat(64), TIMEOUT, 1).error());
        assertEquals("worldedit_idempotency_mismatch",
                registry.admit("owner-a", key, DIGEST, TIMEOUT.plusSeconds(1), 1).error());
        for (boolean cancel : new boolean[]{false, true}) {
            assertEquals("worldedit_operation_not_found", registry.lookup("owner-b", id, cancel).error());
        }
        assertEquals("worldedit_operation_busy", registry.admit("owner-b", key, DIGEST, TIMEOUT, 1).error());
        assertTrue(first.lease().claim());
        assertTrue(first.lease().settle(Evidence.COMPLETED));
        assertEquals(COMPLETED, registry.lookup("owner-a", id, true).operation().state());
        assertNotEquals(id, registry.admit("owner-b", key, DIGEST, TIMEOUT, 1).operation().operationId());
        assertEquals(id, registry.admit("owner-a", key, DIGEST, TIMEOUT, 1).operation().operationId());
        time.addAndGet(Duration.ofSeconds(2).toNanos());
        assertEquals("worldedit_operation_not_found", registry.lookup("owner-a", id, false).error());
    }

    @Test void neverEvictsRetainedRecordsToAdmitNewWork() {
        for (int i = 0; i < 3; i++) {
            var admitted = admit();
            registry.lookup("owner-a", admitted.operation().operationId(), true);
        }
        assertEquals(0, registry.activeCount());
        assertEquals("worldedit_operation_busy", admit().error());
        time.addAndGet(Duration.ofSeconds(2).toNanos());
        assertNotNull(admit().lease());
        assertEquals("worldedit_operation_invalid", registry.admit("owner-a", "", DIGEST, TIMEOUT, 1).error());
        assertEquals("worldedit_operation_invalid",
                registry.admit("owner-a", uuid(), DIGEST, Duration.ofHours(1), 1).error());
    }

    @Test void timeoutKeepsClaimedSlotUntilExecutorSettles() {
        var admitted = admit();
        assertTrue(admitted.lease().claim());
        String id = admitted.operation().operationId();
        time.addAndGet(TIMEOUT.toNanos());
        assertTrue(admitted.lease().stopRequested());
        var timedOut = registry.lookup("owner-a", id, true).operation();
        assertEquals(TIMED_OUT, timedOut.state());
        assertFalse(timedOut.quiesced());
        assertEquals("worldedit_operation_busy", admit().error());
        assertTrue(admitted.lease().settle(Evidence.COMPLETED));
        assertFalse(admitted.lease().settle(STOPPED));
        var completed = registry.lookup("owner-a", id, false).operation();
        assertEquals(COMPLETED, completed.state());
        assertTrue(completed.timedOut());
        assertTrue(completed.quiesced());
    }

    @Test void cancelRacesWithExecutorClaim() throws Exception {
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int attempt = 0; attempt < 20; attempt++) {
                var testRegistry = new WorldEditOperationRegistry();
                var admitted = testRegistry.admit("owner-a", uuid(), DIGEST, TIMEOUT, 1);
                var start = new CountDownLatch(1);
                var claimed = threads.submit(() -> {
                    start.await();
                    return admitted.lease().claim();
                });
                var cancelled = threads.submit(() -> {
                    start.await();
                    return testRegistry.lookup("owner-a", admitted.operation().operationId(), true).operation();
                });
                start.countDown();
                var outcome = cancelled.get(5, TimeUnit.SECONDS);
                if (claimed.get(5, TimeUnit.SECONDS)) {
                    assertEquals(CANCEL_REQUESTED, outcome.state());
                    assertFalse(outcome.quiesced());
                    assertTrue(admitted.lease().settle(STOPPED));
                } else {
                    assertEquals(CANCELLED, outcome.state());
                    assertTrue(outcome.quiesced());
                    assertFalse(outcome.started());
                }
                assertEquals(0, testRegistry.activeCount());
            }
        }
    }

    @Test void disableRequestsStopAndNewServerLifetimeReportsUnknownOutcome() {
        var admitted = admit();
        assertTrue(admitted.lease().claim());
        String id = admitted.operation().operationId();
        registry.close();
        assertTrue(admitted.lease().stopRequested());
        assertEquals(CANCEL_REQUESTED, registry.lookup("owner-a", id, false).operation().state());
        assertFalse(registry.lookup("owner-a", id, false).operation().quiesced());
        assertEquals("worldedit_operation_registry_closed", admit().error());
        assertEquals("worldedit_operation_epoch_unavailable", new WorldEditOperationRegistry().lookup("owner-a", id, true).error());
    }

    @Test void simultaneousIdenticalAdmissionsIssueOneLease() throws Exception {
        String key = uuid();
        var start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var a = threads.submit(() -> {
                start.await();
                return registry.admit("owner-a", key, DIGEST, TIMEOUT, 1);
            });
            var b = threads.submit(() -> {
                start.await();
                return registry.admit("owner-a", key, DIGEST, TIMEOUT, 1);
            });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS);
            var second = b.get(5, TimeUnit.SECONDS);
            assertEquals(first.operation().operationId(), second.operation().operationId());
            assertTrue((first.lease() == null) != (second.lease() == null));
            assertEquals(1, registry.activeCount());
            time.addAndGet(TIMEOUT.toNanos());
            var expired = registry.lookup("owner-a", first.operation().operationId(), false).operation();
            assertEquals(TIMED_OUT, expired.state());
            assertTrue(expired.quiesced());
            assertFalse(expired.started());
            assertFalse((first.lease() != null ? first.lease() : second.lease()).claim());
        }
    }

    @Test void unverifiedSessionCloseKeepsReservationAndUncertainOutcome() {
        var operation = admit();
        assertTrue(operation.lease().claim());
        operation.lease().markUncertain("session_close_unconfirmed");
        time.addAndGet(TIMEOUT.toNanos());
        var result = registry.lookup("owner-a", operation.operation().operationId(), true).operation();
        assertEquals(OUTCOME_UNCERTAIN, result.state());
        assertFalse(result.quiesced());
        assertEquals("worldedit_operation_busy", admit().error());
    }

    private WorldEditOperationRegistry.Admission admit() {
        return registry.admit("owner-a", uuid(), DIGEST, TIMEOUT, 1);
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
