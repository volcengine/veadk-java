/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.google.common.collect.MapMaker;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;

/** Writers hold the retrieval lock. Readers inspect user lists outside that lock. */
final class FailureTracker {
    // Guava weak keys use identity, so neither the hits nor their contents are retained.
    private volatile ConcurrentMap<Object, String> failures;

    void mark(List<?> result, String error) {
        if (result == null) return;
        if (error == null) {
            // ImmutableList.copyOf can reuse a shared empty list on a later successful search.
            if (failures != null && result.isEmpty()) failures.remove(result);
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

    void reject(Object identity, String error) {
        if (failures == null) failures = new MapMaker().weakKeys().concurrencyLevel(1).makeMap();
        failures.put(identity, error);
    }

    String failure(List<?> result) {
        return failure(result, null);
    }

    String failure(List<?> result, BiConsumer<Object, String> forward) {
        var known = failures;
        if (known == null || result == null) return null;
        if (result.isEmpty()) {
            String error = known.get(result);
            if (error != null && forward != null) forward.accept(result, error);
            return error;
        }
        // A mixed list must not produce a preview. Only rejected entries keep their
        // status if the enclosing backend subsequently filters the list.
        String first = null;
        for (Object hit : result) {
            if (hit == null) continue;
            String error = known.get(hit);
            if (error == null) continue;
            if (forward == null) return error;
            if (first == null) first = error;
            forward.accept(hit, error);
        }
        return first;
    }

    void clear() {
        failures = null;
    }
}
