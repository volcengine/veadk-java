/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.volcengine.veadk.Version;
import com.volcengine.veadk.knowledgebase.backends.BaseKnowledgebaseBackend;
import com.volcengine.veadk.knowledgebase.backends.opensearch.OpensearchKnowledgebaseBackend;
import com.volcengine.veadk.knowledgebase.backends.viking.VikingKnowledgebaseBackend;
import com.volcengine.veadk.trace.OpenTelemetry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Internal observation shared by the retrieval facade and Viking transport. */
public final class KnowledgeTelemetry implements AutoCloseable {
    private static final String SCOPE = "veadk.knowledgebase";
    private static final String CLIENT = "knowledge_search_knowledge";
    private static final List<Double> RETRIEVAL_BUCKETS =
            List.of(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0);
    private static final List<Double> CLIENT_BUCKETS =
            List.of(
                    0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96,
                    81.92);
    private final long started = System.nanoTime();
    private final AtomicBoolean ended = new AtomicBoolean();
    private final Retrieval owner;
    private final Attributes labels;
    private final String query;
    private final int topK;
    private Span span = Span.getInvalid();
    private Scope scope = Scope.noop();
    private Context context;
    private DoubleHistogram histogram;
    private String error;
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
        var probe = client ? VikingKnowledgeProbe.current(parent) : null;
        var telemetry = GlobalOpenTelemetry.getOrNoop();
        if (probe == VikingKnowledgeProbe.SUPPORTS_LOCAL_SUPPRESSION
                && !OpenTelemetry.hasTraceAndMetricExporters(telemetry)) {
            probe = VikingKnowledgeProbe.ACTIVE;
        }
        // A nested request must be able to fall back even inside a suppressed outer call.
        if (client && Boolean.TRUE.equals(parent.get(VikingKnowledgeProbe.SUPPRESSED))) {
            context = parent.with(VikingKnowledgeProbe.SUPPRESSED, false);
        }
        if (probe != VikingKnowledgeProbe.ACTIVE) {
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
            if (probe == null || histogram != null) {
                try {
                    var tracer = telemetry.getTracer(SCOPE, Version.JAVA_VEADK_VERSION);
                    if (tracer.isEnabled()) {
                        Span child =
                                tracer.spanBuilder(client ? CLIENT : "retrieval")
                                        .setSpanKind(client ? SpanKind.CLIENT : SpanKind.INTERNAL)
                                        .setParent(context)
                                        .setAllAttributes(initial)
                                        .startSpan();
                        // Unsampled spans still carry a distinct valid context and own metrics.
                        if (child.getSpanContext().isValid()
                                && !child.getSpanContext()
                                        .equals(Span.fromContext(context).getSpanContext())) {
                            span = child;
                            context = context.with(span);
                        }
                    }
                } catch (RuntimeException ignored) {
                    // A trace failure leaves independent duration recording available.
                }
            }
            if (probe != null) {
                if (span == Span.getInvalid()) histogram = null;
                else context = context.with(VikingKnowledgeProbe.SUPPRESSED, true);
            }
        }
        try {
            scope = context.makeCurrent();
        } catch (RuntimeException ignored) {
            if (probe != null) histogram = null;
        }
        if (owner != null && !owner.start(this)) cancel();
    }

    void results(List<KnowledgebaseEntry> entries) {
        this.entries = entries;
    }

    public void failed(String type) {
        if (error == null) error = type;
    }

    public void response(JsonNode hits) {
        this.hits = hits;
    }

    public <T> List<T> outcome(List<T> result) {
        if (error != null && owner != null) {
            owner.mark(result, error);
        }
        return result;
    }

    /** Transfer a known failure only through the backend's conversion of that result. */
    public static <T> List<T> forward(List<?> source, List<T> converted) {
        var current = Context.current().get(Retrieval.KEY);
        if (current != null) {
            var error = current.failure(source);
            if (error != null) current.mark(converted, error);
        }
        return converted;
    }

    void cancel() {
        finish("CancellationException");
    }

    @Override
    public void close() {
        try {
            finish(error);
        } finally {
            if (owner != null) owner.end(this);
            attempt(scope::close);
        }
    }

    private void finish(String failure) {
        if (!ended.compareAndSet(false, true)) return;
        double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
        try {
            if (failure != null) {
                attempt(() -> span.setAttribute("error.type", failure));
                attempt(() -> span.setStatus(StatusCode.ERROR));
            } else {
                attempt(
                        () -> {
                            if (!span.isRecording()) return;
                            if (entries != null)
                                span.setAttribute(
                                        "veadk.retrieval.result_count", (long) entries.size());
                            if (!KnowledgePreview.enabled()) return;
                            if (entries != null) KnowledgePreview.retrieval(span, query, entries);
                            else if (hits != null) KnowledgePreview.viking(span, query, topK, hits);
                        });
            }
            if (histogram != null) {
                attempt(
                        () ->
                                histogram.record(
                                        seconds,
                                        failure == null
                                                ? labels
                                                : labels.toBuilder()
                                                        .put("error.type", failure)
                                                        .build(),
                                        context));
            }
        } finally {
            attempt(span::end);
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
