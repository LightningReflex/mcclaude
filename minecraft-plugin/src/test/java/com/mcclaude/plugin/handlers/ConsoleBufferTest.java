package com.mcclaude.plugin.handlers;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static com.mcclaude.plugin.handlers.ConsoleBuffer.Filter.ALL;
import static org.junit.jupiter.api.Assertions.*;

class ConsoleBufferTest {
    private final ConsoleBuffer buffer = new ConsoleBuffer();
    private final Object connection = new Object();

    @BeforeEach
    void start() {
        buffer.start();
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
        var page = buffer.tail(20, 2, ALL, buffer.streamId);
        assertEquals(new ConsoleBuffer.Gap(21, 120), page.gap());
        assertEquals(100, page.gap().missed());
        assertEquals(121L, page.oldest());
        assertEquals(620L, page.newest());
        assertEquals(122, page.nextCursor());
        assertEquals(List.of(121L, 122L), page.entries().stream().map(ConsoleBuffer.Entry::sequence).toList());
        assertTrue(page.hasMore());
        var tail = buffer.tail(618, 50, ALL, buffer.streamId);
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
    void wrapsDuringWaitWithAnExactGapAndRetainsAWakeSnapshot() throws Exception {
        var gap = await("gap", "a", new ConsoleBuffer.Filter("absent", null), 2000);
        var hit = await("hit", "a", new ConsoleBuffer.Filter("first", null), 2000);
        append("INFO", "first");
        for (int i = 0; i < 510; i++) {
            append("INFO", "other");
        }
        assertEquals(1, result(hit).page().entries().getFirst().sequence());
        assertEquals(new ConsoleBuffer.Gap(1, 1), result(gap).page().gap());
        assertEquals(501, result(gap).page().nextCursor());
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
        var disabled = buffer.await(connection, "disable", "a", buffer.cursor(), 50, ALL, buffer.streamId, 20_000);
        buffer.stop();
        assertEquals("cancelled", result(disabled).status());
        buffer.start();
        buffer.open(connection);
        append("INFO", "after enable");
        assertEquals(2, buffer.tail(1, 50, ALL, buffer.streamId).entries().getFirst().sequence());
    }

    @Test
    void capsBothClientAndServerAndFreesAnAbandonedSlot() throws Exception {
        List<CompletableFuture<ConsoleBuffer.Reply>> pending = new ArrayList<>();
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

    private CompletableFuture<ConsoleBuffer.Reply> await(String id, String client, ConsoleBuffer.Filter filter, int ms) {
        return buffer.await(connection, id, client, 0, 50, filter, null, ms);
    }

    private static ConsoleBuffer.Reply result(CompletableFuture<ConsoleBuffer.Reply> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private void append(String level, String message) {
        buffer.append(1_000, level, "test.Source", message, false);
    }
}
