/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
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
        long indexedRemovals =
                Mockito.mockingDetails(batch).getInvocations().stream()
                        .filter(
                                i ->
                                        i.getMethod().getName().equals("remove")
                                                && i.getMethod().getParameterTypes()[0]
                                                        == int.class)
                        .count();
        assertEquals(0, indexedRemovals, "single-element removals during one range deletion");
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
