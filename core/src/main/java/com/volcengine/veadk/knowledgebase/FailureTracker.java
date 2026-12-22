/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.ForwardingList;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.collect.MapMaker;
import java.lang.ref.WeakReference;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Rejections follow the result objects, even when a worker has no execution context. */
final class FailureTracker {
    static final FailureTracker VIKING = new FailureTracker();

    // Bound both the work and the temporary identity map for explicit adapter
    // transfers. This is separate from the number of hits eligible for preview.
    private static final int MAX_PROOF_HITS = 64;

    // Raw records and integration DTOs cannot carry our transient fields. The
    // value holds only provenance, never the weak identity key or a span.
    private final ConcurrentMap<Object, Supplier<Outcome>> rawHits =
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
    private static final Class<?> COPIES = Collections.nCopies(2, 0).getClass();
    private static final Set<Class<?>> IMMUTABLE =
            Set.copyOf(
                    List.of(
                            Collections.emptyList().getClass(),
                            Collections.singletonList(0).getClass(),
                            COPIES,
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
        // Both success and rejection belong to this exact version of the list.
        private Outcome origin;
        private boolean edited;

        private void invalidate() {
            // An edit can expose an unchecked tail. Require evidence from the
            // surviving entries instead of treating them as a new clean list.
            edited = !data.isEmpty() && (edited || origin != null);
            origin = null;
        }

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
            invalidate();
            return old;
        }

        @Override
        public void add(int index, E value) {
            data.add(index, value);
            invalidate();
            modCount++;
        }

        @Override
        public E remove(int index) {
            E old = data.remove(index);
            invalidate();
            modCount++;
            return old;
        }

        @Override
        public boolean removeIf(Predicate<? super E> filter) {
            // Compact the backing array once instead of shifting it after each match.
            if (!data.removeIf(filter)) return false;
            invalidate();
            modCount++;
            return true;
        }

        @Override
        protected void removeRange(int from, int to) {
            // AbstractList.clear and its sublists otherwise shift the tail per item.
            if (from == to) return;
            data.subList(from, to).clear();
            invalidate();
            modCount++;
        }
    }

    private static boolean stable(List<?> result) {
        return result instanceof MutableResults<?>
                || result instanceof ImmutableList<?>
                || IMMUTABLE.contains(result.getClass());
    }

    private Outcome batchOrigin(List<?> list) {
        return list instanceof MutableResults<?> batch ? batch.origin : sources.get(list);
    }

