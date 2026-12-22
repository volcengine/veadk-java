/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.volcengine.veadk.Version;
import com.volcengine.veadk.knowledgebase.backends.BaseKnowledgebaseBackend;
import com.volcengine.veadk.knowledgebase.backends.opensearch.OpensearchKnowledgebaseBackend;
import com.volcengine.veadk.knowledgebase.backends.viking.VikingKnowledgebaseBackend;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Internal observation shared by the retrieval facade and Viking transport. */
public final class KnowledgeTelemetry implements AutoCloseable {
    private static final String SCOPE = "veadk.knowledgebase";
    private static final String OUTCOME = "veadk.retrieval.outcome";
    private static final String CLIENT = "knowledge_search_knowledge";
    private static final List<Double> RETRIEVAL_BUCKETS =
            List.of(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0);
    private static final List<Double> CLIENT_BUCKETS =
            List.of(
                    0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96,
                    81.92);
    // Sampling and meter initialization can block past the cancellation time.
    // Start both clocks before registering the observation with the execution.
    private final Instant startTime = Instant.now();
    private final long started = System.nanoTime();
    private final AtomicBoolean ended = new AtomicBoolean();
    private final Retrieval owner;

    private record Cancellation(long nanos, Instant time) {}

    private boolean initialized;
    private Cancellation pendingCancellation;
    // Only Retrieval accesses this under the execution tree lock. The original
    // owner continues to identify that lock after a client changes parents.
    Retrieval registeredWith;
    private final Attributes labels;
    private final String query;
    private final int topK;
    private Span span = Span.getInvalid();
    private Scope scope = Scope.noop();
    private Context context;
    private DoubleHistogram histogram;
    private final AtomicReference<String> error = new AtomicReference<>();
    private boolean unknown;
    private Long resultCount;
    private List<KnowledgebaseEntry> entries;
    private JsonNode hits;

    static KnowledgeTelemetry retrieval(
            Context parent, BaseKnowledgebaseBackend backend, String query, int topK) {
        String name =
                backend instanceof VikingKnowledgebaseBackend
                        ? "viking"
                        : backend instanceof OpensearchKnowledgebaseBackend
                                ? "opensearch"
                                : "custom";
        var labels =
                Attributes.builder()
                        .put("gen_ai.operation.name", "retrieval")
                        .put("veadk.knowledge.backend", name)
                        .build();
        var spanAttributes = labels.toBuilder();
        if (topK > 0) spanAttributes.put("gen_ai.retrieval.top_k", (long) topK);
        if (name.equals("viking")) spanAttributes.put("gen_ai.provider.name", "volcengine");
        return new KnowledgeTelemetry(parent, false, labels, spanAttributes.build(), query, topK);
    }

    public static KnowledgeTelemetry viking(String collection, String query, int topK) {
        var labels =
                Attributes.builder()
                        .put("gen_ai.operation.name", CLIENT)
                        .put("gen_ai.system", "viking_knowledge")
                        .put("gen_ai.operation.type", "tool")
                        .put("instrumentation_source", "veadk")
                        .put("gen_ai.knowledge.collection", collection)
                        .build();
        return new KnowledgeTelemetry(Context.current(), true, labels, labels, query, topK);
    }

    private KnowledgeTelemetry(
            Context parent,
            boolean client,
            Attributes labels,
            Attributes initial,
            String query,
            int topK) {
        owner = parent.get(Retrieval.KEY);
        this.labels = labels;
        this.query = query;
        this.topK = topK;
        context = parent;
        // Reserve this observation before invoking any provider or onStart hook.
        // A finishing parent can then transfer it while the provider is blocked.
        if (owner != null && !owner.start(this)) cancel(System.nanoTime(), Instant.now());
        var telemetry = GlobalOpenTelemetry.getOrNoop();
        try {
            var meter =
                    telemetry
                            .meterBuilder(SCOPE)
                            .setInstrumentationVersion(Version.JAVA_VEADK_VERSION)
                            .build();
            histogram =
                    meter.histogramBuilder(
                                    client
                                            ? "knowledge.client.operation.duration"
                                            : "gen_ai.retrieval.duration")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(
                                    client ? CLIENT_BUCKETS : RETRIEVAL_BUCKETS)
                            .build();
            if (!histogram.isEnabled()) histogram = null;
        } catch (RuntimeException ignored) {
            histogram = null;
        }
        try {
            var tracer = telemetry.getTracer(SCOPE, Version.JAVA_VEADK_VERSION);
            if (tracer.isEnabled()) {
                Span child =
                        tracer.spanBuilder(client ? CLIENT : "retrieval")
                                .setSpanKind(client ? SpanKind.CLIENT : SpanKind.INTERNAL)
                                .setParent(parent)
                                .setStartTimestamp(startTime)
                                .setAllAttributes(initial)
                                .startSpan();
                // A no-op tracer may return the parent. Never change or end the caller's span.
                if (child.getSpanContext().isValid()
                        && !child.getSpanContext()
                                .equals(Span.fromContext(parent).getSpanContext())) {
                    span = child;
                    context = parent.with(span);
                }
            }
        } catch (RuntimeException ignored) {
            // A trace failure leaves independent duration recording available.
        }
        attempt(() -> scope = context.makeCurrent());
        Cancellation pending;
        synchronized (this) {
            initialized = true;
            pending = pendingCancellation;
            pendingCancellation = null;
        }
        if (pending != null) finish("CancellationException", pending.nanos(), pending.time());
    }

