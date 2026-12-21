/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.volcengine.veadk.knowledgebase.backends.BaseKnowledgebaseBackend;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Per execution, including each subscription to the same cold Single. */
final class Retrieval implements AutoCloseable {
    static final ContextKey<Retrieval> KEY = ContextKey.named("veadk-knowledge-retrieval");
    private final ArrayDeque<KnowledgeTelemetry> active = new ArrayDeque<>();
    private final ArrayDeque<Retrieval> children = new ArrayDeque<>();
    private final FailureTracker failures = new FailureTracker();
    private final Object treeLock;
    private Retrieval enclosing;

    private enum State {
        ACTIVE,
        CANCELLED,
        FINISHED
    }

    private State state = State.ACTIVE;

    private Retrieval(Context execution, Retrieval assembledWithin) {
        var current = execution.get(KEY);
        var parent = current != null ? current : assembledWithin;
        treeLock = parent == null ? new Object() : parent.treeLock;
        synchronized (treeLock) {
            if (parent != null && parent.state == State.ACTIVE) {
                enclosing = parent;
                parent.children.push(this);
            } else if (current != null && current.state == State.CANCELLED) {
                state = State.CANCELLED;
            }
        }
    }

    static List<KnowledgebaseEntry> sync(BaseKnowledgebaseBackend backend, String query, int topK)
            throws IOException {
        try (var retrieval = new Retrieval(Context.current(), null)) {
            return retrieval.search(backend, query, topK, Function.identity());
        }
    }

    static <T> Single<T> async(
            BaseKnowledgebaseBackend backend,
            String query,
            int topK,
            Function<List<KnowledgebaseEntry>, T> convert) {
        // A worker can have its own span but still return a result to an active enclosing
        // retrieval. Never retain the assembly span or use it as a new subscriber's parent.
        var enclosing = new WeakReference<>(Context.current().get(KEY));
        Function<List<KnowledgebaseEntry>, T> checked =
                entries ->
                        convert.apply(
                                Objects.requireNonNull(
                                        entries, "The callable returned a null value"));
        return Single.create(
                emitter -> {
                    T result;
                    try (var retrieval = new Retrieval(Context.current(), enclosing.get())) {
                        // Disposal gates the emitter before the cancellation callback runs.
                        emitter.setCancellable(retrieval::cancel);
                        if (emitter.isDisposed()) return;
                        result = retrieval.search(backend, query, topK, checked);
                    }
                    emitter.onSuccess(result);
                });
    }

    private <T> T search(
            BaseKnowledgebaseBackend backend,
            String query,
            int topK,
            Function<List<KnowledgebaseEntry>, T> convert)
            throws IOException {
        try (var observation =
                KnowledgeTelemetry.retrieval(
                        Context.current().with(KEY, this), backend, query, topK)) {
            try {
                var entries = backend.search(query, topK);
                // Include the tool's immutable copy in the operation and forward the list
                // actually returned to its caller, even when it is an empty failure.
                T result = convert.apply(entries);
                observe(observation, entries, result);
                return result;
            } catch (IOException | RuntimeException | Error ex) {
                observation.failed(ex.getClass().getSimpleName());
                throw ex;
            }
        }
    }

    private void observe(
            KnowledgeTelemetry observation, List<KnowledgebaseEntry> entries, Object result) {
        try {
            String error = failures.failure(entries, enclosing == null ? null : enclosing::reject);
            if (enclosing != null
                    && result instanceof SearchKnowledgebaseResponse response
                    && response.getKnowledgebaseEntries().isEmpty()) {
                // The tool creates a new immutable list. Empty failures have no entry identity.
                enclosing.mark(response.getKnowledgebaseEntries(), error);
            }
            if (error != null) observation.failed(error);
            else observation.results(entries);
        } catch (RuntimeException ignored) {
            // A lazy backend can fail during inspection. Omit the preview and return its list
            // intact.
        }
    }

    private void reject(Object identity, String error) {
        synchronized (treeLock) {
            if (state == State.ACTIVE) failures.reject(identity, error);
        }
    }

    @Override
    public void close() {
        synchronized (treeLock) {
            if (state == State.ACTIVE) state = State.FINISHED;
            if (enclosing != null) enclosing.children.remove(this);
            enclosing = null;
            failures.clear();
            active.clear();
            children.clear();
        }
    }

    boolean start(KnowledgeTelemetry observation) {
        synchronized (treeLock) {
            // A context captured before normal completion can be reused independently.
            if (state == State.ACTIVE) active.push(observation);
            return state != State.CANCELLED;
        }
    }

    boolean end(KnowledgeTelemetry observation) {
        synchronized (treeLock) {
            active.remove(observation);
            return state != State.CANCELLED;
        }
    }

    void mark(List<?> result, String error) {
        synchronized (treeLock) {
            if (state == State.ACTIVE) failures.mark(result, error);
        }
    }

    String failure(List<?> result) {
        return failures.failure(result);
    }

    private void cancel() {
        List<KnowledgeTelemetry> pending;
        long endNanos;
        Instant endTime;
        synchronized (treeLock) {
            // RxJava disposes the cancellable after normal completion as well.
            if (state != State.ACTIVE) return;
            pending = new ArrayList<>();
            endNanos = System.nanoTime();
            endTime = Instant.now();
            claimCancellation(pending);
        }
        // A synchronous exporter must not delay subscribeOn's interruption of the
        // blocking worker. Only the worker that installed each Scope closes it.
        if (!pending.isEmpty()) {
            Schedulers.io()
                    .scheduleDirect(
                            () ->
                                    pending.forEach(
                                            observation -> observation.cancel(endNanos, endTime)));
        }
    }

    // Claim all active descendants atomically before any exporter can block.
    private void claimCancellation(List<KnowledgeTelemetry> pending) {
        if (state != State.ACTIVE) return;
        state = State.CANCELLED;
        for (var child : children) child.claimCancellation(pending);
        pending.addAll(active);
        failures.clear();
        active.clear();
        children.clear();
    }
}
