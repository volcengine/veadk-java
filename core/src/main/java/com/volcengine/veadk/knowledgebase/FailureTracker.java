/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.ForwardingList;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.collect.MapMaker;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

/** Rejections follow the result objects, even when a worker has no execution context. */
final class FailureTracker {
    static final FailureTracker VIKING = new FailureTracker();

    // Weak keys compare by identity. Only the rejection category outlives an execution,
    // without retaining the response, its contents or its trace context.
    private final ConcurrentMap<Object, AtomicReference<String>> failures =
            new MapMaker().weakKeys().makeMap();

    // Provenance belongs to the exact returned list, never to the last Viking call.
    // In particular, a rejected batch does not taint the cache entries mixed into it.
    private final ConcurrentMap<List<?>, Outcome> sources = new MapMaker().weakKeys().makeMap();

    record Outcome(String error, boolean unknown, Long count) {
        static final Outcome UNKNOWN = new Outcome(null, true, null);
        static final Outcome VERIFIED_HIT = success(1);

        static Outcome success(int count) {
            return new Outcome(null, false, (long) count);
        }

        static Outcome rejected(String error) {
            return new Outcome(error, false, null);
        }

        Outcome merge(Outcome other) {
            if (error != null) return this;
            if (other.error != null) return other;
            if (unknown || other.unknown) return UNKNOWN;
            return other;
        }
    }

    // Even size(), iterator() and hasNext() can fetch a page. RandomAccess and
    // unmodifiable views give no guarantees about the backing store. Only inspect
    // concrete, already materialized lists or the tool's immutable snapshot.
    private static final Set<Class<?>> MUTABLE =
            Set.of(
                    ArrayList.class,
                    LinkedList.class,
                    new ArrayList<>().subList(0, 0).getClass(),
                    Arrays.asList().getClass());
    private static final Set<Class<?>> IMMUTABLE =
            Set.copyOf(
                    List.of(
                            Collections.emptyList().getClass(),
                            Collections.singletonList(0).getClass(),
                            Collections.nCopies(2, 0).getClass(),
                            List.of().getClass(),
                            List.of(0).getClass(),
                            List.of(0, 1, 2).getClass(),
                            java.util.stream.Stream.empty().toList().getClass()));

    private static boolean materialized(List<?> list) {
        return list instanceof ImmutableList<?>
                || list instanceof MutableResults<?>
                || MUTABLE.contains(list.getClass())
                || IMMUTABLE.contains(list.getClass());
    }

    // AbstractList routes iterator, subList and bulk edits through these same
    // operations. ArrayList.modCount alone misses replacements such as set().
    static final class MutableResults<E> extends AbstractList<E> implements RandomAccess {
        private final ArrayList<E> data = new ArrayList<>();
        private boolean certified;

        @Override
        public E get(int index) {
            return data.get(index);
        }

        @Override
        public int size() {
            return data.size();
        }

        @Override
        public E set(int index, E value) {
            E old = data.set(index, value);
            certified = false;
            return old;
        }

        @Override
        public void add(int index, E value) {
            data.add(index, value);
            certified = false;
            modCount++;
        }

        @Override
        public E remove(int index) {
            E old = data.remove(index);
            certified = false;
            modCount++;
            return old;
        }
    }

    private static boolean stable(List<?> result) {
        if (result instanceof MutableResults<?> list) return list.certified;
        return result instanceof ImmutableList<?> || IMMUTABLE.contains(result.getClass());
    }

    // A shared empty singleton cannot carry an individual call's outcome.
    // Delegate to the original list so a mutable fallback can still be populated.
    private static final class MarkedEmpty<E> extends ForwardingList<E> {
        private final List<E> entries;
        private final Outcome outcome;

        MarkedEmpty(List<E> entries, Outcome outcome) {
            this.entries = entries;
            this.outcome = outcome;
        }

        @Override
        protected List<E> delegate() {
            return entries;
        }
    }

    <E> List<E> forward(List<?> source, List<E> result) {
        if (result == null) return null;
        Outcome outcome = originOf(source);
        boolean inMemory = materialized(result);
        if (inMemory && result.isEmpty()) {
            return outcome.count() != null ? result : new MarkedEmpty<>(result, outcome);
        }
        // A rejected source proves failure anywhere. A clean source only certifies
        // a complete reorder, never additional hits or an opaque destination.
        if (outcome.count() != null && (!inMemory || outcome.count() != result.size()))
            return result;
        Outcome merged = sources.merge(result, outcome, Outcome::merge);
        if (merged.unknown()) rememberHits(result, Outcome.UNKNOWN);
        return result;
    }

    private Outcome originOf(List<?> source) {
        try {
            return inspect(source, null);
        } catch (RuntimeException ignored) {
            return Outcome.UNKNOWN;
        }
    }

    // Only bind entries already available in memory. A known cache hit keeps
    // its own provenance when an adapter mixes it with unverified DTOs.
    private static void rememberHits(List<?> list, Outcome origin) {
        if (!materialized(list)) return;
        int limit = Math.min(list.size(), KnowledgePreview.MAX_HITS);
        for (int i = 0; i < limit; i++) {
            if (list.get(i) instanceof KnowledgebaseEntry entry && entry.retrievalOrigin == null)
                entry.retrievalOrigin = origin;
        }
    }

