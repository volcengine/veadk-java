/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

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
