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

    private enum State {
        ACTIVE,
        CANCELLED,
        FINISHED
    }

    private State state = State.ACTIVE;

    static List<KnowledgebaseEntry> sync(BaseKnowledgebaseBackend backend, String query, int topK)
            throws IOException {
        return new Retrieval().search(backend, query, topK, Context.current(), false);
    }

    static Single<List<KnowledgebaseEntry>> async(
            BaseKnowledgebaseBackend backend, String query, int topK) {
        Span caller = Span.current();
        Retrieval enclosing = Context.current().get(KEY);
        return Single.defer(
                () -> {
                    Context parent = subscriptionParent(caller, enclosing);
                    Retrieval retrieval = new Retrieval();
                    return Single.fromCallable(
                                    () -> retrieval.search(backend, query, topK, parent, true))
                            .doOnDispose(retrieval::cancel);
                });
    }

    private static Context subscriptionParent(Span caller, Retrieval enclosing) {
        // A subscribeOn worker may lack a parent. Never replace subscriber baggage or other keys.
        Context subscriber = Context.current();
        if (Span.fromContext(subscriber).getSpanContext().isValid()) return subscriber;
        if (caller.getSpanContext().isValid()) subscriber = subscriber.with(caller);
        if (enclosing != null && subscriber.get(KEY) == null)
            subscriber = subscriber.with(KEY, enclosing);
        return subscriber;
    }

    private List<KnowledgebaseEntry> search(
            BaseKnowledgebaseBackend backend, String query, int topK, Context parent, boolean async)
            throws IOException {
        try (var observation =
                KnowledgeTelemetry.retrieval(parent.with(KEY, this), backend, query, topK)) {
            try {
                var entries = backend.search(query, topK);
                if (async && entries == null) {
                    // Single.fromCallable rejects null after the callable returns. Let RxJava
                    // create the original exception, without changing synchronous behavior.
                    observation.failed("NullPointerException");
                    return null;
                }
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
                state = State.FINISHED;
                failures.clear();
                active.clear();
            }
        }
    }

    synchronized boolean start(KnowledgeTelemetry observation) {
        // A captured context can outlive search(). Later requests finish independently.
        if (state == State.ACTIVE) active.push(observation);
        return state != State.CANCELLED;
    }

    synchronized void end(KnowledgeTelemetry observation) {
        active.remove(observation);
    }

    synchronized void mark(List<?> result, String error) {
        if (state == State.ACTIVE) failures.put(result, new Failure(error, result.isEmpty()));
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
            if (state != State.ACTIVE) return;
            state = State.CANCELLED;
            failures.clear();
            pending = List.copyOf(active);
            active.clear();
        }
        // Dispose can run on another thread. That thread ends the signals only. The worker
        // that installed each Context owns its Scope and restores it when the backend returns.
        pending.forEach(KnowledgeTelemetry::cancel);
    }
}
