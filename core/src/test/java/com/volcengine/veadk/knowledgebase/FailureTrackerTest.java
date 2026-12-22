/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
    void shortForwardDoesNotUseAnExpiredLinkAsANull() {
        for (boolean registered : List.of(false, true)) {
            var source = Collections.singletonList((KnowledgebaseEntry) null);
            if (registered) tracker.independent(source, 1);
            for (List<KnowledgebaseEntry> output :
                    List.of(
                            new ArrayList<KnowledgebaseEntry>(),
                            new FailureTracker.MutableResults<KnowledgebaseEntry>())) {
                var unknown =
                        tracker.convert(new Object(), new KnowledgebaseEntry("unknown", Map.of()));
                unknown.convertedFrom.clear();
                output.add(unknown);
                assertEquals(
                        FailureTracker.Outcome.UNKNOWN,
                        tracker.inspect(tracker.forward(source, output), null));
            }
        }
    }

    @Test
    void overlappingReorderHandlesMultipleConversionsAndRepeatedMembers() {
        var a = new KnowledgebaseEntry("A", Map.of());
        var b = tracker.convert(a, new KnowledgebaseEntry("B", Map.of()));
        var c = tracker.convert(b, new KnowledgebaseEntry("C", Map.of()));
        var d = tracker.convert(c, new KnowledgebaseEntry("D", Map.of()));
        var source = List.of(a, a, b);
        tracker.independent(source, 3);
        for (var order : List.of(List.of(b, a, d), List.of(d, b, a), List.of(a, d, b))) {
            assertEquals(
                    FailureTracker.Outcome.success(3),
                    tracker.inspect(tracker.forward(source, order), null));
        }
        assertEquals(
                FailureTracker.Outcome.UNKNOWN,
                tracker.inspect(tracker.forward(source, List.of(a, a, a)), null));
        assertEquals(
                FailureTracker.Outcome.UNKNOWN,
                tracker.inspect(
                        tracker.forward(
                                source, List.of(a, b, new KnowledgebaseEntry("D", Map.of()))),
                        null));
        c.convertedFrom.clear();
        assertEquals(
                FailureTracker.Outcome.UNKNOWN,
                tracker.inspect(tracker.forward(source, List.of(d, b, a)), null));
    }

    @Test
    void overlappingReorderReservesTheLastSlotForTheOnlyEligibleHit() {
        var a = new KnowledgebaseEntry("A", Map.of());
        var b = tracker.convert(a, new KnowledgebaseEntry("B", Map.of()));
        var source = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        source.add(a);
        source.addAll(Collections.nCopies(62, null));
        source.add(b);
        tracker.independent(source, 64);
        var result = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        result.add(b);
        result.addAll(Collections.nCopies(62, null));
        result.add(a);
        assertEquals(
                FailureTracker.Outcome.success(64),
                tracker.inspect(tracker.forward(source, result), null));
        result.set(62, a);
        assertEquals(
                FailureTracker.Outcome.UNKNOWN,
                tracker.inspect(tracker.forward(source, result), null));
    }

    @Test
    void overlappingReorderCannotHideALaterRejectionAfterAnUnmatchedHit() {
        var source =
                IntStream.range(0, 21)
                        .mapToObj(i -> new KnowledgebaseEntry("doc-" + i, Map.of()))
                        .toList();
        tracker.independent(source, source.size());
        var output = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        output.addAll(source);
        output.set(0, new KnowledgebaseEntry("unlinked", Map.of()));
        var raw = new Object();
        tracker.mark(raw, "VikingBusinessError");
        output.set(20, tracker.convert(raw, new KnowledgebaseEntry("rejected", Map.of())));
        assertEquals("VikingBusinessError", tracker.failure(tracker.forward(source, output)));
    }

    @Test
    void mixedEvidenceKeepsUnverifiedMembersThroughTheProofLimit() {
        for (boolean rejectedFirst : List.of(true, false)) {
            var cache = new KnowledgebaseEntry("cache", Map.of());
            tracker.independent(List.of(cache), 1);
            var rejected = rejectedEntry();
            var unknown = new KnowledgebaseEntry("unknown", Map.of());
            var output = new FailureTracker.MutableResults<KnowledgebaseEntry>();
            output.add(rejected);
            output.addAll(Collections.nCopies(62, cache));
            output.add(unknown);
            var opaque = Collections.unmodifiableList(List.of(unknown));
            var failed = List.of(rejected);
            tracker.forward(rejectedFirst ? failed : opaque, output);
            tracker.forward(rejectedFirst ? opaque : failed, output);
            assertEquals("VikingBusinessError", tracker.failure(output));
            assertEquals("VikingBusinessError", tracker.failure(List.of(rejected)));
            assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(List.of(cache), null));
            assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(List.of(unknown), null));
        }
    }

    private KnowledgebaseEntry rejectedEntry() {
        var raw = new Object();
        tracker.mark(raw, "VikingBusinessError");
        return tracker.convert(raw, new KnowledgebaseEntry("rejected", Map.of()));
    }

    @Test
    void reusedToolCopyKeepsItsBatchRecordWhenHitEvidenceChanges()
            throws ReflectiveOperationException {
        var hit = new KnowledgebaseEntry("rejected", Map.of());
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.add(hit);
        var copy = tracker.toolCopy(root);
        assertSame(hit, copy.get(0));
        assertNull(hit.retrievalOrigin);

        // inspect() combines the two kinds of evidence. Read the saved batch
        // separately to check that classifying a later use never overwrites it.
        var original = ToolSnapshotFixture.savedSuccess(tracker, copy);

        tracker.forward(Collections.unmodifiableList(List.of(hit)), root.subList(0, 1));
        assertEquals(FailureTracker.Outcome.UNKNOWN, hit.retrievalOrigin);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(copy, null));
        assertSame(original, ToolSnapshotFixture.savedSuccess(tracker, copy));

        tracker.convert(rejectedEntry(), hit);
        assertEquals("VikingBusinessError", tracker.failure(copy));
        assertSame(original, ToolSnapshotFixture.savedSuccess(tracker, copy));
    }

    @Test
    void sharedGuavaSelfForwardDoesNotMarkOtherMembers() throws ReflectiveOperationException {
        var unknown = new KnowledgebaseEntry("unknown", Map.of());
        var other = new KnowledgebaseEntry("other", Map.of());
        var copy = tracker.toolCopy(List.of(unknown, other));
        var original = ToolSnapshotFixture.savedSuccess(tracker, copy);
        tracker.forward(Collections.unmodifiableList(List.of(unknown)), List.of(unknown));

        assertSame(copy, tracker.forward(copy, ImmutableList.copyOf(copy)));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(copy, null));
        assertNull(other.retrievalOrigin);
        assertSame(original, ToolSnapshotFixture.savedSuccess(tracker, copy));
    }

    @Test
    void sharedGuavaBatchEvidenceIsSeparateFromTheFirstRegistration()
            throws ReflectiveOperationException {
        var hit = new KnowledgebaseEntry("hit", Map.of());
        var cache = ImmutableList.of(hit);
        tracker.independent(cache, 1);
        var copy = tracker.toolCopy(cache);
        assertSame(cache, copy);
        var original = ToolSnapshotFixture.savedSuccess(tracker, copy);

        // The hit itself stays verified. Only the batch has new evidence.
        tracker.independent(cache, -1);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(copy, null));
        tracker.transport(cache, "503");
        assertEquals("503", tracker.failure(tracker.toolCopy(copy)));
        assertSame(FailureTracker.Outcome.VERIFIED_HIT, hit.retrievalOrigin);
        assertSame(original, ToolSnapshotFixture.savedSuccess(tracker, copy));
    }

    @Test
    void fullAliasLateRegistrationUsesTheParentEditWindow() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        root.add(cache);
        root.add(cache);
        root.add(null);
        var parent = root.subList(1, 3);
        var early = parent.subList(0, 2).subList(0, 2);
        tracker.transport(parent, "503");
        for (int i = 0; i < 64; i++) root.set(0, cache);
        var late = early.subList(0, 2);
        var aliases = List.of(parent, early, late);
        for (var result : aliases) assertEquals("503", tracker.failure(result));
        root.set(0, cache);
        for (var result : aliases) {
            assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(result, null));
        }
        tracker.independent(parent, 2);
        for (var result : aliases) {
            assertEquals(FailureTracker.Outcome.success(2), tracker.inspect(result, null));
        }
        root.set(2, rejectedEntry());
        for (var result : aliases) assertEquals("VikingBusinessError", tracker.failure(result));
    }

    @Test
    void fullAliasForwardingToTheSameRangeDoesNotRecertifyIt() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        root.add(null);
        var parent = root.subList(1, 2);
        tracker.independent(parent, 1);
        for (int i = 0; i < 64; i++) root.set(0, root.get(0));
        var alias = parent.subList(0, 1);
        tracker.forward(parent, alias);
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(alias, null));
        root.set(0, root.get(0));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(parent, null));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(alias, null));
    }

    @Test
    void fullAliasObservesMergedEvidenceWithoutAffectingOtherEmptyRanges() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        var parent = root.subList(0, 0);
        var alias = parent.subList(0, 0);
        var independent = root.subList(0, 0);
        tracker.independent(independent, 0);
        tracker.independent(parent, -1);
        var next = alias.subList(0, 0);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(alias, null));
        tracker.transport(parent, "503");
        for (var result : List.of(parent, alias, next))
            assertEquals("503", tracker.failure(result));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(independent, null));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(List.of(), null));
    }

    @Test
    void viewNullAndUnregisteredMembersCannotProvideIndividualProof() {
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        var unknown = new KnowledgebaseEntry("unverified", Map.of());
        var rejected = rejectedEntry();
        record Member(KnowledgebaseEntry hit, FailureTracker.Outcome expected) {}
        for (var member :
                List.of(
                        new Member(null, FailureTracker.Outcome.UNKNOWN),
                        new Member(unknown, FailureTracker.Outcome.UNKNOWN),
                        new Member(
                                rejected, FailureTracker.Outcome.rejected("VikingBusinessError")),
                        new Member(cache, FailureTracker.Outcome.success(2)))) {
            var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
            root.add(cache);
            root.add(cache);
            root.add(member.hit());
            var view = root.subList(1, 3);
            tracker.independent(view, -1);
            for (int i = 1; i <= 65; i++) {
                root.set(0, cache);
                if (i < 63) continue;
                var expected =
                        i == 65 || member.hit() == rejected
                                ? member.expected()
                                : FailureTracker.Outcome.UNKNOWN;
                assertEquals(expected, tracker.inspect(view, null));
            }
        }
    }

    @Test
    void viewNullRequiresProofOnEditedRootAndView() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        var cache = new KnowledgebaseEntry("cache", Map.of());
        root.add(cache);
        root.add(cache);
        tracker.independent(root, 2);
        var full = root.subList(0, 2);
        full.set(0, null);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(root, null));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(full, null));
        full.set(0, cache);
        assertEquals(FailureTracker.Outcome.success(2), tracker.inspect(root, null));
        assertEquals(FailureTracker.Outcome.success(2), tracker.inspect(full, null));
    }

    @Test
    void emptyViewFullAliasOfRootAndViewExpiresOnlyAfterActualEdits() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        tracker.transport(root, "503");
        var parent = root.subList(0, 0);
        var alias = parent.subList(0, 0);
        var cursor = alias.listIterator();
        assertFalse(alias.removeIf(hit -> true));
        assertEquals("503", tracker.failure(parent));
        assertEquals("503", tracker.failure(alias));
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        cursor.add(cache);
        assertEquals(cache, cursor.previous());
        for (var result : List.of(root, parent, alias)) {
            assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(result, null));
        }
        cursor.remove();
        assertTrue(root.isEmpty());
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(parent, null));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(alias, null));
    }

    @Test
    void emptyViewAliasDoesNotResurrectAnOldFailureAfterHistoryWraps() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        var view = root.subList(1, 1);
        tracker.transport(view, "503");
        var alias = view.subList(0, 0);
        var old = view.iterator();
        alias.add(rejectedEntry());
        assertThrows(ConcurrentModificationException.class, old::next);
        assertEquals("VikingBusinessError", tracker.failure(view));
        assertEquals("VikingBusinessError", tracker.failure(alias));
        alias.clear();
        for (int i = 0; i < 65; i++) root.set(0, root.get(0));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(view, null));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(alias, null));
    }

    @Test
    void emptyViewUnknownAliasCanBeFilledAndReplaced() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        tracker.independent(root, -1);
        var view = root.subList(0, 0);
        var alias = view.subList(0, 0);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(alias, null));
        alias.add(rejectedEntry());
        assertEquals("VikingBusinessError", tracker.failure(view));
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        root.set(0, cache);
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(alias, null));
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(view, null));
    }

    @Test
    void emptyViewCompleteAliasPreservesTheOriginalEditWindow() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        root.add(new KnowledgebaseEntry("unverified", Map.of()));
        var view = root.subList(1, 2);
        tracker.transport(view, "503");
        for (int i = 0; i < 64; i++) root.set(0, root.get(0));
        var full = view.subList(0, 1);
        assertEquals("503", tracker.failure(full));
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(view.subList(0, 0), null));
        root.set(0, root.get(0));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(view, null));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(full, null));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(full.subList(0, 1), null));
    }

    @Test
    void resultViewEmptyBatchDoesNotKeepItsSuccessAfterAdd() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        var view = root.subList(0, 0);
        tracker.independent(view, 0);
        assertEquals(FailureTracker.Outcome.success(0), tracker.inspect(view, null));
        view.add(rejectedEntry());
        assertEquals("VikingBusinessError", tracker.failure(view));
    }

    @Test
    void resultViewNoOpKeepsBatchEvidenceAndNestedRemovalExpiresIt() {
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.addAll(List.of(cache, cache, cache));
        var parent = root.subList(0, 3);
        var child = parent.subList(1, 3);
        tracker.transport(parent, "503");
        tracker.transport(child, "503");
        var nested = child.subList(0, 1);
        assertFalse(nested.removeIf(hit -> false));
        assertEquals("503", tracker.failure(parent));
        assertEquals("503", tracker.failure(child));
        assertTrue(nested.removeIf(hit -> true));
        assertEquals(FailureTracker.Outcome.success(2), tracker.inspect(parent, null));
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(child, null));
    }

    @Test
    void resultViewRechecksOverlappingReplacementsWithinTheProofLimit() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.addAll(
                IntStream.range(0, 66)
                        .mapToObj(i -> new KnowledgebaseEntry("hit-" + i, Map.of()))
                        .toList());
        var view = root.subList(1, 65);
        tracker.independent(view, 64);
        var preview = new ArrayList<KnowledgebaseEntry>();
        assertEquals(FailureTracker.Outcome.success(64), tracker.inspect(view, preview));
        var other = root.subList(64, 66);
        var original = other.set(0, rejectedEntry());
        assertEquals("VikingBusinessError", tracker.failure(view));
        root.set(64, new KnowledgebaseEntry("unknown", Map.of()));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(view, null));
        other.set(0, original);
        assertEquals(FailureTracker.Outcome.success(64), tracker.inspect(view, null));
        assertEquals(view.subList(0, 20), preview);
    }

    @Test
    void resultViewDisjointSetsPreserveEvidenceUntilAnOverlappingIteratorEdit() {
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.addAll(Collections.nCopies(5, cache));
        var parent = root.subList(1, 5);
        var child = parent.subList(1, 3);
        tracker.transport(child, "503");
        // The half-open range of the child is [2, 4) in the root.
        parent.set(0, rejectedEntry());
        root.set(4, rejectedEntry());
        assertEquals("503", tracker.failure(child));
        var cursor = parent.listIterator(1);
        cursor.next();
        cursor.set(new KnowledgebaseEntry("unverified", Map.of()));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(child, null));
        assertEquals("VikingBusinessError", tracker.failure(parent));
    }

    @Test
    void resultViewDoesNotReuseEvidenceAfterHistoryWraps() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.addAll(
                List.of(
                        new KnowledgebaseEntry("outside", Map.of()),
                        new KnowledgebaseEntry("ok", Map.of())));
        var child = root.subList(1, 2);
        tracker.independent(child, 1);
        var original = root.set(1, new KnowledgebaseEntry("unknown", Map.of()));
        for (int i = 0; i < 64; i++) root.set(0, root.get(0));
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(child, null));
        root.set(1, original);
        tracker.independent(child, 1);
        assertEquals(FailureTracker.Outcome.success(1), tracker.inspect(child, null));
    }

    @Test
    void resultViewUnverifiedTailBeyondBudgetNeedsFreshEvidence() {
        var root = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        root.addAll(
                IntStream.range(0, 66)
                        .mapToObj(i -> new KnowledgebaseEntry("hit-" + i, Map.of()))
                        .toList());
        var view = root.subList(1, 66);
        tracker.independent(view, 65);
        assertEquals(FailureTracker.Outcome.success(65), tracker.inspect(view, null));
        var rejected = rejectedEntry();
        root.set(65, rejected);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(view, null));
        tracker.forward(List.of(rejected), view);
        assertEquals("VikingBusinessError", tracker.failure(view));
    }

    @Test
    void viewPredicateRemovalCompactsPrefix() {
        checkViewRemoval(false);
    }

    @Test
    void viewPredicateRemovalCompactsNestedRange() {
        checkViewRemoval(true);
    }

    private void checkViewRemoval(boolean nested) {
        var data = new FailureTracker.MutableResults<Integer>();
        data.addAll(IntStream.range(0, 4096).boxed().toList());
        var root = Mockito.spy(data);
        tracker.independent(root, root.size());
        var parent = root.subList(0, 4080);
        var view = nested ? parent.subList(4, 4070) : parent;
        var sibling = root.subList(4080, 4096);
        var rootIterator = root.iterator();
        var parentIterator = parent.iterator();
        var viewIterator = view.iterator();
        assertFalse(view.removeIf(i -> false));
        assertEquals(0, rootIterator.next());
        assertEquals(0, parentIterator.next());
        assertEquals(nested ? 4 : 0, viewIterator.next());
        assertEquals(FailureTracker.Outcome.success(4096), tracker.inspect(root, null));
        var evaluated = new AtomicInteger();
        int original = view.size();
        assertTrue(
                view.removeIf(
                        i -> {
                            evaluated.incrementAndGet();
                            return i < 4064;
                        }));
        assertEquals(original, evaluated.get());
        assertThrows(ConcurrentModificationException.class, rootIterator::next);
        assertThrows(ConcurrentModificationException.class, parentIterator::next);
        assertThrows(ConcurrentModificationException.class, viewIterator::next);
        assertThrows(ConcurrentModificationException.class, sibling::size);
        var remaining =
                IntStream.range(0, 4096)
                        .filter(i -> (nested && i < 4) || i >= 4064)
                        .boxed()
                        .toList();
        assertEquals(remaining, root);
        assertEquals(remaining.subList(0, remaining.size() - 16), parent);
        assertEquals(IntStream.range(4064, nested ? 4070 : 4080).boxed().toList(), view);
        assertEquals(FailureTracker.Outcome.UNKNOWN, tracker.inspect(root, null));
        assertEquals(0, indexedRemovals(root));
    }

    @Test
    void viewPredicateRemovalPreservesOrderAndFurtherEdits() {
        var root = new FailureTracker.MutableResults<Integer>();
        root.addAll(IntStream.range(0, 12).boxed().toList());
        var parent = root.subList(1, 11);
        var middle = parent.subList(1, 9);
        var view = middle.subList(1, 7);
        assertTrue(view.removeIf(i -> i % 2 == 0));
        assertEquals(List.of(3, 5, 7), view);
        assertEquals(List.of(2, 3, 5, 7, 9), middle);
        assertEquals(List.of(1, 2, 3, 5, 7, 9, 10), parent);
        assertEquals(List.of(0, 1, 2, 3, 5, 7, 9, 10, 11), root);
        view.add(0, -1);
        assertEquals(-1, root.get(3));
        view.clear();
        assertEquals(List.of(2, 9), middle);
        assertEquals(List.of(1, 2, 9, 10), parent);
        assertEquals(List.of(0, 1, 2, 9, 10, 11), root);
    }

    @Test
    void viewPredicateRemovalDropsOnlyObsoleteRejections() {
        var batch = new FailureTracker.MutableResults<KnowledgebaseEntry>();
        var cache = new KnowledgebaseEntry("cache", Map.of());
        tracker.independent(List.of(cache), 1);
        var raw = new Object();
        tracker.mark(raw, "VikingBusinessError");
        var rejected = tracker.convert(raw, new KnowledgebaseEntry("rejected", Map.of()));
        batch.addAll(List.of(cache, rejected, rejected));
        tracker.transport(batch, "VikingBusinessError");
        var parent = batch.subList(0, 3);
        var child = parent.subList(1, 2);
        assertFalse(child.removeIf(hit -> hit == cache));
        assertEquals("VikingBusinessError", tracker.failure(batch));
        assertTrue(child.removeIf(hit -> hit == rejected));
        assertEquals("VikingBusinessError", tracker.failure(batch));
        assertTrue(parent.removeIf(hit -> hit == rejected));
        assertEquals(List.of(cache), parent);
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