    void results(List<KnowledgebaseEntry> entries, boolean reusedSnapshot) {
        try {
            if (ended.get()) return;
            boolean recording = span.isRecording();
            if (!recording && histogram == null) return;

            List<KnowledgebaseEntry> preview =
                    recording && KnowledgePreview.enabled() ? new ArrayList<>() : null;
            var outcome = FailureTracker.VIKING.inspect(entries, preview, reusedSnapshot);
            if (outcome.error() != null) {
                failed(outcome.error());
            } else if (outcome.unknown()) {
                unknown = true;
            } else if (recording) {
                resultCount = outcome.count();
                // A certified lazy result can supply its count without fetching any documents.
                if (preview != null && (!preview.isEmpty() || resultCount == 0))
                    this.entries = preview;
            }
        } catch (RuntimeException ignored) {
            // Inspection must not fail a search or export an unverified lazy result.
            unknown = true;
        }
    }

    public void failed(String type) {
        error.compareAndSet(null, type);
    }

    public void response(JsonNode hits) {
        this.hits = hits;
    }

    /** Bind an already parsed hit to this response without retaining its span. */
    public <T> T hit(T entry) {
        FailureTracker.VIKING.track(entry, error);
        return entry;
    }

    public <T> List<T> outcome(List<T> result) {
        FailureTracker.VIKING.transport(result, error.get());
        return result;
    }

    /** Preserve the original hit's provenance when an adapter creates a new DTO. */
    public static KnowledgebaseEntry forwardHit(Object source, KnowledgebaseEntry converted) {
        return FailureTracker.VIKING.convert(source, converted);
    }

    /** Convert every hit exactly once and carry the source batch into an immutable result. */
    public static <T> List<KnowledgebaseEntry> mapHits(
            List<T> source, Function<? super T, KnowledgebaseEntry> mapper) {
        return FailureTracker.VIKING.mapHits(source, mapper);
    }

    /** Record an independently obtained hit while constructing a result. */
    public static KnowledgebaseEntry independentHit(KnowledgebaseEntry hit) {
        FailureTracker.VIKING.rememberHit(hit, FailureTracker.Outcome.VERIFIED_HIT);
        return hit;
    }

    /** Mutable storage for SDK results whose batch provenance expires on edits. */
    public static <E> List<E> mutableResults() {
        return new FailureTracker.MutableResults<>();
    }

    /** Declare a fresh independent result, e.g. a cache replacing all upstream hits. */
    public static <T extends List<KnowledgebaseEntry>> T independent(T result, int count) {
        FailureTracker.VIKING.independent(result, count);
        return result;
    }

    /**
     * Transfer provenance when returning all the source hits in a new list or order.
     * After filtering, pass only the retained sources. Use a fresh list per composition.
     */
    public static <T> List<T> forward(List<?> source, List<T> converted) {
        try {
            return FailureTracker.VIKING.forward(source, converted);
        } catch (RuntimeException ignored) {
            // Instrumentation must not turn inspection of a lazy list into a business error.
        }
        return converted;
    }

    void cancel(long endNanos, Instant endTime) {
        synchronized (this) {
            // Never wait for a provider or end an uninitialized span. Its worker
            // will finish it with the original cancellation timestamp.
            if (!initialized) {
                pendingCancellation = new Cancellation(endNanos, endTime);
                return;
            }
        }
        finish("CancellationException", endNanos, endTime);
    }

    @Override
    public void close() {
        try {
            if (owner == null || owner.end(this)) finish(error.get(), System.nanoTime(), null);
        } finally {
            attempt(scope::close);
        }
    }

    private void finish(String failure, long endNanos, Instant endTime) {
        if (!ended.compareAndSet(false, true)) return;
        long elapsed = endNanos - started;
        double seconds = elapsed / 1_000_000_000.0;
        try {
            if (failure != null) {
                attempt(() -> span.setAttribute("error.type", failure));
                attempt(() -> span.setStatus(StatusCode.ERROR));
            } else if (unknown) {
                attempt(() -> span.setAttribute(OUTCOME, "unknown"));
            } else {
                attempt(
                        () -> {
                            if (!span.isRecording()) return;
                            if (resultCount != null)
                                span.setAttribute("veadk.retrieval.result_count", resultCount);
                            if (!KnowledgePreview.enabled()) return;
                            if (entries != null) KnowledgePreview.retrieval(span, query, entries);
                            else if (hits != null) KnowledgePreview.viking(span, query, topK, hits);
                        });
            }
            if (histogram != null) {
                attempt(
                        () -> {
                            Attributes attributes = labels;
                            if (failure != null)
                                attributes = labels.toBuilder().put("error.type", failure).build();
                            else if (unknown)
                                attributes = labels.toBuilder().put(OUTCOME, "unknown").build();
                            histogram.record(seconds, attributes, context);
                        });
            }
        } finally {
            // Pair the explicit start with our monotonic duration even when the
            // provider uses a different clock. Cancellation has its own fixed instant.
            attempt(() -> span.end(endTime == null ? startTime.plusNanos(elapsed) : endTime));
        }
    }

    private static void attempt(Runnable telemetry) {
        try {
            telemetry.run();
        } catch (RuntimeException ignored) {
            // An unavailable exporter must not change the result or mask an exception.
        }
    }
}
