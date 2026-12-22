/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.ForwardingList;
import com.google.common.collect.MapMaker;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;

/** Inspect backend lists without holding the cancellation lock or the marker lock. */
final class FailureTracker {
    // Guava weak keys use identity, so neither the hits nor their contents are retained.
    private volatile ConcurrentMap<Object, String> failures;

    private boolean closed;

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
            reject(entries, error);
            return new RejectedEmpty<>(entries, error);
        }
        for (E entry : entries) {
            if (entry instanceof KnowledgebaseEntry hit) hit.retrievalError = error;
            if (entry != null) reject(entry, error);
        }
        return entries;
    }

    void mark(List<?> result, String error) {
        if (result == null) return;
        if (error == null) {
            // ImmutableList.copyOf can reuse a shared empty list on a later successful search.
            var known = failures;
            if (known != null && result.isEmpty()) known.remove(result);
            return;
        }
        if (result.isEmpty()) {
            reject(result, error);
        } else {
            for (Object hit : result) {
                if (hit != null) reject(hit, error);
            }
        }
    }

    synchronized void reject(Object identity, String error) {
        if (closed) return;
        if (failures == null) failures = new MapMaker().weakKeys().concurrencyLevel(1).makeMap();
        failures.put(identity, error);
    }

    String failure(List<?> result) {
        return failure(result, null);
    }

    String failure(List<?> result, BiConsumer<Object, String> forward) {
        if (result == null) return null;
        var known = failures;
        if (result.isEmpty()) {
            String error =
                    result instanceof RejectedEmpty<?> empty
                            ? empty.error
                            : known == null ? null : known.get(result);
            if (error != null && forward != null) forward.accept(result, error);
            return error;
        }
        // A mixed list must not produce a preview. Only rejected entries keep their
        // status if the enclosing backend subsequently filters the list.
        String first = null;
        // With no local failure, check only the preview window for entries that crossed
        // threads. Avoid materializing an arbitrary backend's entire lazy result.
        int remaining = known == null ? KnowledgePreview.MAX_HITS : Integer.MAX_VALUE;
        var hits = result.iterator();
        while (remaining-- > 0 && hits.hasNext()) {
            Object hit = hits.next();
            if (hit == null) continue;
            String error = known == null ? null : known.get(hit);
            if (error == null && hit instanceof KnowledgebaseEntry entry)
                error = entry.retrievalError;
            if (error == null) continue;
            if (forward == null) return error;
            if (first == null) first = error;
            forward.accept(hit, error);
        }
        return first;
    }

    synchronized void clear() {
        closed = true;
        failures = null;
    }
}
