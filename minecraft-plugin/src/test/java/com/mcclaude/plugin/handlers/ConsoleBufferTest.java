package com.mcclaude.plugin.handlers;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import static com.mcclaude.plugin.handlers.ConsoleBuffer.Filter.ALL;
import static org.junit.jupiter.api.Assertions.*;

class ConsoleBufferTest {
    private final ConsoleBuffer buffer = new ConsoleBuffer();
    private final Object connection = new Object();
    private Object capture;

    @BeforeEach
    void start() {
        capture = buffer.start();
        buffer.open(connection);
    }

    @AfterEach
    void stop() {
        buffer.stop();
    }

    @Test
    void emptyStreamAndUnknownCursorHaveDistinctResults() {
        var empty = buffer.tail(0, 50, ALL, null);
        assertEquals(0, empty.nextCursor());
        assertTrue(empty.entries().isEmpty());
        assertNull(empty.oldest());
        assertNull(empty.newest());
        assertNull(empty.gap());
        assertFalse(empty.hasMore());
        assertThrows(ConsoleBuffer.CursorUnavailable.class, () -> buffer.tail(1, 50, ALL, null));
        assertThrows(ConsoleBuffer.CursorUnavailable.class, () -> buffer.tail(0, 50, ALL, "different-stream"));
    }

    @Test
    void wrapsWithoutReusingSequencesAndReportsExactMissingRange() {
        for (int i = 1; i <= 620; i++) {
            append("INFO", "message " + i);
        }
        var page = buffer.tail(20, 2, ALL, buffer.mark().streamId());
        assertEquals(new ConsoleBuffer.Gap(21, 120), page.gap());
        assertEquals(100, page.gap().missed());
        assertEquals(121L, page.oldest());
        assertEquals(620L, page.newest());
        assertEquals(122, page.nextCursor());
        assertEquals(List.of(121L, 122L), page.entries().stream().map(ConsoleBuffer.Entry::sequence).toList());
        assertTrue(page.hasMore());
        var tail = buffer.tail(618, 50, ALL, buffer.mark().streamId());
        assertNull(tail.gap());
        assertEquals(List.of(619L, 620L), tail.entries().stream().map(ConsoleBuffer.Entry::sequence).toList());
        assertFalse(tail.hasMore());
        assertEquals(500, buffer.legacy(900, null).total());
        assertEquals(2, buffer.legacy(2, "MESSAGE").lines().size());
    }

    @Test
    void filterAdvancesOverNonmatchesAndTreatsMetacharactersLiterally() {
        append("WARN", "error [disk]");
        append("INFO", "error [DISK]");
        append("WARN", "ignored");
        var filter = new ConsoleBuffer.Filter("[Disk]", "WARN");
        var first = buffer.tail(0, 1, filter, null);
        assertEquals(1, first.nextCursor());
        var next = buffer.tail(first.nextCursor(), 1, filter, null);
        assertTrue(next.entries().isEmpty());
        assertEquals(3, next.nextCursor());
        assertThrows(IllegalArgumentException.class, () -> new ConsoleBuffer.Filter("", null));
        assertThrows(IllegalArgumentException.class, () -> new ConsoleBuffer.Filter("x".repeat(129), null));
        assertThrows(IllegalArgumentException.class, () -> new ConsoleBuffer.Filter(null, "VERBOSE"));
    }

    @Test
    void simultaneousWaitsMatchIndependentlyAndTimeoutWithScannedCursor() throws Exception {
        var warn = await("warn", "a", new ConsoleBuffer.Filter("target", "WARN"), 2000);
        var info = await("info", "a", new ConsoleBuffer.Filter("target", "INFO"), 2000);
        append("INFO", "unmatched");
        assertFalse(warn.isDone());
        assertFalse(info.isDone());
        append("INFO", "TARGET");
        assertEquals(2, result(info).page().nextCursor());
        assertFalse(warn.isDone());
        append("WARN", "target");
        assertEquals("ready", result(warn).status());
        assertEquals(3, result(warn).page().entries().getFirst().sequence());
        var never = await("never", "a", new ConsoleBuffer.Filter("absent", null), 40);
        var timeout = result(never);
        assertEquals("timeout", timeout.status());
        assertTrue(timeout.page().entries().isEmpty());
        assertEquals(3, timeout.page().nextCursor());
    }

    @Test
    void advancesPastInspectedNonmatchesThroughWrapAndPreservesFirstMatch() throws Exception {
        for (int i = 0; i < 500; i++) {
            append("INFO", "other");
        }
        var hit = await("hit", "a", new ConsoleBuffer.Filter("first", null), 2000);
        for (int i = 0; i < 510; i++) {
            append("INFO", "other");
        }
        assertFalse(hit.isDone());
        assertEquals(new ConsoleBuffer.Gap(1, 510),
                result(await("stale", "a", new ConsoleBuffer.Filter("first", null), 2000)).page().gap());
        append("INFO", "first");
        for (int i = 0; i < 500; i++) {
            append("INFO", "other");
        }
        var page = result(hit).page();
        assertEquals(1011, page.entries().getFirst().sequence());
        assertEquals(1011, page.nextCursor());
        assertNull(page.gap());
    }

