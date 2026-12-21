/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.volcengine.veadk.knowledgebase.backends.BaseKnowledgebaseBackend;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.reactivex.rxjava3.core.Single;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;

/** Per execution, including each subscription to the same cold Single. */
final class Retrieval {
    static final ContextKey<Retrieval> KEY = ContextKey.named("veadk-knowledge-retrieval");
    private final ArrayDeque<KnowledgeTelemetry> active = new ArrayDeque<>();

    private record Failure(String error, boolean initiallyEmpty) {}

    private final IdentityHashMap<List<?>, Failure> failures = new IdentityHashMap<>();
    private boolean closed;

    static Single<List<KnowledgebaseEntry>> async(
            BaseKnowledgebaseBackend backend, String query, int topK) {
        Context caller = Context.current();
        return Single.defer(
                () -> {
                    // Prefer the subscribing span. A subscribeOn worker may have no context of its
                    // own.
                    Context subscriber = Context.current();
                    Context base =
                            Span.fromContext(subscriber).getSpanContext().isValid()
                                            || caller == Context.root()
                                    ? subscriber
                                    : caller;
                    var probe = subscriber.get(VikingKnowledgeProbe.KEY);
                    Context parent =
                            probe == null ? base : base.with(VikingKnowledgeProbe.KEY, probe);
                    Retrieval retrieval = new Retrieval();
                    return Single.fromCallable(() -> retrieval.search(backend, query, topK, parent))
                            .doOnDispose(retrieval::cancel);
                });
    }

    List<KnowledgebaseEntry> search(
            BaseKnowledgebaseBackend backend, String query, int topK, Context parent)
            throws IOException {
        try (var observation =
                KnowledgeTelemetry.retrieval(parent.with(KEY, this), backend, query, topK)) {
            try {
                var entries = backend.search(query, topK);
                String error = failure(entries);
                if (error != null) {
                    observation.failed(error);
                    var enclosing = parent.get(KEY);
                    if (enclosing != null) enclosing.mark(entries, error);
                } else {
                    observation.results(entries);
                }
                return entries;
            } catch (IOException | RuntimeException | Error ex) {
                observation.failed(ex.getClass().getSimpleName());
                throw ex;
            }
        } finally {
            synchronized (this) {
                closed = true;
                failures.clear();
                active.clear();
            }
        }
    }

    synchronized boolean start(KnowledgeTelemetry observation) {
        if (closed) return false;
        active.push(observation);
        return true;
    }

    synchronized void end(KnowledgeTelemetry observation) {
        active.remove(observation);
    }

    synchronized void mark(List<?> result, String error) {
        if (!closed) failures.put(result, new Failure(error, result.isEmpty()));
    }

    synchronized String failure(List<?> result) {
        // Filling a failed empty list is a fallback. Hits delivered by a rejected request
        // were already present on failure and must never be exported as a successful preview.
        Failure failure = failures.get(result);
        if (failure == null || (failure.initiallyEmpty() && !result.isEmpty())) return null;
        return failure.error();
    }

    private void cancel() {
        List<KnowledgeTelemetry> pending;
        synchronized (this) {
            closed = true;
            failures.clear();
            pending = List.copyOf(active);
            active.clear();
        }
        // Dispose can run on another thread. That thread ends the signals only. The worker
        // that installed each Context owns its Scope and restores it when the backend returns.
        pending.forEach(KnowledgeTelemetry::cancel);
    }
}
