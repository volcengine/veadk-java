/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class FailureTrackerTest {
    private final FailureTracker tracker = new FailureTracker();

    @Test
    void rejectedEntriesRemainRejectedAcrossCopiesButNotAfterReplacement() {
        record Hit(String text) {}
        var rejected = new Hit("same content");
        var fallback = new Hit("same content");
        var results = new ArrayList<>(List.of(rejected));
        tracker.mark(rejected, "VikingBusinessError");

        var copy = ImmutableList.copyOf(results);
        assertEquals("VikingBusinessError", tracker.failure(copy));
        results.add(fallback);
        assertEquals("VikingBusinessError", tracker.failure(results));
        results.remove(0);
        assertNull(tracker.failure(results));
        assertEquals("VikingBusinessError", tracker.failure(copy));
        tracker.clear();
        assertNull(tracker.failure(copy));
    }

    @Test
    void nullMemberCannotReplaceClearedSourceLink() {
        var source = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        for (int i = 0; i < 20; i++) source.add(new KnowledgebaseEntry("hit-" + i, Map.of()));
        source.add(null);
        tracker.independent(source, source.size());
        var replacement =
                tracker.convert(new Object(), new KnowledgebaseEntry("foreign", Map.of()));
        replacement.convertedFrom.clear();
        var target = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        target.add(replacement);
        target.addAll(source.subList(0, 20));
        tracker.forward(source, target);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(target, null));
    }

    @Test
    void nullMemberInAShortBatchStillRequiresAnActualNull() {
        var source = Collections.singletonList((KnowledgebaseEntry) null);
        tracker.independent(source, 1);
        var other = List.of(new KnowledgebaseEntry("foreign", Map.of()));
        assertEquals(
                FailureTracker.Outcome.UNKNOWN,
                tracker.inspect(tracker.forward(source, other), null));
        var kept = Collections.singletonList((KnowledgebaseEntry) null);
        assertEquals(
                FailureTracker.Outcome.success(1),
                tracker.inspect(tracker.forward(source, kept), null));
    }

    @Test
    void largeBatchProofIsBoundedUnlessMembershipIsAlreadyKnown() {
        for (int size : List.of(64, 65)) {
            var source =
                    IntStream.range(0, size)
                            .mapToObj(i -> new KnowledgebaseEntry("doc-" + i, Map.of()))
                            .toList();
            tracker.independent(source, size);
            var target = new FailureTracker.MutableResults<KnowledgebaseEntry>();
            target.addAll(source);
            Collections.reverse(target);
            var outcome = tracker.inspect(tracker.forward(source, target), null);
            assertEquals(
                    size == 64
                            ? FailureTracker.Outcome.success(size)
                            : FailureTracker.Outcome.UNKNOWN,
                    outcome);
            assertEquals(
                    FailureTracker.Outcome.success(size),
                    tracker.inspect(tracker.forward(source, source), null));
        }
        var hit = new KnowledgebaseEntry("same", Map.of());
        var repeats = Collections.nCopies(100_000, hit);
        tracker.independent(repeats, repeats.size());
        var copy = tracker.forward(repeats, Collections.nCopies(repeats.size(), hit));
        assertEquals(FailureTracker.Outcome.success(repeats.size()), tracker.inspect(copy, null));
    }

    @Test
    void predicateRemovalInvalidatesOnlyTheEditedRejection() {
        var batch = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        var retained = new KnowledgebaseEntry("retained", Map.of());
        tracker.independent(List.of(retained), 1);
        batch.add(retained);
        batch.add(new KnowledgebaseEntry("discarded", Map.of()));
        tracker.transport(batch, "VikingBusinessError");
        assertFalse(batch.removeIf(hit -> false));
        assertEquals("VikingBusinessError", tracker.failure(batch));
        assertTrue(batch.removeIf(hit -> hit != retained));
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(batch, null));
    }

    @Test
    void predicateRemovalUsesBulkFiltering() {
        var data = new FailureTracker.MutableResults<Integer>();
        data.addAll(IntStream.range(0, 4096).boxed().toList());
        var batch = Mockito.spy(data);
        tracker.independent(batch, batch.size());
        var cursor = batch.iterator();
        var view = batch.subList(0, 2);
        assertFalse(batch.removeIf(i -> false));
        assertEquals(0, cursor.next());
        assertEquals(List.of(0, 1), view);
        assertEquals(FailureTracker.Outcome.success(4096), tracker.inspect(batch, null));
        var evaluations = new AtomicInteger();
        assertTrue(
                batch.removeIf(
                        i -> {
                            evaluations.incrementAndGet();
                            return i < 4064;
                        }));
        assertEquals(4096, evaluations.get());
        assertThrows(ConcurrentModificationException.class, cursor::next);
        assertThrows(ConcurrentModificationException.class, view::size);
        assertEquals(IntStream.range(4064, 4096).boxed().toList(), batch);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(batch, null));
        assertEquals(0, indexedRemovals(batch));
    }

    @Test
    void bulkClearAvoidsRepeatedIndexedRemovals() {
        checkRangeRemoval(8192);
    }

    @Test
    void bulkPrefixClearMovesTheSurvivingTailOnlyOnce() {
        checkRangeRemoval(6144);
    }

    private void checkRangeRemoval(int end) {
        var source = new FailureTracker.MutableResults<Integer>();
        source.addAll(IntStream.range(0, 8192).boxed().toList());
        var batch = Mockito.spy(source);
        var cursor = batch.iterator();
        if (end == batch.size()) batch.clear();
        else {
            var view = batch.subList(0, end + 1);
            view.subList(0, end).clear();
            assertEquals(List.of(end), view);
        }
        assertThrows(ConcurrentModificationException.class, cursor::next);
        assertEquals(IntStream.range(end, 8192).boxed().toList(), batch);
        assertEquals(
                0, indexedRemovals(batch), "single-element removals during one range deletion");
    }

    private static long indexedRemovals(List<?> batch) {
        return Mockito.mockingDetails(batch).getInvocations().stream()
                .filter(
                        i ->
                                i.getMethod().getName().equals("remove")
                                        && i.getMethod().getParameterTypes()[0] == int.class)
                .count();
    }

    @Test
    void emptyFailuresUseListIdentityUntilFilledOrSuperseded() {
        var failed = new ArrayList<>();
        tracker.mark(failed, "503");
        assertEquals("503", tracker.failure(failed));
        assertNull(tracker.failure(new ArrayList<>()));
        failed.add("cache");
        assertNull(tracker.failure(failed));

        var shared = ImmutableList.of();
        tracker.mark(shared, "503");
        assertEquals("503", tracker.failure(shared));
        tracker.mark(shared, null);
        assertNull(tracker.failure(shared));
    }
}
