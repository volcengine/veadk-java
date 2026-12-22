/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.ForwardingList;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.collect.MapMaker;
import java.util.List;
import java.util.concurrent.ConcurrentMap;

/** Rejections follow the result objects, even when a worker has no execution context. */
final class FailureTracker {
    static final FailureTracker VIKING = new FailureTracker();

    // Weak keys compare by identity. Only the rejection category outlives an execution,
    // without retaining the response, its contents or its trace context.
    private final ConcurrentMap<Object, String> failures = new MapMaker().weakKeys().makeMap();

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

    <E> List<E> forward(List<E> entries, String error) {
        if (entries == null) return null;
        if (entries.isEmpty()) {
            return new RejectedEmpty<>(entries, error);
        }
        mark(entries, error);
        return entries;
    }

    void mark(List<?> result, String error) {
        if (result == null) return;
        if (result.isEmpty()) {
            // Only per-call lists can carry an empty failure.
            if (error == null) failures.remove(result);
            else failures.put(result, error);
        } else if (error != null) {
            for (Object hit : result) {
                if (hit instanceof KnowledgebaseEntry entry) entry.retrievalError = error;
                else if (hit != null) failures.put(hit, error);
            }
        }
    }

    private String emptyFailure(List<?> result) {
        return result instanceof RejectedEmpty<?> empty ? empty.error : failures.get(result);
    }

    <E> ImmutableList<E> toolCopy(List<E> source) {
        ImmutableList<E> copy = ImmutableList.copyOf(source);
        if (!copy.isEmpty()) return copy;
        String error = emptyFailure(source);
        if (error == null) return copy;

        // Guava canonicalizes empty copyOf, builder and subList results. Its immutable
        // string view gives each failed call a distinct list while preserving the public
        // ImmutableList return type. The empty view can never contain an element.
        @SuppressWarnings("unchecked")
        ImmutableList<E> rejected = (ImmutableList<E>) (ImmutableList<?>) Lists.charactersOf("");
        failures.put(rejected, error);
        return rejected;
    }

    String failure(List<?> result) {
        return failure(result, null);
    }

    <E> String failure(List<E> result, List<E> preview) {
        if (result == null) return null;
        String emptyError = emptyFailure(result);
        if (emptyError != null && result.isEmpty()) return emptyError;
        // Only the preview window can contribute documents. A previous rejection must
        // never force a complete traversal of an unrelated, potentially lazy fallback.
        int remaining = KnowledgePreview.MAX_HITS;
        var hits = result.iterator();
        while (remaining-- > 0 && hits.hasNext()) {
            E hit = hits.next();
            // Preview the same objects we checked, without a second read of a lazy list.
            if (preview != null) preview.add(hit);
            if (hit == null) continue;
            String error =
                    hit instanceof KnowledgebaseEntry entry
                            ? entry.retrievalError
                            : failures.get(hit);
            if (error != null) return error;
        }
        return null;
    }

    void clear() {
        failures.clear();
    }
}