    @Test
    void cancelsByRequestAndConnectionAndKeepsCursorAcrossDisable() throws Exception {
        var abandoned = await("abandoned", "a", ALL, 20_000);
        buffer.cancel(connection, "abandoned");
        assertEquals("cancelled", result(abandoned).status());
        var disconnected = await("disconnected", "a", ALL, 20_000);
        buffer.close(connection);
        assertEquals("cancelled", result(disconnected).status());
        assertEquals("cancelled", result(await("stale", "a", ALL, 20_000)).status());
        append("INFO", "offline");
        buffer.open(connection);
        ConsoleBuffer.Mark before = buffer.mark();
        var disabled = buffer.await(connection, "disable", "a", before.cursor(), 50, ALL, before.streamId(), 20_000);
        buffer.stop();
        assertEquals("cancelled", result(disabled).status());
        Object staleCapture = capture;
        capture = buffer.start();
        buffer.open(connection);
        buffer.append(staleCapture, 1_000, "INFO", "test.Source", "formatted under old capture", false);
        append("INFO", "after enable");
        var resumed = buffer.tail(1, 50, ALL, before.streamId());
        assertEquals(List.of("after enable"), resumed.entries().stream().map(ConsoleBuffer.Entry::message).toList());
        assertEquals(2, resumed.nextCursor());
    }