    private Outcome bind(List<?> list, Outcome origin) {
        if (list instanceof MutableResults<?> batch) {
            batch.origin = batch.origin == null ? origin : batch.origin.merge(origin);
            return batch.origin;
        }
        return sources.merge(list, origin, Outcome::merge);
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
        if (inMemory && result.isEmpty() && !(result instanceof MutableResults<?>)) {
            return outcome.count() != null ? result : new MarkedEmpty<>(result, outcome);
        }
        // A rejected source proves failure anywhere. A clean source only certifies
        // a complete reorder, never additional hits or an opaque destination.
        if (outcome.count() != null && (!inMemory || outcome.count() != result.size()))
            return result;
        if (outcome.count() != null
                && stable(result)
                && (outcome.count() > KnowledgePreview.MAX_HITS
                        || (stable(source) && batchOrigin(source) != null))) {
            outcome = verifyReorder(source, result, outcome);
        }
        Outcome merged = bind(result, outcome);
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

    private static Object convertedFrom(Object hit) {
        return hit instanceof KnowledgebaseEntry entry && entry.convertedFrom != null
                ? entry.convertedFrom.get()
                : null;
    }

    // A size match or clean preview cannot prove a permutation of a certified batch.
    private Outcome verifyReorder(List<?> source, List<?> result, Outcome success) {
        if (source == result) return success;
        if (!stable(source)) return Outcome.UNKNOWN;
        if (success.count() > MAX_PROOF_HITS
                && (source.getClass() != COPIES || result.getClass() != COPIES))
            return Outcome.UNKNOWN;
        var remaining = new IdentityHashMap<Object, Integer>();
        // nCopies can represent billions of occurrences with just one reference.
        if (source.getClass() == COPIES) {
            remaining.put(source.get(0), source.size());
        } else {
            for (var hit : source) remaining.merge(hit, 1, Integer::sum);
        }
        int occurrences = result.getClass() == COPIES ? result.size() : 1;
        for (int i = 0; i < result.size(); i += occurrences) {
            Object hit = result.get(i);
            // A literal null can be reordered like any other member. An absent
            // or collected conversion link cannot stand in for a literal null.
            Outcome item = hit == null ? null : hitOrigin(hit);
            if (item != null && item.error() != null) return item;
            Object key = hit;
            if (!remaining.containsKey(hit)) {
                key = convertedFrom(hit);
                if (key == null) return Outcome.UNKNOWN;
            }
            Integer copies = remaining.get(key);
            if (copies == null || copies < occurrences || (item != null && item.unknown()))
                return Outcome.UNKNOWN;
            if (copies == occurrences) remaining.remove(key);
            else remaining.put(key, copies - occurrences);
        }
        return remaining.isEmpty() ? success : Outcome.UNKNOWN;
    }

    private void rememberHits(List<?> list, Outcome origin) {
        if (!materialized(list)) return;
        int limit =
                Math.min(
                        list.size(), origin.unknown() ? KnowledgePreview.MAX_HITS : MAX_PROOF_HITS);
        if (list.getClass() == COPIES) limit = Math.min(limit, 1);
        for (int i = 0; i < limit; i++) {
            Object hit = list.get(i);
            // Only an actual hit credential survives an unknown selection.
            // Seeing a conversion's original in the prefix proves no such thing.
            if (hit != null && hitOrigin(hit) == null) rememberHit(hit, origin);
        }
    }

    void rememberHit(Object hit, Outcome origin) {
        if (hit instanceof KnowledgebaseEntry entry) {
            if (entry.retrievalOrigin == null) entry.retrievalOrigin = origin;
        } else if (hit != null) {
            rawHits.putIfAbsent(hit, () -> origin);
        }
    }

    void independent(List<?> result, int count) {
        if (result == null) return;
        Outcome origin = count < 0 ? Outcome.UNKNOWN : Outcome.success(count);
        if (result instanceof MutableResults<?> batch) batch.origin = origin;
        else sources.put(result, origin);
        rememberHits(result, count < 0 ? Outcome.UNKNOWN : Outcome.VERIFIED_HIT);
    }

    void transport(List<?> result, String error) {
        if (result == null) return;
        if (error == null) {
            // Parsing has already registered every raw hit.
            if (materialized(result)) bind(result, Outcome.success(result.size()));
        } else if (!(result instanceof MutableResults<?>)
                && materialized(result)
                && result.isEmpty()) {
            mark(result, error);
        } else {
            bind(result, Outcome.rejected(error));
        }
    }

    // Mapping is the business read. Carry evidence as each DTO is built, without
    // reconstructing the permutation or revisiting either list afterwards.
    <T> List<KnowledgebaseEntry> mapHits(
            List<T> source, Function<? super T, KnowledgebaseEntry> mapper) {
        class Mapping {
            Outcome origin =
                    source instanceof MutableResults<?> batch && batch.origin != null
                            ? batch.origin
                            : originOf(source);

            KnowledgebaseEntry apply(T hit) {
                var entry = convert(hit, mapper.apply(hit));
                if (hit == null && entry == null) return null;
                Outcome item = hitOrigin(entry);
                if (item == null) {
                    if (origin.count() == null) rememberHit(entry, Outcome.UNKNOWN);
                } else if (item.count() == null) {
                    origin = origin.merge(item);
                }
                return entry;
            }
        }
        var mapping = new Mapping();
        var result = source.stream().sequential().map(mapping::apply).toList();
        if (result.isEmpty()) {
            // Stream.toList() can share an empty singleton across requests.
            result = Collections.unmodifiableList(new ArrayList<>());
        }
        bind(result, mapping.origin);
        return result;
    }

    KnowledgebaseEntry convert(Object hit, KnowledgebaseEntry entry) {
        if (entry != null) {
            Outcome origin = hitOrigin(hit);
            if (hit != null && hit != entry) entry.convertedFrom = new WeakReference<>(hit);
            if (origin != null) {
                if (entry.retrievalOrigin == null) entry.retrievalOrigin = origin;
                else entry.retrievalOrigin = entry.retrievalOrigin.merge(origin);
            }
        }
        return entry;
    }

    private Outcome hitOrigin(Object hit) {
        if (hit == null) return Outcome.UNKNOWN;
        if (hit instanceof KnowledgebaseEntry entry) return entry.retrievalOrigin;
        var origin = rawHits.get(hit);
        // No registration is different from a confirmed successful SDK response.
        return origin == null ? null : origin.get();
    }

    // Register each raw hit during parsing. A malformed later hit may reject
    // the entire response, without requiring a second pass over that response.
    void track(Object hit, AtomicReference<String> rejection) {
        if (hit != null)
            rawHits.put(
                    hit,
                    () -> {
                        String error = rejection.get();
                        return error == null ? Outcome.VERIFIED_HIT : Outcome.rejected(error);
                    });
    }

    void mark(Object identity, String error) {
        if (error == null) rawHits.remove(identity);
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
                if (item == null) rememberHit(hit, Outcome.UNKNOWN);
                else if (item.error() != null) origin = item;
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
        Outcome origin = batchOrigin(result);
        if (origin != null && origin.error() != null) return origin;

        if (result instanceof MarkedEmpty<E> empty) {
            if (empty.entries.isEmpty()) return empty.outcome;
            result = empty.entries;
        }
        if (!materialized(result)) return origin == null ? Outcome.UNKNOWN : origin;
        int size = result.size();
        if (size == 0) {
            Outcome empty = hitOrigin(result);
            if (empty != null && empty.error() != null) return empty;
            return origin != null && origin.unknown() ? Outcome.UNKNOWN : Outcome.success(0);
        }
        // Check only references already in memory. A clean prefix cannot prove
        // that an unseen tail is clean, even if no failure occurred on this thread.
        boolean unknown = origin != null && origin.unknown();
        boolean needsProof =
                origin == null && result instanceof MutableResults<?> batch && batch.edited;
        for (int i = 0; i < Math.min(size, KnowledgePreview.MAX_HITS); i++) {
            E hit = result.get(i);
            if (hit != null) {
                Outcome item = hitOrigin(hit);
                if (item == null) unknown |= needsProof;
                else {
                    if (item.error() != null) return item;
                    unknown |= item.unknown();
                }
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
        rawHits.clear();
        sources.clear();
    }
}
