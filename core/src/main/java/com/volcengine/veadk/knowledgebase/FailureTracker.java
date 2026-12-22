/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.ForwardingList;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.collect.MapMaker;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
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
    private static final Set<Class<?>> MATERIALIZED =
            Set.copyOf(
                    List.of(
                            ArrayList.class,
                            LinkedList.class,
                            new ArrayList<>().subList(0, 0).getClass(),
                            Arrays.asList().getClass(),
                            Collections.emptyList().getClass(),
                            Collections.singletonList(0).getClass(),
                            Collections.nCopies(2, 0).getClass(),
                            List.of().getClass(),
                            List.of(0).getClass(),
                            List.of(0, 1, 2).getClass(),
                            java.util.stream.Stream.empty().toList().getClass()));

    private static boolean materialized(List<?> list) {
        return list instanceof ImmutableList<?> || MATERIALIZED.contains(list.getClass());
    }

    // An empty failure has no entry to carry its status across a scheduler boundary.
    // Delegate to the original list so a mutable fallback can still be populated.
    private static final class RejectedEmpty<E> extends ForwardingList<E> {
        private final List<E> entries;
        private final String error;

        RejectedEmpty(List<E> entries, String error) {
            this.entries = entries;
            this.error = error;
        }

        @Override
        protected List<E> delegate() {
            return entries;
        }
    }

    <E> List<E> forward(List<?> source, List<E> result) {
        if (result == null || source == null) return result;
        Outcome outcome;
        try {
            outcome = inspect(source, null);
        } catch (RuntimeException ignored) {
            outcome = Outcome.UNKNOWN;
        }
        boolean inMemory = materialized(result);
        if (inMemory && result.isEmpty()) {
            // A shared empty singleton must never inherit another call's status.
            return outcome.error() == null ? result : new RejectedEmpty<>(result, outcome.error());
        }
        // A rejected source proves failure anywhere. A clean source only certifies
        // a complete reorder, never additional hits or an opaque destination.
        if (outcome.count() != null && (!inMemory || outcome.count() != result.size()))
            return result;
        sources.merge(result, outcome, Outcome::merge);
        return result;
    }

    void independent(List<?> result, int count) {
        if (result != null)
            sources.put(result, count < 0 ? Outcome.UNKNOWN : Outcome.success(count));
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

    // During Viking's existing DTO conversion each converted hit gets only its own
    // marker. Adapters that reorder or combine lists never enumerate their output.
    KnowledgebaseEntry convert(Object hit, KnowledgebaseEntry entry) {
        if (hit != null && entry != null) {
            String error = hitError(hit);
            if (error != null) entry.retrievalError = error;
        }
        return entry;
    }

    private String hitError(Object hit) {
        if (hit instanceof KnowledgebaseEntry entry) return entry.retrievalError;
        var rejection = failures.get(hit);
        return rejection == null ? null : rejection.get();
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

    private String emptyFailure(List<?> result) {
        return result instanceof RejectedEmpty<?> empty ? empty.error : hitError(result);
    }

    <E> ImmutableList<E> toolCopy(List<E> source) {
        ImmutableList<E> copy = ImmutableList.copyOf(source);
        if (!copy.isEmpty()) {
            Outcome outcome = sources.get(source);
            if (outcome != null) sources.put(copy, outcome);
            return copy;
        }
        String error = emptyFailure(source);
        Outcome outcome = sources.get(source);
        if (outcome != null && outcome.error() != null) error = outcome.error();
        if (error == null) return copy;

        // Guava canonicalizes empty copyOf, builder and subList results. Its immutable
        // string view gives each failed call a distinct list while preserving the public
        // ImmutableList return type. The empty view can never contain an element.
        @SuppressWarnings("unchecked")
        ImmutableList<E> rejected = (ImmutableList<E>) (ImmutableList<?>) Lists.charactersOf("");
        mark(rejected, error);
        return rejected;
    }

    String failure(List<?> result) {
        return inspect(result, null).error();
    }

    <E> Outcome inspect(List<E> result, List<E> preview) {
        if (result == null) return Outcome.UNKNOWN;
        Outcome origin = sources.get(result);
        if (origin != null && origin.error() != null) return origin;

        if (result instanceof RejectedEmpty<E> empty) {
            if (empty.entries.isEmpty()) return Outcome.rejected(empty.error);
            result = empty.entries;
        }
        if (!materialized(result)) return origin == null ? Outcome.UNKNOWN : origin;
        int size = result.size();
        if (size == 0) {
            String error = emptyFailure(result);
            return error == null ? Outcome.success(0) : Outcome.rejected(error);
        }
        // Check only references already in memory. A clean prefix cannot prove
        // that an unseen tail is clean, even if no failure occurred on this thread.
        for (int i = 0; i < Math.min(size, KnowledgePreview.MAX_HITS); i++) {
            E hit = result.get(i);
            if (hit != null) {
                String error = hitError(hit);
                if (error != null) return Outcome.rejected(error);
            }
            if (preview != null) preview.add(hit);
        }
        if (origin != null && origin.unknown()) return Outcome.UNKNOWN;
        if (size > KnowledgePreview.MAX_HITS && (origin == null || origin.count() != size))
            return Outcome.UNKNOWN;
        return Outcome.success(size);
    }

    void clear() {
        failures.clear();
        sources.clear();
    }
}