    @Test
    void deadlineBeatsALateMatchEvenWhenDeliveryThreadIsBlocked() throws Exception {
        AtomicLong clock = new AtomicLong();
        var ring = new ConsoleBuffer(clock::get, 0);
        var source = ring.start();
        ring.open(connection);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            ring.await(connection, "blocker", "a", 0, 50, ALL, null, 2000).thenAccept(reply -> {
                blocked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            ring.append(source, 1, "INFO", "test", "begin", false);
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            var late = ring.await(connection, "late", "a", 1, 50,
                    new ConsoleBuffer.Filter("late", null), null, 25);
            ring.append(source, 2, "INFO", "test", "unmatched", false);
            clock.set(TimeUnit.MILLISECONDS.toNanos(25));
            ring.append(source, 3, "INFO", "test", "late", false);
            release.countDown();
            var timeout = result(late);
            assertEquals("timeout", timeout.status());
            assertTrue(timeout.page().entries().isEmpty());
            assertEquals(2, timeout.page().nextCursor());
            assertEquals(2L, timeout.page().newest());
        } finally {
            release.countDown();
            ring.stop();
        }
    }

    @Test
    void abandonmentSuppressesDeliveryWithoutReplacingTheSelectedOutcome() throws Exception {
        for (String action : List.of("cancel", "close", "stop")) {
            assertAbandonedOutcome(action, false);
            assertAbandonedOutcome(action, true);
        }
    }

    private void assertAbandonedOutcome(String action, boolean expired) throws Exception {
        AtomicLong clock = new AtomicLong();
        var ring = new ConsoleBuffer(clock::get, 0);
        var source = ring.start();
        ring.open(connection);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            ring.await(connection, "blocker", "a", 0, 50, ALL, null, 2000).thenAccept(reply -> {
                blocked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            ring.append(source, 1, "INFO", "test", "begin", false);
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            var future = ring.await(connection, "selected", "a", 1, 50,
                    new ConsoleBuffer.Filter("match", null), null, 25);
            if (expired) {
                clock.set(TimeUnit.MILLISECONDS.toNanos(25));
            }
            ring.append(source, 2, "INFO", "test", "match", false);
            assertFalse(future.isDone());
            switch (action) {
                case "cancel" -> ring.cancel(connection, "selected");
                case "close" -> ring.close(connection);
                case "stop" -> ring.stop();
                default -> throw new AssertionError(action);
            }
            var completion = future.get(5, TimeUnit.SECONDS);
            assertFalse(completion.deliver(), action);
            assertEquals(expired ? "timeout" : "ready", completion.outcome().status(), action);
            assertEquals(expired ? 1 : 2, completion.outcome().page().nextCursor(), action);
            assertEquals(expired ? List.of() : List.of("match"),
                    completion.outcome().page().entries().stream().map(ConsoleBuffer.Entry::message).toList());
        } finally {
            release.countDown();
            ring.stop();
        }
    }

    @Test
    void matchesSigmaAndSupplementaryLettersWithIndependentCaseFolding() {
        append("INFO", "ΟΣ and 𐐀");
        for (String needle : List.of("Σ", "ς", "𐐨")) {
            assertEquals(1, buffer.tail(0, 50, new ConsoleBuffer.Filter(needle, null), null).entries().size());
            assertEquals(1, buffer.legacy(1, needle).lines().size());
        }
        assertTrue(buffer.tail(0, 50, new ConsoleBuffer.Filter("\uD801", null), null).entries().isEmpty());
    }

    @Test
    void defaultSimpleFoldKeepsDottedAndDotlessIDistinctInBothFormats() {
        for (String message : List.of("Itarget", "itarget", "\u0130target", "\u0131target", "\u1FD3")) {
            append("INFO", message);
        }
        assertMatches("itarget", List.of("Itarget", "itarget"));
        assertMatches("\u0130target", List.of("\u0130target"));
        assertMatches("\u0131target", List.of("\u0131target"));
        assertMatches("\u0390", List.of("\u1FD3"));
    }

    private void assertMatches(String needle, List<String> expected) {
        var page = buffer.tail(0, 50, new ConsoleBuffer.Filter(needle, null), null);
        assertEquals(expected, page.entries().stream().map(ConsoleBuffer.Entry::message).toList());
        var lines = buffer.legacy(50, needle).lines();
        assertEquals(expected.size(), lines.size());
        for (int i = 0; i < expected.size(); i++) {
            assertTrue(lines.get(i).endsWith(expected.get(i)), lines.get(i));
        }
    }

    @Test
    void rotatesBeforeUnsafeNumericSequenceAndInvalidatesPendingOldCursor() throws Exception {
        var ring = new ConsoleBuffer(System::nanoTime, ConsoleBuffer.MAX_CURSOR - 1);
        var source = ring.start();
        ring.open(connection);
        try {
            ring.append(source, 1, "INFO", "test", "boundary", false);
            var before = ring.mark();
            assertEquals(ConsoleBuffer.MAX_CURSOR, before.cursor());
            var oldPage = ring.tail(before.cursor() - 1, 50, ALL, before.streamId());
            var pending = ring.await(connection, "old", "a", before.cursor(), 50, ALL, before.streamId(), 2000);
            ring.append(source, 1, "INFO", "test", "next stream", false);
            assertEquals("reset", result(pending).status());
            assertEquals(ConsoleBuffer.MAX_CURSOR, oldPage.entries().getFirst().sequence());
            assertEquals(before.streamId(), oldPage.streamId());
            assertThrows(ConsoleBuffer.CursorUnavailable.class, () -> ring.tail(0, 50, ALL, before.streamId()));
            assertEquals(1, ring.mark().cursor());
            assertNotEquals(before.streamId(), ring.mark().streamId());
            assertEquals(1, ring.after(before).entries().getFirst().sequence());
        } finally {
            ring.stop();
        }
    }

    @Test
    void capsBothClientAndServerAndFreesAnAbandonedSlot() throws Exception {
        List<CompletableFuture<ConsoleBuffer.Completion>> pending = new ArrayList<>();
        for (int i = 0; i < ConsoleBuffer.MAX_WAITERS; i++) {
            pending.add(await("wait-" + i, "client-" + i / ConsoleBuffer.MAX_CLIENT_WAITERS, ALL, 20_000));
            assertFalse(pending.getLast().isDone());
            if (i == ConsoleBuffer.MAX_CLIENT_WAITERS - 1) {
                assertEquals("busy", result(await("same-client", "client-0", ALL, 20_000)).status());
            }
        }
        assertEquals("busy", result(await("server-limit", "new-client", ALL, 20_000)).status());
        buffer.cancel(connection, "wait-0");
        assertEquals("cancelled", result(pending.getFirst()).status());
        assertFalse(await("replacement", "client-0", ALL, 20_000).isDone());
        buffer.close(connection);
    }

    @Test
    void concurrentAppendProducesContiguousOrderedSequencesAndBoundsText() throws Exception {
        try (var writers = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) {
                tasks.add(writers.submit(() -> {
                    for (int j = 0; j < 200; j++) {
                        append("INFO", "message");
                    }
                }));
            }
            for (var task : tasks) {
                task.get(5, TimeUnit.SECONDS);
            }
        }
        append("INFO", "x".repeat(ConsoleBuffer.MAX_MESSAGE - 1) + "😀");
        var page = buffer.tail(0, 500, ALL, null);
        assertEquals(LongStream.rangeClosed(302, 801).boxed().toList(),
                page.entries().stream().map(ConsoleBuffer.Entry::sequence).toList());
        assertTrue(page.entries().getLast().truncated());
        assertEquals(ConsoleBuffer.MAX_MESSAGE - 1, page.entries().getLast().message().length());
    }

    private CompletableFuture<ConsoleBuffer.Completion> await(String id, String client, ConsoleBuffer.Filter filter, int ms) {
        return buffer.await(connection, id, client, 0, 50, filter, null, ms);
    }

    private static ConsoleBuffer.Reply result(CompletableFuture<ConsoleBuffer.Completion> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS).outcome();
    }

    private void append(String level, String message) {
        buffer.append(capture, 1_000, level, "test.Source", message, false);
    }
}