    void independent(List<?> result, int count) {
        if (result == null) return;
        if (result instanceof MutableResults<?> list) list.certified = count >= 0;
        sources.put(result, count < 0 ? Outcome.UNKNOWN : Outcome.success(count));
        rememberHits(result, count < 0 ? Outcome.UNKNOWN : Outcome.VERIFIED_HIT);
    }

    void transport(List<?> result, String error) {
        if (result == null) return;
        if (error == null) {
            if (materialized(result)) independent(result, result.size());
        } else if (materialized(result) && result.isEmpty()) {
            mark(result, error);
        } else {
            sources.put(result, Outcome.rejected(error));
        }
    }

    KnowledgebaseEntry convert(Object hit, KnowledgebaseEntry entry) {
        if (entry != null) {
            Outcome origin = hitOrigin(hit);
            if (entry.retrievalOrigin == null) entry.retrievalOrigin = origin;
            else entry.retrievalOrigin = entry.retrievalOrigin.merge(origin);
        }
        return entry;
    }

    private Outcome hitOrigin(Object hit) {
        if (hit == null) return Outcome.UNKNOWN;
        if (hit instanceof KnowledgebaseEntry entry)
            return entry.retrievalOrigin == null ? Outcome.VERIFIED_HIT : entry.retrievalOrigin;
        var rejection = failures.get(hit);
        if (rejection == null) return Outcome.VERIFIED_HIT;
        String error = rejection.get();
        return error == null ? Outcome.VERIFIED_HIT : Outcome.rejected(error);
    }

    // Register each raw hit during parsing. A malformed later hit may reject
    // the entire response, without requiring a second pass over that response.
    void track(Object hit, AtomicReference<String> rejection) {
        if (hit != null) failures.put(hit, rejection);
    }

    void mark(Object identity, String error) {
        if (error == null) failures.remove(identity);
        else track(identity, new AtomicReference<>(error));
    }

    <E> ImmutableList<E> toolCopy(List<E> source) {
        // Classify the original list before it becomes a short, apparently clean
        // snapshot. In particular, an opaque list has no explicit map entry.
        Outcome origin = originOf(source);
        ImmutableList<E> copy;
        if (origin.unknown() && !(source instanceof ImmutableList<?>)) {
            // Use the same single toArray read as ImmutableList.copyOf(Collection).
            // During the business copy even a late rejection is conclusive.
            Object[] hits = source.toArray();
            var builder = ImmutableList.<E>builderWithExpectedSize(hits.length);
            for (Object hit : hits) {
                @SuppressWarnings("unchecked")
                E value = (E) hit;
                builder.add(value);
                Outcome item = hitOrigin(hit);
                if (item.error() != null) origin = item;
                if (hit instanceof KnowledgebaseEntry entry && entry.retrievalOrigin == null)
                    entry.retrievalOrigin = Outcome.UNKNOWN;
            }
            copy = builder.build();
        } else {
            copy = ImmutableList.copyOf(source);
        }
        if (copy.isEmpty()) {
            if (origin.count() != null) return copy;
            // Guava canonicalizes empty copies. This empty view has unique identity
            // and can never contain an element of the wrong type.
            @SuppressWarnings("unchecked")
            ImmutableList<E> distinct =
                    (ImmutableList<E>) (ImmutableList<?>) Lists.charactersOf("");
            copy = distinct;
        }
        sources.put(copy, origin);
        return copy;
    }

    String failure(List<?> result) {
        return inspect(result, null).error();
    }

    <E> Outcome inspect(List<E> result, List<E> preview) {
        if (result == null) return Outcome.UNKNOWN;
        Outcome origin = sources.get(result);
        if (origin != null && origin.error() != null) return origin;

        if (result instanceof MarkedEmpty<E> empty) {
            if (empty.entries.isEmpty()) return empty.outcome;
            result = empty.entries;
        }
        if (!materialized(result)) return origin == null ? Outcome.UNKNOWN : origin;
        int size = result.size();
        if (size == 0) {
            Outcome empty = hitOrigin(result);
            if (empty.error() != null) return empty;
            return origin != null && origin.unknown() ? Outcome.UNKNOWN : Outcome.success(0);
        }
        // Check only references already in memory. A clean prefix cannot prove
        // that an unseen tail is clean, even if no failure occurred on this thread.
        boolean unknown = origin != null && origin.unknown();
        for (int i = 0; i < Math.min(size, KnowledgePreview.MAX_HITS); i++) {
            E hit = result.get(i);
            if (hit != null) {
                Outcome item = hitOrigin(hit);
                if (item.error() != null) return item;
                unknown |= item.unknown();
            }
            if (preview != null) preview.add(hit);
        }
        if (unknown) return Outcome.UNKNOWN;
        if (size > KnowledgePreview.MAX_HITS
                && (origin == null || origin.count() != size || !stable(result)))
            return Outcome.UNKNOWN;
        return Outcome.success(size);
    }

    void clear() {
        failures.clear();
        sources.clear();
    }
}
