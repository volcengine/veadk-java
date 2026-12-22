/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase.backends.viking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Uninterruptibles;
import com.volcengine.model.response.RawResponse;
import com.volcengine.veadk.integration.vikingknowledgebase.VikingKnowledgebaseWrapper;
import com.volcengine.veadk.knowledgebase.KnowledgeBase;
import com.volcengine.veadk.knowledgebase.KnowledgeTelemetry;
import com.volcengine.veadk.knowledgebase.KnowledgebaseEntry;
import com.volcengine.veadk.knowledgebase.ToolSnapshotFixture;
import com.volcengine.veadk.knowledgebase.backends.BaseKnowledgebaseBackend;
import com.volcengine.veadk.knowledgebase.backends.opensearch.OpensearchResultsFixture;
import com.volcengine.veadk.trace.exporter.AttributeRewritingSpanExporter;
import com.volcengine.veadk.utils.JSONUtil;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.Clock;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.ExemplarFilter;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.CollectionRegistration;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.http.NameValuePair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junitpioneer.jupiter.ClearEnvironmentVariable;
import org.junitpioneer.jupiter.SetEnvironmentVariable;
import org.mockito.Mockito;

@ClearEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS")
class KnowledgeTelemetryTest {
    private static final String CLIENT = "knowledge_search_knowledge";
    private static final String RETRIEVAL_DURATION = "gen_ai.retrieval.duration";
    private static final String CLIENT_DURATION = "knowledge.client.operation.duration";
    private static final String HIT =
            """
            {"code":0,"data":{"result_list":[{
            "content":"found","point_id":"match","chunk_id":3,"score":0,"rerank_score":0.9,
            "doc_info":{"doc_id":"doc","doc_meta":"[{\\"field_name\\":\\"user\\",\\"field_value\\":\\"private\\"}]"}}]}}
            """;
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();
    private final Reader reader = new Reader();
    private OpenTelemetrySdk sdk;
    private Runnable onExport = () -> {};

    @BeforeEach
    void setup() {
        install(Sampler.alwaysOn(), true);
    }

    private void install(Sampler sampler, boolean metrics) {
        cleanup();
        var exporter = exporter();
        var traces =
                SdkTracerProvider.builder()
                        .setSampler(sampler)
                        .addSpanProcessor(
                                SimpleSpanProcessor.create(
                                        new AttributeRewritingSpanExporter(exporter)))
                        .build();
        var meters = SdkMeterProvider.builder();
        if (metrics) meters.registerMetricReader(reader);
        sdk =
                OpenTelemetrySdk.builder()
                        .setTracerProvider(traces)
                        .setMeterProvider(meters.build())
                        .buildAndRegisterGlobal();
    }

    private SpanExporter exporter() {
        return new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> data) {
                spans.addAll(data);
                onExport.run();
                return CompletableResultCode.ofSuccess();
            }

            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
    }

    @AfterEach
    void cleanup() {
        if (sdk != null) {
            sdk.close();
            sdk = null;
        }
        GlobalOpenTelemetry.resetForTest();
    }

    private VikingKnowledgebaseWrapper wrapper(Supplier<RawResponse> send) {
        return new VikingKnowledgebaseWrapper("sample", "sample") {
            @Override
            public RawResponse json(String action, List<NameValuePair> params, String body) {
                assertThat(action).isEqualTo("SearchKnowledge");
                return send.get();
            }
        };
    }

    private KnowledgeBase viking(Supplier<RawResponse> send) {
        return KnowledgeBase.builder()
                .backendInstance(
                        new VikingKnowledgebaseBackend("fixture", wrapper(send), true, 3, false))
                .topK(4)
                .build();
    }

    private static RawResponse ok(String body) {
        return new RawResponse(body.getBytes(StandardCharsets.UTF_8), 0, null, null, 200);
    }

    private MetricData metric(String name) {
        return reader.registration.collectAllMetrics().stream()
                .filter(m -> m.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private void duration(String name, long count, String error) {
        MetricData metric = metric(name);
        assertThat(metric.getUnit()).isEqualTo("s");
        var points = metric.getHistogramData().getPoints();
        assertThat(points).hasSize(1);
        var point = points.iterator().next();
        assertThat(point.getCount()).isEqualTo(count);
        assertThat(point.getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo(error);
        assertThat(point.getAttributes().toString())
                .doesNotContain("question", "found", "match", "private");
    }

    @Test
    void bothLayersCaptureBoundedContentByDefault() throws Exception {
        var parent = sdk.getTracer("test").spanBuilder("tool").startSpan();
        try (var ignored = parent.makeCurrent()) {
            var hit = viking(() -> ok(HIT)).search("question").get(0);
            assertThat(hit.getMetadata())
                    .containsEntry("id", "match")
                    .containsEntry("score", "0")
                    .containsEntry("user", "private");
            assertThat(Span.current()).isSameAs(parent);
        } finally {
            parent.end();
        }
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly(CLIENT, "retrieval", "tool");
        var client = spans.get(0);
        var retrieval = spans.get(1);
        assertThat(client.getParentSpanId()).isEqualTo(retrieval.getSpanId());
        assertThat(retrieval.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
        assertThat(retrieval.getKind()).isEqualTo(SpanKind.INTERNAL);
        assertThat(client.getKind()).isEqualTo(SpanKind.CLIENT);
        assertThat(retrieval.getAttributes().get(AttributeKey.stringKey("gen_ai.provider.name")))
                .isEqualTo("volcengine");
        assertThat(retrieval.getAttributes().get(AttributeKey.longKey("gen_ai.retrieval.top_k")))
                .isEqualTo(4L);
        assertThat(
                        retrieval
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(1L);
        assertThat(
                        retrieval
                                .getAttributes()
                                .get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                .isEqualTo("question");
        var documents =
                JSONUtil.parseJson(
                        retrieval
                                .getAttributes()
                                .get(AttributeKey.stringKey("gen_ai.retrieval.documents")));
        assertThat(documents.get(0).get("score").isNumber()).isTrue();
        assertThat(documents.get(0).get("content").asText()).isEqualTo("found");
        assertThat(documents.get(0).get("id").asText()).isEqualTo("match");
        assertThat(client.getAttributes().get(AttributeKey.stringKey("gen_ai.system")))
                .isEqualTo("viking_knowledge");
        assertThat(
                        client.getAttributes()
                                .get(AttributeKey.stringKey("veadk.knowledge.viking.response")))
                .contains("point_id", "doc_id", "chunk_id", "score", "rerank_score")
                .doesNotContain("private", "found");
        assertThat(
                        client.getAttributes()
                                .get(AttributeKey.stringKey("veadk.knowledge.viking.request")))
                .contains("question", "limit");
        duration(CLIENT_DURATION, 1, null);
        duration(RETRIEVAL_DURATION, 1, null);
        assertThat(
                        metric(CLIENT_DURATION)
                                .getHistogramData()
                                .getPoints()
                                .iterator()
                                .next()
                                .getAttributes()
                                .size())
                .isEqualTo(5);
        assertThat(
                        metric(RETRIEVAL_DURATION)
                                .getHistogramData()
                                .getPoints()
                                .iterator()
                                .next()
                                .getAttributes()
                                .size())
                .isEqualTo(2);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void coldSubscriptionsUsePropagatedParentAndCountEachExecution() {
        var calls = new AtomicInteger();
        var knowledge =
                viking(
                        () -> {
                            calls.incrementAndGet();
                            assertThat(Baggage.current().getEntryValue("tenant"))
                                    .isEqualTo("subscriber");
                            return ok(HIT);
                        });
        var parent = sdk.getTracer("test").spanBuilder("tool").startSpan();
        var executor = Executors.newSingleThreadExecutor();
        var single =
                knowledge
                        .searchAsync("question")
                        .subscribeOn(Schedulers.from(Context.taskWrapping(executor)));
        var subscriber =
                Context.root()
                        .with(parent)
                        .with(Baggage.builder().put("tenant", "subscriber").build());
        try (var ignored = subscriber.makeCurrent()) {
            assertThat(calls).hasValue(0);
            assertThat(spans).isEmpty();
            single.blockingGet();
            single.blockingGet();
        } finally {
            executor.shutdownNow();
        }
        assertThat(calls).hasValue(2);
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly(CLIENT, "retrieval", CLIENT, "retrieval");
        for (int i = 0; i < 4; i += 2) {
            assertThat(spans.get(i).getParentSpanId()).isEqualTo(spans.get(i + 1).getSpanId());
            assertThat(spans.get(i + 1).getParentSpanId())
                    .isEqualTo(parent.getSpanContext().getSpanId());
        }
        assertThat(spans)
                .allSatisfy(
                        span ->
                                assertThat(span.getAttributes().toString())
                                        .doesNotContain("question", "found", "match", "private"));
        duration(CLIENT_DURATION, 2, null);
        duration(RETRIEVAL_DURATION, 2, null);
        parent.end();
    }

    @Test
    void distinguishesFailedSdkStatusFromZeroResults() throws Exception {
        var failed =
                viking(() -> new RawResponse(null, 10005, new IOException("private"), null, 503));
        assertThat(failed.search("question")).isEmpty();
        assertThat(spans)
                .hasSize(2)
                .allSatisfy(
                        s -> {
                            assertThat(s.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                            assertThat(s.getAttributes().get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("503");
                            assertThat(
                                            s.getAttributes()
                                                    .get(
                                                            AttributeKey.longKey(
                                                                    "veadk.retrieval.result_count")))
                                    .isNull();
                        });
        duration(RETRIEVAL_DURATION, 1, "503");
        duration(CLIENT_DURATION, 1, "503");
    }

    @Test
    void unsampledZeroHitsStillRecordDurations() throws Exception {
        install(Sampler.alwaysOff(), true);
        assertThat(viking(() -> ok("{}")).search("question")).isEmpty();
        assertThat(spans).isEmpty();
        duration(CLIENT_DURATION, 1, null);
        duration(RETRIEVAL_DURATION, 1, null);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void adkCanDisableBothPreviewsWithoutChangingResults() throws Exception {
        assertThat(viking(() -> ok(HIT)).search("question").get(0).getMetadata())
                .containsEntry("id", "match");
        assertThat(spans)
                .hasSize(2)
                .allSatisfy(
                        s ->
                                assertThat(s.getAttributes().toString())
                                        .doesNotContain(
                                                "question",
                                                "match",
                                                "found",
                                                "private",
                                                "gen_ai.retrieval.query.text",
                                                "gen_ai.retrieval.documents",
                                                "veadk.knowledge.viking.request",
                                                "veadk.knowledge.viking.response"));
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "true")
    void boundedPreviewsAndUserMetadataAreIndependent() throws Exception {
        String text = "😀".repeat(1025);
        String metadata =
                JSONUtil.toJson(
                        List.of(
                                Map.of("field_name", "id", "field_value", "custom"),
                                Map.of("field_name", "score", "field_value", "invalid")));
        var hit =
                Map.of(
                        "point_id",
                        "point",
                        "score",
                        0.5,
                        "doc_info",
                        Map.of("doc_meta", metadata, "doc_id", "x".repeat(257)),
                        "content",
                        text);
        String body =
                JSONUtil.toJson(
                        Map.of("data", Map.of("result_list", Collections.nCopies(21, hit))));
        var results = viking(() -> ok(body)).search(text);
        assertThat(results).hasSize(21);
        assertThat(results.get(0).getContent()).isEqualTo(text);
        assertThat(results.get(0).getMetadata())
                .containsEntry("id", "custom")
                .containsEntry("score", "invalid");
        var retrieval = spans.get(1).getAttributes();
        assertThat(retrieval.get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(21L);
        assertThat(retrieval.get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                .isEqualTo("😀".repeat(1024));
        var docs =
                JSONUtil.parseJson(
                        retrieval.get(AttributeKey.stringKey("gen_ai.retrieval.documents")));
        assertThat(docs.size()).isEqualTo(20);
        assertThat(docs.get(0).path("content").asText()).isEqualTo("😀".repeat(1024));
        assertThat(docs.get(1).has("content")).isFalse();
        assertThat(docs.get(0).path("id").asText()).isEqualTo("custom");
        assertThat(docs.get(0).has("score")).isFalse();
        var summaries =
                JSONUtil.parseJson(
                                spans.get(0)
                                        .getAttributes()
                                        .get(
                                                AttributeKey.stringKey(
                                                        "veadk.knowledge.viking.response")))
                        .path("result_list");
        assertThat(summaries.size()).isEqualTo(20);
        assertThat(summaries.get(0).has("doc_id")).isFalse();
        assertThat(summaries.get(0).path("score").asDouble()).isEqualTo(0.5);
    }

    @Test
    void invalidSupplementaryFieldsDoNotCorruptHits() throws Exception {
        var results =
                viking(
                                () ->
                                        ok(
                                                "{\"data\":{\"result_list\":[{\"content\":\"ok\",\"point_id\":\"bad\\ud800\",\"score\":1e999}]}}"))
                        .search("question");
        assertThat(results.get(0).getMetadata()).isEmpty();
        assertThat(JSONUtil.toJson(results)).contains("ok").doesNotContain("bad");
        assertThat(
                        spans.get(0)
                                .getAttributes()
                                .get(AttributeKey.stringKey("veadk.knowledge.viking.response")))
                .doesNotContain("point_id", "bad");
    }

    @Test
    void businessRejectionAndInvalidJsonRetainLegacyReturnBehavior() throws Exception {
        var rejected = viking(() -> ok("{\"code\":42,\"data\":{}}"));
        assertThat(rejected.search("question")).isEmpty();
        assertThat(viking(() -> ok("{")).search("question")).isEmpty();
        assertThat(spans)
                .hasSize(4)
                .allSatisfy(
                        s -> {
                            assertThat(s.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                            assertThat(s.getAttributes().toString())
                                    .doesNotContain("question", "veadk.retrieval.result_count");
                        });
        assertThat(spans)
                .extracting(s -> s.getAttributes().get(AttributeKey.stringKey("error.type")))
                .containsExactly(
                        "VikingBusinessError",
                        "VikingBusinessError",
                        "JsonEOFException",
                        "JsonEOFException");
        for (var name : List.of(CLIENT_DURATION, RETRIEVAL_DURATION)) {
            assertThat(metric(name).getHistogramData().getPoints())
                    .hasSize(2)
                    .allSatisfy(point -> assertThat(point.getCount()).isEqualTo(1));
        }
    }

    @Test
    void invalidResponseShapesPreserveResultsButOmitBothPreviews() throws Exception {
        var bodies =
                List.of("", "null", "[]", "{\"data\":\"bad\"}", "{\"data\":{\"result_list\":{}}}");
        for (String body : bodies) {
            assertThat(viking(() -> ok(body)).search("question")).isEmpty();
        }
        assertThat(viking(() -> ok("{\"data\":{\"result_list\":[null]}}")).search("question"))
                .hasSize(1);
        int cases = bodies.size() + 1;
        assertThat(spans)
                .hasSize(2 * cases)
                .allSatisfy(
                        span -> {
                            assertThat(span.getStatus().getStatusCode())
                                    .isEqualTo(StatusCode.ERROR);
                            assertThat(
                                            span.getAttributes()
                                                    .get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("VikingInvalidResponse");
                            assertThat(span.getAttributes().toString())
                                    .doesNotContain(
                                            "question",
                                            "veadk.retrieval.result_count",
                                            "gen_ai.retrieval.documents",
                                            "veadk.knowledge.viking.response");
                        });
        duration(CLIENT_DURATION, cases, "VikingInvalidResponse");
        duration(RETRIEVAL_DURATION, cases, "VikingInvalidResponse");
    }

    @Test
    void missingNullOrEmptyResultListStillMeansZeroHits() throws Exception {
        var bodies =
                List.of(
                        "{}",
                        "{\"data\":{\"result_list\":null}}",
                        "{\"data\":{\"result_list\":[]}}");
        for (String body : bodies) {
            assertThat(viking(() -> ok(body)).search("question")).isEmpty();
        }
        assertThat(spans)
                .hasSize(2 * bodies.size())
                .allSatisfy(
                        span ->
                                assertThat(span.getStatus().getStatusCode())
                                        .isEqualTo(StatusCode.UNSET));
        duration(CLIENT_DURATION, bodies.size(), null);
        duration(RETRIEVAL_DURATION, bodies.size(), null);
    }

    @Test
    void nullResultFailsOnlyTheAsyncContract() throws Exception {
        var kb =
                KnowledgeBase.builder()
                        .backendInstance(
                                new BaseKnowledgebaseBackend() {
                                    public void precheckIndexNaming() {}

                                    public List<KnowledgebaseEntry> search(String query, int topK) {
                                        return null;
                                    }
                                })
                        .build();
        kb.searchAsync("question")
                .test()
                .assertError(
                        error ->
                                error instanceof NullPointerException
                                        && "The callable returned a null value"
                                                .equals(error.getMessage()));
        assertThat(spans).hasSize(1);
        var span = spans.get(0);
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("NullPointerException");
        assertThat(span.getAttributes().toString()).doesNotContain("question");
        duration(RETRIEVAL_DURATION, 1, "NullPointerException");
        assertThat(kb.search("question")).isNull();
        assertUnknown(spans.get(1));
        var points = metric(RETRIEVAL_DURATION).getHistogramData().getPoints();
        assertThat(points)
                .hasSize(2)
                .allSatisfy(
                        point -> {
                            assertThat(point.getCount()).isOne();
                            var attrs = point.getAttributes();
                            var error = attrs.get(AttributeKey.stringKey("error.type"));
                            var outcome =
                                    attrs.get(AttributeKey.stringKey("veadk.retrieval.outcome"));
                            if (error == null) assertThat(outcome).isEqualTo("unknown");
                            else {
                                assertThat(error).isEqualTo("NullPointerException");
                                assertThat(outcome).isNull();
                            }
                        });
    }

    @Test
    void rejectedHitsStayAvailableToCallerButAreNotExported() throws Exception {
        var kb = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        assertThat(kb.search("question").get(0).getContent()).isEqualTo("found");
        assertThat(spans)
                .hasSize(2)
                .allSatisfy(
                        span -> {
                            assertThat(span.getStatus().getStatusCode())
                                    .isEqualTo(StatusCode.ERROR);
                            assertThat(span.getAttributes().toString())
                                    .doesNotContain(
                                            "question",
                                            "found",
                                            "match",
                                            "veadk.retrieval.result_count");
                        });
        duration(CLIENT_DURATION, 1, "VikingBusinessError");
        duration(RETRIEVAL_DURATION, 1, "VikingBusinessError");
    }

    @Test
    void mutableEmptyFailureCanBeFilledByFallback() throws Exception {
        var failed = wrapper(() -> ok("{\"code\":42,\"data\":{}}"));
        var kb =
                KnowledgeBase.builder()
                        .backendInstance(
                                new BaseKnowledgebaseBackend() {
                                    public void precheckIndexNaming() {}

                                    public List<KnowledgebaseEntry> search(String query, int topK) {
                                        var source =
                                                failed.searchKnowledge(
                                                        "fixture", query, topK, null, false, 0);
                                        List<KnowledgebaseEntry> entries =
                                                KnowledgeTelemetry.forward(
                                                        source, new java.util.ArrayList<>());
                                        entries.add(new KnowledgebaseEntry("cached", Map.of()));
                                        return entries;
                                    }
                                })
                        .build();
        assertThat(kb.search("question").get(0).getContent()).isEqualTo("cached");
        duration(CLIENT_DURATION, 1, "VikingBusinessError");
        duration(RETRIEVAL_DURATION, 1, null);
    }

    @Test
    void retriesUseIndependentObservationsAndPreserveExceptionIdentity() {
        var timeout = new IllegalStateException("private");
        var attempt = new AtomicInteger();
        var single =
                viking(
                                () -> {
                                    if (attempt.incrementAndGet() < 3) throw timeout;
                                    return ok("{}");
                                })
                        .searchKnowledgebase("question");
        single.test().assertError(e -> e == timeout);
        assertThat(single.retry(1).blockingGet().getKnowledgebaseEntries()).isEmpty();
        assertThat(attempt).hasValue(3);
        assertThat(spans).hasSize(6);
        assertThat(
                        spans.get(5)
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(0L);
        assertThat(spans.get(5).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        for (var name : List.of(CLIENT_DURATION, RETRIEVAL_DURATION)) {
            assertThat(metric(name).getHistogramData().getPoints())
                    .extracting(p -> p.getCount())
                    .containsExactlyInAnyOrder(1L, 2L);
        }
    }

    @Test
    void forwardingFailedEntriesPreservesStatusWhileFallbackRemainsSuccess() throws Exception {
        var failed = viking(() -> new RawResponse(null, 10005, null, null, 503));
        var wrapper =
                KnowledgeBase.builder()
                        .backendInstance(
                                new BaseKnowledgebaseBackend() {
                                    public void precheckIndexNaming() {}

                                    public List<KnowledgebaseEntry> search(String query, int topK)
                                            throws IOException {
                                        if (query.equals("async")) {
                                            return failed.searchAsync(query)
                                                    .subscribeOn(Schedulers.io())
                                                    .blockingGet();
                                        }
                                        var entries = failed.search(query);
                                        return query.equals("forward") ? entries : List.of();
                                    }
                                })
                        .build();
        assertThat(wrapper.search("forward")).isEmpty();
        assertThat(spans.get(2).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("503");
        assertThat(wrapper.search("fallback")).isEmpty();
        assertThat(
                        spans.get(5)
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(0L);
        assertThat(
                        spans.get(5)
                                .getAttributes()
                                .get(AttributeKey.stringKey("veadk.knowledge.backend")))
                .isEqualTo("custom");
        assertThat(wrapper.search("async")).isEmpty();
        assertThat(spans.get(8).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("503");
    }

    @Test
    void concurrentSubscriptionsAreIsolated() {
        var request = viking(() -> ok(HIT)).searchAsync("question");
        io.reactivex.rxjava3.core.Flowable.range(1, 10)
                .flatMapSingle(i -> request.subscribeOn(Schedulers.io()))
                .blockingLast();
        assertThat(spans).hasSize(20);
        assertThat(spans.stream().map(SpanData::getTraceId).distinct().count()).isEqualTo(10);
        duration(CLIENT_DURATION, 10, null);
        duration(RETRIEVAL_DURATION, 10, null);
    }

    @Test
    void completedRetrievalDoesNotCancelLaterSearchUsingCapturedContext() throws Exception {
        var attempts = new AtomicInteger();
        var viking =
                new VikingKnowledgebaseBackend(
                        "fixture",
                        wrapper(
                                () ->
                                        attempts.incrementAndGet() == 1
                                                ? ok(HIT)
                                                : new RawResponse(null, 10005, null, null, 503)),
                        true,
                        3,
                        false);
        class DeferredBackend implements BaseKnowledgebaseBackend {
            Callable<List<KnowledgebaseEntry>> request;

            public void precheckIndexNaming() {}

            public List<KnowledgebaseEntry> search(String query, int topK) {
                request = Context.current().wrap(() -> viking.search(query, topK));
                return List.of();
            }
        }
        var backend = new DeferredBackend();
        var kb = KnowledgeBase.builder().backendInstance(backend).build();
        var caller = Span.current();
        assertThat(kb.search("question")).isEmpty();
        assertThat(spans).extracting(SpanData::getName).containsExactly("retrieval");
        assertThat(backend.request.call()).hasSize(1);
        assertThat(backend.request.call()).isEmpty();
        assertThat(Span.current()).isSameAs(caller);
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly("retrieval", CLIENT, CLIENT);
        assertThat(spans.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(spans.get(2).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("503");
        duration(RETRIEVAL_DURATION, 1, null);
        var points = metric(CLIENT_DURATION).getHistogramData().getPoints();
        assertThat(points).extracting(p -> p.getCount()).containsExactly(1L, 1L);
        assertThat(points)
                .extracting(p -> p.getAttributes().get(AttributeKey.stringKey("error.type")))
                .containsExactlyInAnyOrder(null, "503");
    }

    @Test
    void cancellationClosesBothLayersBeforeALateResponse() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var exported = new CountDownLatch(2);
            onExport = exported::countDown;
            var pending =
                    viking(
                                    () -> {
                                        entered.countDown();
                                        com.google.common.util.concurrent.Uninterruptibles
                                                .awaitUninterruptibly(release);
                                        return ok(HIT);
                                    })
                            .searchAsync("question")
                            .subscribeOn(Schedulers.from(executor))
                            .test();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            pending.dispose();
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(spans).hasSize(2);
            duration(CLIENT_DURATION, 1, "CancellationException");
            duration(RETRIEVAL_DURATION, 1, "CancellationException");
            release.countDown();
            assertThat(
                            executor.submit(() -> Span.current().getSpanContext().isValid())
                                    .get(5, TimeUnit.SECONDS))
                    .isFalse();
            assertThat(spans).hasSize(2);
            pending.assertNoValues();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @FunctionalInterface
    private interface Delegate extends BaseKnowledgebaseBackend {
        @Override
        default void precheckIndexNaming() {}
    }

    private static KnowledgeBase custom(Delegate delegate) {
        return KnowledgeBase.builder().backendInstance(delegate).build();
    }

    @Test
    void rejectedToolEntriesRemainRejectedUnlessReplaced() throws Exception {
        var inner = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var outer =
                custom(
                        (query, topK) -> {
                            var hits =
                                    inner.searchKnowledgebase(query)
                                            .blockingGet()
                                            .getKnowledgebaseEntries();
                            return query.equals("forward")
                                    ? hits
                                    : List.of(new KnowledgebaseEntry("cached", Map.of()));
                        });

        assertThat(outer.search("forward").get(0).getContent()).isEqualTo("found");
        assertThat(spans)
                .hasSize(3)
                .allSatisfy(
                        span -> {
                            assertThat(
                                            span.getAttributes()
                                                    .get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("VikingBusinessError");
                            assertThat(span.getAttributes().toString())
                                    .doesNotContain(
                                            "found",
                                            "forward",
                                            "gen_ai.retrieval.documents",
                                            "veadk.retrieval.result_count");
                        });
        assertThat(outer.search("cache").get(0).getContent()).isEqualTo("cached");
        var fallback = spans.get(5);
        assertThat(fallback.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(
                        fallback.getAttributes()
                                .get(AttributeKey.stringKey("gen_ai.retrieval.documents")))
                .contains("cached")
                .doesNotContain("found");
    }

    @Test
    void filteringRejectedEntriesOutOfMixedResultsRestoresSuccess() throws Exception {
        var inner = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var mixed =
                custom(
                        (query, topK) -> {
                            var hits = new java.util.ArrayList<>(inner.search(query));
                            hits.add(new KnowledgebaseEntry("cached", Map.of()));
                            return hits;
                        });
        var outer = custom((query, topK) -> mixed.search(query).subList(1, 2));
        assertThat(outer.search("query").get(0).getContent()).isEqualTo("cached");
        assertThat(spans).hasSize(4);
        assertThat(spans.get(2).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(spans.get(2).getAttributes().toString())
                .doesNotContain("gen_ai.retrieval.documents");
        assertThat(spans.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(
                        spans.get(3)
                                .getAttributes()
                                .get(AttributeKey.stringKey("gen_ai.retrieval.documents")))
                .contains("cached")
                .doesNotContain("found");
    }

    @Test
    void lazyFallbackFailureDuringObservationDoesNotBreakTheCaller() throws Exception {
        var inner = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var lazy =
                new java.util.AbstractList<KnowledgebaseEntry>() {
                    public KnowledgebaseEntry get(int index) {
                        if (index == 10) throw new IllegalStateException("not loaded");
                        return new KnowledgebaseEntry("cached", Map.of());
                    }

                    public int size() {
                        return 50;
                    }
                };
        var outer =
                custom(
                        (query, topK) -> {
                            inner.search(query);
                            return lazy;
                        });
        var hits = outer.search("query");
        assertThat(hits).isSameAs(lazy);
        assertThat(hits.get(0).getContent()).isEqualTo("cached");
        assertThat(spans.get(2).getAttributes().toString())
                .doesNotContain("gen_ai.retrieval.documents");
    }

    @Test
    void bareVikingWorkerPreservesRejectionWithoutAnEnclosingContext() throws Exception {
        var bare =
                new VikingKnowledgebaseBackend(
                        "fixture",
                        wrapper(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))),
                        true,
                        3,
                        false);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var outer =
                    custom(
                            (query, topK) -> {
                                var hits =
                                        CompletableFuture.supplyAsync(
                                                        () -> {
                                                            try {
                                                                return bare.search(query, topK);
                                                            } catch (IOException ex) {
                                                                throw new UncheckedIOException(ex);
                                                            }
                                                        },
                                                        executor)
                                                .join();
                                return query.equals("cache")
                                        ? List.of(new KnowledgebaseEntry("cached", Map.of()))
                                        : hits;
                            });
            var hit = outer.search("question").get(0);
            assertThat(hit.getContent()).isEqualTo("found");
            assertThat(hit.getMetadata())
                    .containsExactlyInAnyOrderEntriesOf(
                            Map.of("user", "private", "id", "match", "score", "0"));
            assertThat(JSONUtil.toJson(hit))
                    .doesNotContain("retrievalError", "VikingBusinessError");
            assertThat(spans).extracting(SpanData::getName).containsExactly(CLIENT, "retrieval");
            assertThat(spans)
                    .allSatisfy(
                            span -> {
                                assertThat(span.getStatus().getStatusCode())
                                        .isEqualTo(StatusCode.ERROR);
                                assertThat(
                                                span.getAttributes()
                                                        .get(AttributeKey.stringKey("error.type")))
                                        .isEqualTo("VikingBusinessError");
                                assertThat(span.getAttributes().toString())
                                        .doesNotContain(
                                                "question",
                                                "found",
                                                "match",
                                                "gen_ai.retrieval.documents",
                                                "gen_ai.retrieval.query.text",
                                                "veadk.retrieval.result_count",
                                                "veadk.knowledge.viking.request",
                                                "veadk.knowledge.viking.response");
                            });
            duration(CLIENT_DURATION, 1, "VikingBusinessError");
            duration(RETRIEVAL_DURATION, 1, "VikingBusinessError");

            assertThat(outer.search("cache").get(0).getContent()).isEqualTo("cached");
            assertThat(spans.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            assertThat(spans.get(3).getAttributes().toString())
                    .contains("cached")
                    .doesNotContain("found");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void collectionViewAloneLeavesSampledExemplarsAndSpans() throws Exception {
        String key = "gen_ai.knowledge.collection";
        var collection = AttributeKey.stringKey(key);
        for (boolean disableExemplars : List.of(false, true)) {
            cleanup();
            spans.clear();
            var meters =
                    SdkMeterProvider.builder()
                            .registerMetricReader(reader)
                            .registerView(
                                    InstrumentSelector.builder().setName(CLIENT_DURATION).build(),
                                    View.builder()
                                            .setAttributeFilter(name -> !key.equals(name))
                                            .build());
            if (disableExemplars) meters.setExemplarFilter(ExemplarFilter.alwaysOff());
            sdk =
                    OpenTelemetrySdk.builder()
                            .setMeterProvider(meters.build())
                            .setTracerProvider(
                                    SdkTracerProvider.builder()
                                            .setSampler(Sampler.alwaysOn())
                                            .addSpanProcessor(
                                                    SimpleSpanProcessor.create(exporter()))
                                            .build())
                            .buildAndRegisterGlobal();
            viking(() -> ok(HIT)).search("query");
            var client = spans.get(0);
            assertThat(client.getName()).isEqualTo(CLIENT);
            assertThat(client.getAttributes().get(collection)).isEqualTo("fixture");
            var points = metric(CLIENT_DURATION).getHistogramData().getPoints();
            assertThat(points).hasSize(1);
            var point = points.iterator().next();
            assertThat(point.getAttributes().get(collection)).isNull();
            if (disableExemplars) {
                assertThat(point.getExemplars()).isEmpty();
            } else {
                assertThat(point.getExemplars())
                        .singleElement()
                        .satisfies(
                                exemplar -> {
                                    assertThat(exemplar.getFilteredAttributes().get(collection))
                                            .isEqualTo("fixture");
                                    assertThat(exemplar.getSpanContext().getSpanId())
                                            .isEqualTo(client.getSpanId());
                                });
            }
        }
    }

    @Test
    void firstFailedEmptyToolListStillFailsAfterSuccess() throws Exception {
        assertFirstEmptyToolResult(true);
    }

    @Test
    void firstSuccessfulEmptyToolListStillSucceedsAfterFailure() throws Exception {
        assertFirstEmptyToolResult(false);
    }

    private void assertFirstEmptyToolResult(boolean failureFirst) throws Exception {
        var failed = viking(() -> new RawResponse(null, 10005, null, null, 503));
        var success = viking(() -> ok("{}"));
        var outer =
                custom(
                        (query, k) -> {
                            var first =
                                    (failureFirst ? failed : success)
                                            .searchKnowledgebase("one")
                                            .blockingGet()
                                            .getKnowledgebaseEntries();
                            var second =
                                    (failureFirst ? success : failed)
                                            .searchKnowledgebase("two")
                                            .blockingGet()
                                            .getKnowledgebaseEntries();
                            assertThat(second).isEmpty();
                            assertThat(JSONUtil.toJson(first)).isEqualTo("[]");
                            return first;
                        });
        assertThat(outer.search("outer")).isEmpty();
        assertThat(spans).hasSize(5);
        var result = spans.get(4);
        assertThat(result.getStatus().getStatusCode())
                .isEqualTo(failureFirst ? StatusCode.ERROR : StatusCode.UNSET);
        assertThat(result.getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo(failureFirst ? "503" : null);
        assertThat(result.getAttributes().get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(failureFirst ? null : 0L);
        assertThat(
                        result.getAttributes()
                                .get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                .isEqualTo(failureFirst ? null : "outer");
    }

    @Test
    void emptyToolFailuresKeepTheirOwnStatusAcrossWorkers() throws Exception {
        var unavailable = viking(() -> new RawResponse(null, 10005, null, null, 503));
        var rejected = viking(() -> ok("{\"code\":42}"));
        var first =
                unavailable
                        .searchKnowledgebase("one")
                        .subscribeOn(Schedulers.io())
                        .blockingGet()
                        .getKnowledgebaseEntries();
        var second = rejected.searchKnowledgebase("two").blockingGet().getKnowledgebaseEntries();
        assertThat(first).isNotSameAs(second).isEmpty();
        assertThat(second).isEmpty();
        var outer = custom((q, k) -> first);
        assertThat(outer.search("outer")).isEmpty();
        assertThat(spans.get(4).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("503");
    }

    private static List<KnowledgebaseEntry> successfulBatch() {
        var hits =
                java.util.stream.IntStream.range(0, 21)
                        .mapToObj(i -> new KnowledgebaseEntry("cache-" + i, Map.of()))
                        .toList();
        return KnowledgeTelemetry.independent(hits, hits.size());
    }

    @Test
    void completeReorderTracksTheDestinationUntilItsNextEdit() throws Exception {
        var source = successfulBatch();
        var target = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        target.addAll(source);
        Collections.reverse(target);
        var snapshot = KnowledgeTelemetry.forward(source, List.copyOf(target));
        var outer = custom((q, k) -> q.equals("snapshot") ? snapshot : target);
        assertThat(outer.search("snapshot")).isSameAs(snapshot);
        assertKnown(spans.get(0), 21);
        assertThat(KnowledgeTelemetry.forward(source, target)).isSameAs(target);
        assertThat(outer.search("mutable")).containsExactlyElementsOf(snapshot);
        assertKnown(spans.get(1), 21);
        assertThat(spans.get(1).getAttributes().toString()).contains("cache-20");
        var rejected = rejectedHit();
        var previous = target.set(20, rejected);
        assertThat(outer.search("edited").get(20)).isSameAs(rejected);
        assertUnknown(spans.get(4));
        KnowledgeTelemetry.forward(List.of(rejected), target);
        assertThat(outer.search("confirmed").get(20)).isSameAs(rejected);
        assertRejected(spans.get(5));
        target.set(20, previous);
        assertThat(outer.search("restored")).containsExactlyElementsOf(snapshot);
        assertUnknown(spans.get(6));
        KnowledgeTelemetry.forward(source, target);
        assertThat(outer.search("recertified")).isSameAs(target);
        assertKnown(spans.get(7), 21);
        assertCustomDurations(2, 1, 3);
    }

    @Test
    void completeReorderRequiresTheSameHitsIncludingMultiplicity() throws Exception {
        var source = successfulBatch();
        var duplicate = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        duplicate.addAll(source);
        duplicate.set(20, source.get(0));
        var copy = KnowledgeTelemetry.forward(source, List.copyOf(duplicate));
        assertThat(custom((q, k) -> copy).search("duplicate")).isSameAs(copy);
        assertUnknown(spans.get(0));
        KnowledgeTelemetry.forward(source, duplicate);
        assertThat(custom((q, k) -> duplicate).search("mutable")).isSameAs(duplicate);
        assertUnknown(spans.get(1));
    }

    @Test
    void editedVikingRejectionFollowsRetainedRawHits() throws Exception {
        checkEditedViking(false);
    }

    @Test
    void editedVikingRejectionReplacedThroughSubList() throws Exception {
        checkEditedViking(true);
    }

    private void checkEditedViking(boolean view) throws Exception {
        var raw =
                wrapper(() -> ok(HIT.replace("\"code\":0", "\"code\":42")))
                        .searchKnowledge("fixture", "failed", 1, null, false, 0);
        var cached =
                wrapper(() -> ok(HIT.replace("found", "accepted")))
                        .searchKnowledge("fixture", "cache", 1, null, false, 0)
                        .get(0);
        var outer =
                custom(
                        (q, k) -> {
                            var rebuilt =
                                    raw.stream()
                                            .map(
                                                    hit ->
                                                            KnowledgeTelemetry.forwardHit(
                                                                    hit,
                                                                    new KnowledgebaseEntry(
                                                                            hit.getContent(),
                                                                            hit.getMetadata())))
                                            .toList();
                            return KnowledgeTelemetry.forward(raw, rebuilt);
                        });
        assertThat(outer.search("original").get(0).getContent()).isEqualTo("found");
        assertRejected(spans.get(2));
        var rejected = (view ? raw.subList(0, 1) : raw).set(0, cached);
        assertThat(outer.search("replacement").get(0).getMetadata()).isSameAs(cached.getMetadata());
        assertKnown(spans.get(3), 1);
        assertThat(spans.get(3).getAttributes().toString())
                .contains("accepted")
                .doesNotContain("found");
        raw.add(rejected);
        assertThat(outer.search("retained")).hasSize(2);
        assertRejected(spans.get(4));
        assertCustomDurations(0, 2, 1);
        assertRejected(spans.get(0));
        assertThat(spans.get(0).getName()).isEqualTo(CLIENT);
        assertThat(spans.get(0).getAttributes().toString())
                .doesNotContain("veadk.knowledge.viking.response");
    }

    @Test
    void editedVikingDirectMutableListDropsObsoleteNegativeEvidence() throws Exception {
        var rejected = rejectedHit();
        var success = viking(() -> ok(HIT.replace("found", "accepted"))).search("cache").get(0);
        var batch = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        batch.add(rejected);
        KnowledgeTelemetry.forward(List.of(rejected), batch);
        var outer = custom((q, k) -> batch);
        assertThat(outer.search("before")).isSameAs(batch);
        assertRejected(spans.get(4));
        batch.set(0, success);
        assertThat(outer.search("after")).containsExactly(success);
        assertKnown(spans.get(5), 1);
        batch.add(rejected);
        assertThat(outer.search("again")).containsExactly(success, rejected);
        assertRejected(spans.get(6));
        batch.addAll(successfulBatch());
        batch.subList(0, 2).clear();
        assertThat(outer.search("after-range")).hasSize(21);
        assertUnknown(spans.get(7));
        assertCustomDurations(1, 2, 1);
    }

    @Test
    void batchEditsCannotCertifyUnregisteredTailAfterDroppingKnownPrefix() throws Exception {
        var batch = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        batch.addAll(successfulBatch().subList(0, 20));
        var lost = new KnowledgebaseEntry("found", Map.of());
        batch.add(lost);
        var parent = new PagedResults(lost);
        KnowledgeTelemetry.forward(parent, batch);
        batch.subList(0, 20).clear();
        var outer = custom((q, k) -> batch);
        assertThat(outer.search("tail")).containsExactly(lost);
        assertUnknown(spans.get(0));
        var verified =
                KnowledgeTelemetry.independent(List.of(new KnowledgebaseEntry("safe", Map.of())), 1)
                        .get(0);
        batch.set(0, verified);
        assertThat(outer.search("cache")).containsExactly(verified);
        assertKnown(spans.get(1), 1);
        assertThat(parent.reads).isZero();
    }

    @Test
    void completeReorderPreservesVerifiedConversionsAndRepeatedIdentities() throws Exception {
        String hits = String.join(",", Collections.nCopies(21, "{\"content\":\"accepted\"}"));
        var raw =
                wrapper(() -> ok("{\"code\":0,\"data\":{\"result_list\":[" + hits + "]}}"))
                        .searchKnowledge("fixture", "inner", 21, null, false, 0);
        var converted = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        for (var hit : raw)
            converted.add(
                    KnowledgeTelemetry.forwardHit(
                            hit, new KnowledgebaseEntry(hit.getContent(), hit.getMetadata())));
        Collections.reverse(converted);
        KnowledgeTelemetry.forward(raw, converted);
        assertThat(custom((q, k) -> converted).search("converted")).hasSize(21);
        assertKnown(spans.get(1), 21);
        var duplicate = converted.get(0);
        var repeated = KnowledgeTelemetry.independent(Collections.nCopies(21, duplicate), 21);
        var fresh = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        fresh.addAll(repeated);
        KnowledgeTelemetry.forward(repeated, fresh);
        assertThat(custom((q, k) -> fresh).search("repeated").get(20)).isSameAs(duplicate);
        assertKnown(spans.get(2), 21);
    }

    @Test
    void batchEditsInvalidatePositiveAndNegativeEvidence() throws Exception {
        var batch = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        var rejected = rejectedHit();
        batch.add(rejected);
        batch.addAll(successfulBatch());
        KnowledgeTelemetry.forward(List.of(rejected), batch);
        var outer = custom((q, k) -> batch);
        batch.subList(0, 1).clear();
        assertThat(outer.search("remainder")).hasSize(21);
        assertUnknown(spans.get(2));
        KnowledgeTelemetry.independent(batch, 21);
        assertThat(outer.search("certified")).isSameAs(batch);
        assertKnown(spans.get(3), 21);
        batch.subList(5, 5).clear();
        assertThat(outer.search("noop")).isSameAs(batch);
        assertKnown(spans.get(4), 21);
        batch.clear();
        assertThat(outer.search("empty")).isEmpty();
        assertKnown(spans.get(5), 0);
        batch.addAll(successfulBatch());
        assertThat(outer.search("refilled")).hasSize(21);
        assertUnknown(spans.get(6));
    }

    @Test
    void openSearchSameSizeEditCannotRevalidateThroughForward() throws Exception {
        checkMutableResult(true);
    }

    @Test
    void openSearchSameSizeEditCannotReuseSuccess() throws Exception {
        checkMutableResult(false);
    }

    private void checkMutableResult(boolean forward) throws Exception {
        var source = OpensearchResultsFixture.search(21);
        var rejected = rejectedHit();
        var outer =
                custom(
                        (q, k) -> {
                            if (q.equals("unchanged")) return source;
                            if (q.equals("known"))
                                return KnowledgeTelemetry.forward(
                                        List.of(rejected), List.copyOf(source));
                            if (q.equals("cache"))
                                return KnowledgeTelemetry.independent(
                                        Collections.nCopies(
                                                21, new KnowledgebaseEntry("verified", Map.of())),
                                        21);
                            return forward
                                    ? KnowledgeTelemetry.forward(source, List.copyOf(source))
                                    : source;
                        });
        assertThat(outer.search("unchanged")).isSameAs(source);
        assertKnown(spans.get(2), 21);
        assertThat(spans.get(2).getAttributes().toString()).contains("opensearch-hit");
        assertThat(source.set(20, rejected).getContent()).isEqualTo("opensearch-hit");
        var edited = outer.search("modified");
        assertThat(edited).hasSize(21);
        assertThat(edited.get(20)).isSameAs(rejected);
        if (!forward) assertThat(edited).isSameAs(source);
        assertUnknown(spans.get(3));
        assertThat(outer.search("known").get(20)).isSameAs(rejected);
        assertRejected(spans.get(4));
        assertThat(outer.search("cache")).hasSize(21);
        assertKnown(spans.get(5), 21);
        assertCustomDurations(1, 1, 2);
    }

    private enum ClientGate {
        SAMPLER,
        ON_START,
        TRANSPORT
    }

    @Test
    void cancelDuringClientSamplingKeepsSpanAndDurationConsistent() throws Exception {
        checkBareClientCancellation(ClientGate.SAMPLER);
    }

    @Test
    void cancelDuringClientSpanStartUsesOriginalCancellationTime() throws Exception {
        checkBareClientCancellation(ClientGate.ON_START);
    }

    @Test
    void bareClientRemainsCancellableWhenItsMiddleSearchReturns() throws Exception {
        checkBareClientCancellation(ClientGate.TRANSPORT);
    }

    private void checkBareClientCancellation(ClientGate phase) throws Exception {
        boolean pauseOnStart = phase != ClientGate.TRANSPORT;
        var entered = new CountDownLatch(1);
        var resumeStart = new CountDownLatch(1);
        var outerEnded = new CountDownLatch(2);
        if (phase == ClientGate.SAMPLER) {
            install(
                    new Sampler() {
                        @Override
                        public SamplingResult shouldSample(
                                Context parent,
                                String traceId,
                                String name,
                                SpanKind kind,
                                Attributes attributes,
                                List<LinkData> links) {
                            if (name.equals(CLIENT)) {
                                entered.countDown();
                                Uninterruptibles.awaitUninterruptibly(resumeStart);
                            }
                            return SamplingResult.recordAndSample();
                        }

                        @Override
                        public String getDescription() {
                            return "block-client-before-start";
                        }
                    },
                    true);
        } else if (phase == ClientGate.ON_START) {
            cleanup();
            var gate =
                    new SpanProcessor() {
                        @Override
                        public void onStart(Context parent, ReadWriteSpan span) {
                            if (span.getName().equals(CLIENT)) {
                                entered.countDown();
                                Uninterruptibles.awaitUninterruptibly(resumeStart);
                            }
                        }

                        @Override
                        public boolean isStartRequired() {
                            return true;
                        }

                        @Override
                        public void onEnd(ReadableSpan span) {}

                        @Override
                        public boolean isEndRequired() {
                            return false;
                        }
                    };
            sdk =
                    OpenTelemetrySdk.builder()
                            .setTracerProvider(
                                    SdkTracerProvider.builder()
                                            .addSpanProcessor(gate)
                                            .addSpanProcessor(
                                                    SimpleSpanProcessor.create(exporter()))
                                            .build())
                            .setMeterProvider(
                                    SdkMeterProvider.builder().registerMetricReader(reader).build())
                            .buildAndRegisterGlobal();
        }
        var middleReturned = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exported = new CountDownLatch(3);
        onExport =
                () -> {
                    exported.countDown();
                    outerEnded.countDown();
                };
        var worker = Executors.newSingleThreadExecutor();
        var client = Executors.newSingleThreadExecutor();
        var later = new AtomicReference<Callable<List<KnowledgebaseEntry>>>();
        var restored = new AtomicReference<Boolean>();
        var bare =
                new VikingKnowledgebaseBackend(
                        "fixture",
                        wrapper(
                                () -> {
                                    if (!pauseOnStart) entered.countDown();
                                    Uninterruptibles.awaitUninterruptibly(release);
                                    return ok(HIT);
                                }),
                        true,
                        3,
                        false);
        var middle =
                custom(
                        (q, k) -> {
                            var context = Context.current();
                            later.set(context.wrap(() -> bare.search("independent", k)));
                            client.submit(
                                    context.wrap(
                                            (Callable<Void>)
                                                    () -> {
                                                        var parent = Span.current();
                                                        bare.search("late", k);
                                                        restored.set(Span.current() == parent);
                                                        return null;
                                                    }));
                            assertThat(
                                            Uninterruptibles.awaitUninterruptibly(
                                                    entered, 5, TimeUnit.SECONDS))
                                    .isTrue();
                            return List.of();
                        });
        var outer =
                custom(
                        (q, k) -> {
                            middle.search("middle");
                            middleReturned.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return List.of();
                        });
        try {
            var pending = outer.searchAsync("outer").subscribeOn(Schedulers.from(worker)).test();
            assertThat(middleReturned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(spans).hasSize(1);
            pending.dispose();
            if (pauseOnStart) {
                assertThat(outerEnded.await(5, TimeUnit.SECONDS)).isTrue();
                resumeStart.countDown();
            }
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(spans)
                    .extracting(SpanData::getName)
                    .containsExactlyInAnyOrder("retrieval", "retrieval", CLIENT);
            var cancelled =
                    spans.stream()
                            .filter(s -> s.getName().equals(CLIENT))
                            .findFirst()
                            .orElseThrow();
            assertThat(cancelled.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            if (pauseOnStart) {
                assertThat(cancelled.getEndEpochNanos()).isEqualTo(spans.get(1).getEndEpochNanos());
                var duration =
                        metric(CLIENT_DURATION)
                                .getHistogramData()
                                .getPoints()
                                .iterator()
                                .next()
                                .getSum();
                var elapsed = cancelled.getEndEpochNanos() - cancelled.getStartEpochNanos();
                assertThat(duration).isPositive();
                assertThat(elapsed)
                        .as("span nanos with histogram seconds %s", duration)
                        .isNotNegative();
                assertThat(Math.abs(elapsed / 1e9 - duration)).isLessThan(0.01);
            }
            assertThat(cancelled.getAttributes().get(AttributeKey.stringKey("error.type")))
                    .isEqualTo("CancellationException");
            assertThat(cancelled.getAttributes().toString())
                    .doesNotContain(
                            "late",
                            "found",
                            "veadk.knowledge.viking.request",
                            "veadk.knowledge.viking.response");
            duration(CLIENT_DURATION, 1, "CancellationException");
            release.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            client.submit(() -> {}).get(5, TimeUnit.SECONDS);
            pending.assertNoValues().assertNoErrors();
            assertThat(restored.get()).isTrue();
            assertThat(spans).hasSize(3);
            duration(CLIENT_DURATION, 1, "CancellationException");
            assertThat(later.get().call()).hasSize(1);
            assertThat(spans).hasSize(4);
            assertThat(spans.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            assertThat(spans.get(3).getAttributes().toString())
                    .contains("independent")
                    .doesNotContain("CancellationException");
        } finally {
            resumeStart.countDown();
            release.countDown();
            worker.shutdownNow();
            client.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
            client.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void metricOnlyUnknownDoesNotFetchFirstPage() throws Exception {
        cleanup();
        sdk =
                OpenTelemetrySdk.builder()
                        .setMeterProvider(
                                SdkMeterProvider.builder().registerMetricReader(reader).build())
                        .buildAndRegisterGlobal();
        assertNoPageRead();
        assertThat(spans).isEmpty();
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void captureOffUnknownDoesNotFetchFirstPage() throws Exception {
        assertNoPageRead();
        assertThat(
                        spans.get(0)
                                .getAttributes()
                                .get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
    }

    private void assertNoPageRead() throws Exception {
        var paged = new CountingList();
        var result = custom((q, k) -> paged).search("query");
        assertThat(paged.reads).isZero();
        assertThat(paged.sizes).isZero();
        assertThat(result).isSameAs(paged);
        duration(RETRIEVAL_DURATION, 1, null);
        var point = metric(RETRIEVAL_DURATION).getHistogramData().getPoints().iterator().next();
        assertThat(point.getAttributes().get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
        assertThat(result.get(0).getContent()).isEqualTo("cached");
        assertThat(paged.reads).isOne();
    }

    @Test
    void forwardNeverFetchesLazySourceOrConvertedPagesWithoutProvider() throws Exception {
        cleanup();
        var rejected = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner");
        var lazy = new CountingList();
        var converted = KnowledgeTelemetry.forward(rejected, lazy);
        assertThat(lazy.reads).isZero();
        assertThat(lazy.sizes).isZero();
        assertThat(converted).isSameAs(lazy);
        var opaque = new CountingList();
        KnowledgeTelemetry.forward(opaque, converted);
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
    }

    @Test
    void forwardingBatchWithRejectedPrefixDoesNotMarkReusableCacheHit() throws Exception {
        var rejected =
                viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner").get(0);
        var cache = new KnowledgebaseEntry("fresh", Map.of());
        var source = List.of(rejected, cache);
        var mixed = KnowledgeTelemetry.forward(source, List.of(cache, rejected));
        var result = custom((q, k) -> mixed).search("mixed");
        assertThat(result).isSameAs(mixed);
        assertThat(spans.get(2).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(custom((q, k) -> List.of(result.get(0))).search("filtered").get(0))
                .isSameAs(cache);
        assertThat(spans.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(
                        spans.get(3)
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isOne();
        assertThat(spans.get(3).getAttributes().toString())
                .contains("fresh")
                .doesNotContain("found", "error.type", "veadk.retrieval.outcome");
    }

    @Test
    void successfulPrefixCannotCertifyAnUntracedTail() throws Exception {
        var cache = new KnowledgebaseEntry("cached", Map.of());
        var prefix = Collections.nCopies(20, cache);
        var tail =
                viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner").get(0);
        var mixed = new java.util.ArrayList<>(prefix);
        mixed.add(tail);
        var outer = custom((q, k) -> KnowledgeTelemetry.forward(prefix, mixed));
        assertThat(outer.search("mixed")).isSameAs(mixed);
        var attrs = spans.get(2).getAttributes();
        assertThat(attrs.get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
        assertThat(attrs.toString())
                .doesNotContain(
                        "gen_ai.retrieval.query.text",
                        "gen_ai.retrieval.documents",
                        "veadk.retrieval.result_count",
                        "cached");
    }

    @Test
    void untraceableRebuiltFirstHitCannotExposeRejectedBody() throws Exception {
        var failed = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var kb =
                custom(
                        (q, k) -> {
                            var tail = failed.search(q).get(0);
                            var mixed = new PagedResults(tail);
                            var rebuilt =
                                    new KnowledgebaseEntry(tail.getContent(), tail.getMetadata());
                            return KnowledgeTelemetry.forward(mixed, List.of(rebuilt));
                        });
        var hits = kb.search("question");
        assertThat(hits.get(0).getContent()).isEqualTo("found");
        var attrs = spans.get(2).getAttributes();
        assertThat(attrs.toString())
                .doesNotContain(
                        "found",
                        "question",
                        "veadk.retrieval.result_count",
                        "gen_ai.retrieval.documents");
        assertThat(attrs.get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
    }

    @Test
    void rebuiltHitsRetainIndividualRejectionsAfterReorderingAndFiltering() throws Exception {
        var failed = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var rejected = failed.search("inner").get(0);
        var cache = new KnowledgebaseEntry("safe", Map.of("user", "original"));
        KnowledgeTelemetry.independent(List.of(cache), 1);
        var mixed = new java.util.ArrayList<>(Collections.nCopies(20, cache));
        mixed.add(rejected);
        var rebuilt =
                KnowledgeTelemetry.forwardHit(
                        mixed.get(20),
                        new KnowledgebaseEntry(rejected.getContent(), rejected.getMetadata()));
        var safe =
                KnowledgeTelemetry.forwardHit(
                        cache, new KnowledgebaseEntry(cache.getContent(), cache.getMetadata()));
        var reordered = KnowledgeTelemetry.forward(mixed, List.of(rebuilt, safe));
        var visibleFailure =
                KnowledgeTelemetry.forward(List.of(rejected, cache), List.of(safe, rebuilt));
        var outer =
                custom(
                        (q, k) ->
                                switch (q) {
                                    case "tail" -> mixed;
                                    case "reordered" -> reordered;
                                    case "visible" -> visibleFailure;
                                    case "reuse" -> List.of(rebuilt);
                                    default -> List.of(safe);
                                });
        assertThat(outer.search("tail")).isSameAs(mixed);
        assertThat(
                        spans.get(2)
                                .getAttributes()
                                .get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
        assertThat(outer.search("reordered").get(0)).isSameAs(rebuilt);
        assertThat(outer.search("visible").get(0)).isSameAs(safe);
        assertThat(outer.search("reuse").get(0)).isSameAs(rebuilt);
        for (SpanData span : spans.subList(3, 6)) {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(span.getAttributes().get(AttributeKey.stringKey("error.type")))
                    .isEqualTo("VikingBusinessError");
            assertThat(span.getAttributes().toString())
                    .doesNotContain(
                            "found",
                            "safe",
                            "veadk.retrieval.result_count",
                            "gen_ai.retrieval.query.text",
                            "gen_ai.retrieval.documents",
                            "veadk.retrieval.outcome");
        }
        assertThat(outer.search("filtered").get(0)).isSameAs(safe);
        assertThat(safe.getMetadata()).isSameAs(cache.getMetadata());
        assertThat(rebuilt.getMetadata()).isSameAs(rejected.getMetadata());
        assertThat(JSONUtil.toJson(rebuilt))
                .contains("found")
                .doesNotContain("VikingBusinessError", "retrievalError");
        var filtered = spans.get(6);
        assertThat(filtered.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(
                        filtered.getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isOne();
        assertThat(filtered.getAttributes().toString())
                .contains("safe", "filtered")
                .doesNotContain("found", "error.type", "veadk.retrieval.outcome");
        assertCustomDurations(1, 3, 1);
    }

    @Test
    void lateInvalidHitAlsoRejectsEarlierConvertedEntries() throws Exception {
        var source =
                viking(
                        () ->
                                ok(
                                        "{\"data\":{\"result_list\":[{\"content\":\"before-invalid\"},null]}}"));
        var earlier = source.search("inner").get(0);
        assertThat(custom((q, k) -> List.of(earlier)).search("reuse").get(0).getContent())
                .isEqualTo("before-invalid");
        var attrs = spans.get(2).getAttributes();
        assertThat(attrs.get(AttributeKey.stringKey("error.type")))
                .isEqualTo("VikingInvalidResponse");
        assertThat(attrs.toString())
                .doesNotContain("before-invalid", "reuse", "veadk.retrieval.result_count");
    }

    @Test
    void unsampledDurationsSeparateUnknownRejectedAndIndependent() throws Exception {
        install(Sampler.alwaysOff(), true);
        assertDurationOutcomes();
        assertThat(spans).isEmpty();
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void captureOffDurationsSeparateUnknownRejectedAndIndependent() throws Exception {
        assertDurationOutcomes();
        assertThat(spans)
                .hasSize(6)
                .allSatisfy(
                        s ->
                                assertThat(s.getAttributes().toString())
                                        .doesNotContain(
                                                "gen_ai.retrieval.query.text",
                                                "gen_ai.retrieval.documents",
                                                "found",
                                                "cached-first-page"));
        assertThat(
                        spans.get(2)
                                .getAttributes()
                                .get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
        assertThat(spans.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(spans.get(4).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(
                        spans.get(5)
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(21L);
    }

    private void assertDurationOutcomes() throws Exception {
        var source = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner");
        var tail = source.get(0);
        var unknown = new PagedResults(tail);
        var known = new PagedResults(tail);
        var cache = new PagedResults(new KnowledgebaseEntry("independent", Map.of()));
        var outer =
                custom(
                        (q, k) ->
                                switch (q) {
                                    case "opaque" -> unknown;
                                    case "known" -> KnowledgeTelemetry.forward(source, known);
                                    case "rebuilt" ->
                                            List.of(
                                                    KnowledgeTelemetry.forwardHit(
                                                            tail,
                                                            new KnowledgebaseEntry(
                                                                    tail.getContent(),
                                                                    tail.getMetadata())));
                                    default -> KnowledgeTelemetry.independent(cache, 21);
                                });
        assertThat(outer.searchAsync("opaque").blockingGet()).isSameAs(unknown);
        assertThat(outer.searchAsync("known").blockingGet()).isSameAs(known);
        assertThat(outer.search("rebuilt").get(0).getContent()).isEqualTo("found");
        assertThat(outer.search("cache")).isSameAs(cache);
        assertThat(unknown.reads + known.reads + cache.reads).isZero();
        assertCustomDurations(1, 2, 1);
    }

    private void assertCustomDurations(long unknown, long rejected, long success) {
        assertCustomDurations(unknown, rejected, success, "VikingBusinessError");
    }

    private void assertCustomDurations(
            long unknown, long rejected, long success, String rejection) {
        var backend = AttributeKey.stringKey("veadk.knowledge.backend");
        var outcome = AttributeKey.stringKey("veadk.retrieval.outcome");
        var error = AttributeKey.stringKey("error.type");
        var points = metric(RETRIEVAL_DURATION).getHistogramData().getPoints();
        var counts = new java.util.HashMap<String, Long>();
        for (var point : points) {
            var attrs = point.getAttributes();
            if (!"custom".equals(attrs.get(backend))) continue;
            String key = attrs.get(error);
            if (key != null) assertThat(attrs.get(outcome)).isNull();
            else if (attrs.get(outcome) != null) key = attrs.get(outcome);
            else key = "success";
            assertThat(counts.put(key, point.getCount())).isNull();
        }
        var expected = new java.util.HashMap<String, Long>();
        if (unknown > 0) expected.put("unknown", unknown);
        if (rejected > 0) expected.put(rejection, rejected);
        if (success > 0) expected.put("success", success);
        assertThat(counts).containsExactlyInAnyOrderEntriesOf(expected);
    }

    private static final class OpaqueHits extends java.util.AbstractList<KnowledgebaseEntry> {
        final List<KnowledgebaseEntry> data;
        int reads;
        int sizes;

        OpaqueHits(KnowledgebaseEntry... entries) {
            data = List.of(entries);
        }

        public KnowledgebaseEntry get(int index) {
            reads++;
            return data.get(index);
        }

        public int size() {
            sizes++;
            return data.size();
        }
    }

    private static void assertUnknown(SpanData span) {
        var attrs = span.getAttributes();
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(attrs.toString())
                .doesNotContain(
                        "gen_ai.retrieval.query.text",
                        "gen_ai.retrieval.documents",
                        "veadk.retrieval.result_count",
                        "error.type",
                        "found");
        assertThat(attrs.get(AttributeKey.stringKey("veadk.retrieval.outcome")))
                .isEqualTo("unknown");
    }

    private static void assertKnown(SpanData span, long count) {
        var attrs = span.getAttributes();
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(attrs.toString()).doesNotContain("veadk.retrieval.outcome", "error.type");
        assertThat(attrs.get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(count);
    }

    private static void assertRejected(SpanData span) {
        assertRejected(span, "VikingBusinessError");
    }

    private static void assertRejected(SpanData span, String error) {
        var attrs = span.getAttributes();
        assertThat(attrs.toString())
                .doesNotContain(
                        "veadk.retrieval.outcome",
                        "gen_ai.retrieval.query.text",
                        "gen_ai.retrieval.documents",
                        "veadk.retrieval.result_count",
                        "found");
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(attrs.get(AttributeKey.stringKey("error.type"))).isEqualTo(error);
    }

    private KnowledgebaseEntry rejectedHit() throws IOException {
        return viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner").get(0);
    }

    @Test
    void opaqueToolCopyFindsRejectedTailDuringBusinessRead() throws Exception {
        var rejected = rejectedHit();
        var paged = new PagedResults(rejected);
        var output =
                custom((q, k) -> paged)
                        .searchKnowledgebase("tool")
                        .blockingGet()
                        .getKnowledgebaseEntries();
        assertThat(paged.reads).isEqualTo(21);
        assertThat(paged.nextPageReads).isOne();
        assertThat(output.get(20)).isSameAs(rejected);
        assertRejected(spans.get(2));
        assertThat(custom((q, k) -> output).search("outer")).isSameAs(output);
        assertRejected(spans.get(3));
    }

    @Test
    void openSearchIteratorAndViewEditsInvalidateSuccess() throws Exception {
        var rejected = rejectedHit();
        var throughView = OpensearchResultsFixture.search(21);
        throughView.subList(20, 21).set(0, rejected);
        assertThat(custom((q, k) -> throughView).search("view").get(20)).isSameAs(rejected);
        assertUnknown(spans.get(2));
        var throughIterator = OpensearchResultsFixture.search(21);
        var cursor = throughIterator.listIterator(20);
        cursor.next();
        cursor.set(rejected);
        assertThat(custom((q, k) -> throughIterator).search("iterator").get(20)).isSameAs(rejected);
        assertUnknown(spans.get(3));
        throughIterator.add(rejected);
        assertThat(throughIterator.remove(21)).isSameAs(rejected);
        assertThat(throughIterator).hasSize(21);
    }

    private record RawHit(String text) {}

    private KnowledgebaseEntry selectRawTail(Object hit, String text) throws IOException {
        var reads = new AtomicInteger();
        var parent =
                new java.util.AbstractList<Object>() {
                    @Override
                    public int size() {
                        return 21;
                    }

                    @Override
                    public Object get(int index) {
                        reads.incrementAndGet();
                        return index == 20 ? hit : new RawHit("cache");
                    }
                };
        var retained = parent.get(20);
        var selected = KnowledgeTelemetry.forward(parent, List.of(retained));
        assertThat(selected.get(0)).isSameAs(hit);
        var rebuilt = new KnowledgebaseEntry(text, Map.of("user", "untouched"));
        var result =
                custom((q, k) -> List.of(KnowledgeTelemetry.forwardHit(selected.get(0), rebuilt)))
                        .search("raw-query");
        assertThat(reads.get()).isOne();
        assertThat(result).containsExactly(rebuilt);
        assertThat(rebuilt.getContent()).isEqualTo(text);
        assertThat(rebuilt.getMetadata()).containsExactlyEntriesOf(Map.of("user", "untouched"));
        assertThat(JSONUtil.toJson(rebuilt))
                .doesNotContain("retrievalOrigin", "convertedFrom", "unknown");
        return rebuilt;
    }

    @Test
    void opaqueRawRecordSelectionKeepsUnknown() throws Exception {
        checkRawSelection(new RawHit("found"), true);
    }

    @Test
    void opaqueRawIntegrationSelectionKeepsUnknown() throws Exception {
        checkRawSelection(
                new com.volcengine.veadk.integration.vikingknowledgebase.KnowledgebaseEntry(
                        "found", Map.of()),
                true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void opaqueRawSelectionWithoutCapture() throws Exception {
        checkRawSelection(new RawHit("found"), false);
    }

    @Test
    void opaqueRawPriorConversionIsNotProofOfSuccess() throws Exception {
        var converted =
                KnowledgeTelemetry.forwardHit(
                        new RawHit("found"), new KnowledgebaseEntry("found", Map.of()));
        checkRawSelection(converted, true);
    }

    private void checkRawSelection(Object raw, boolean capture) throws Exception {
        var rejected =
                wrapper(() -> ok(HIT.replace("\"code\":0", "\"code\":42")))
                        .searchKnowledge("fixture", "inner", 1, null, false, 0)
                        .get(0);
        var success =
                wrapper(() -> ok(HIT.replace("found", "accepted")))
                        .searchKnowledge("fixture", "inner", 1, null, false, 0)
                        .get(0);
        var lost = selectRawTail(raw, rejected.getContent());
        assertUnknown(spans.get(2));
        var second =
                KnowledgeTelemetry.forwardHit(
                        lost, new KnowledgebaseEntry(lost.getContent(), lost.getMetadata()));
        assertThat(custom((q, k) -> List.of(second)).search("second")).containsExactly(second);
        assertUnknown(spans.get(3));
        selectRawTail(rejected, rejected.getContent());
        assertRejected(spans.get(4));
        selectRawTail(success, success.getContent());
        assertKnown(spans.get(5), 1);
        var cache = successfulBatch().get(20);
        selectRawTail(cache, cache.getContent());
        assertKnown(spans.get(6), 1);
        assertThat(spans.get(5).getAttributes().toString().contains("accepted")).isEqualTo(capture);
        assertThat(spans.get(6).getAttributes().toString().contains("cache-20")).isEqualTo(capture);
        assertCustomDurations(2, 1, 2);
    }

    private static long itemReads(List<?> spy) {
        return Mockito.mockingDetails(spy).getInvocations().stream()
                .filter(i -> "get".equals(i.getMethod().getName()))
                .count();
    }

    private void installOffsetClock(long offsetSeconds) {
        cleanup();
        var clock =
                new Clock() {
                    public long now() {
                        return Clock.getDefault().now() + TimeUnit.SECONDS.toNanos(offsetSeconds);
                    }

                    public long nanoTime() {
                        return System.nanoTime();
                    }
                };
        sdk =
                OpenTelemetrySdk.builder()
                        .setTracerProvider(
                                SdkTracerProvider.builder()
                                        .setClock(clock)
                                        .addSpanProcessor(SimpleSpanProcessor.create(exporter()))
                                        .build())
                        .setMeterProvider(
                                SdkMeterProvider.builder().registerMetricReader(reader).build())
                        .buildAndRegisterGlobal();
    }

    @Test
    void offsetClockBehindDuringSuccess() throws Exception {
        installOffsetClock(-300);
        assertThat(viking(() -> ok(HIT)).search("question")).hasSize(1);
        assertTiming(null);
    }

    @Test
    void offsetClockAheadDuringFailure() {
        installOffsetClock(300);
        var failure = new IllegalStateException("offline");
        viking(
                        () -> {
                            throw failure;
                        })
                .searchAsync("question")
                .test()
                .assertError(failure);
        assertTiming("IllegalStateException");
    }

    @Test
    void offsetClockDuringCancellation() throws Exception {
        installOffsetClock(300);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ended = new CountDownLatch(2);
        var worker = Executors.newSingleThreadExecutor();
        onExport = ended::countDown;
        try {
            var pending =
                    viking(
                                    () -> {
                                        entered.countDown();
                                        Uninterruptibles.awaitUninterruptibly(release);
                                        return ok(HIT);
                                    })
                            .searchAsync("cancel")
                            .subscribeOn(Schedulers.from(worker))
                            .test();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            pending.dispose();
            assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
            assertTiming("CancellationException");
            assertThat(spans.get(0).getEndEpochNanos()).isEqualTo(spans.get(1).getEndEpochNanos());
            release.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(spans).hasSize(2);
            pending.assertNoValues().assertNoErrors();
        } finally {
            release.countDown();
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private void assertTiming(String error) {
        assertThat(spans).hasSize(2);
        var client =
                spans.stream().filter(s -> CLIENT.equals(s.getName())).findFirst().orElseThrow();
        var retrieval =
                spans.stream()
                        .filter(s -> "retrieval".equals(s.getName()))
                        .findFirst()
                        .orElseThrow();
        assertThat(client.getParentSpanId()).isEqualTo(retrieval.getSpanId());
        assertThat(client.getTraceId()).isEqualTo(retrieval.getTraceId());
        for (var span : spans) {
            var name = span == client ? CLIENT_DURATION : RETRIEVAL_DURATION;
            duration(name, 1, error);
            var point = metric(name).getHistogramData().getPoints().iterator().next();
            long elapsed = span.getEndEpochNanos() - span.getStartEpochNanos();
            assertThat(elapsed)
                    .as("span nanos, histogram seconds %s", point.getSum())
                    .isNotNegative();
            if ("CancellationException".equals(error))
                assertThat(Math.abs(elapsed / 1e9 - point.getSum())).isLessThan(0.01);
            else assertThat(elapsed).isEqualTo(Math.round(point.getSum() * 1e9));
            assertThat(span.getStatus().getStatusCode())
                    .isEqualTo(error == null ? StatusCode.UNSET : StatusCode.ERROR);
            if (error != null)
                assertThat(span.getAttributes().toString()).doesNotContain("found", "question");
        }
    }

    @Test
    void largeBatchCustomTransfersBoundBothSides() throws Exception {
        checkLargeCustomTransfers();
        assertUnknown(spans.get(0));
        assertCustomDurations(1, 0, 0);
    }

    private void checkLargeCustomTransfers() throws Exception {
        int size = 2048;
        var source = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        for (int i = 0; i < size; i++) source.add(new KnowledgebaseEntry("doc-" + i, Map.of()));
        var target = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        target.addAll(source);
        Collections.reverse(target);
        var original = Mockito.spy(source);
        var reordered = Mockito.spy(target);
        KnowledgeTelemetry.independent(original, size);
        long registration = itemReads(original);
        Mockito.clearInvocations(original);
        var forwarded = KnowledgeTelemetry.forward(original, reordered);
        var kb = custom((q, k) -> forwarded);
        assertThat(kb.search("reordered")).isSameAs(reordered);
        long sourceReads = itemReads(original);
        long targetReads = itemReads(reordered);
        assertThat(Math.max(registration, Math.max(sourceReads, targetReads)))
                .as("registration %s, source %s, target %s", registration, sourceReads, targetReads)
                .isLessThanOrEqualTo(64);
        assertThat(reordered.get(0).getContent()).isEqualTo("doc-2047");
        assertThat(reordered.get(size - 1)).isSameAs(source.get(0));
    }

    private static String vikingBatchBody(int size) {
        String hits =
                java.util.stream.IntStream.range(0, size)
                        .mapToObj(i -> "{\"content\":\"viking-" + i + "\"}")
                        .collect(java.util.stream.Collectors.joining(","));
        return "{\"code\":0,\"data\":{\"result_list\":[" + hits + "]}}";
    }

    @Test
    void largeBatchSdkTailKeepsIndividualEvidence() throws Exception {
        int size = 128;
        String body = vikingBatchBody(size);
        var accepted = viking(() -> ok(body)).search("accepted");
        var rejected =
                viking(() -> ok(body.replace("\"code\":0", "\"code\":42"))).search("rejected");
        var cache = OpensearchResultsFixture.search(size);
        assertKnown(spans.get(1), size);
        assertRejected(spans.get(3));
        for (var batch : List.of(accepted, rejected, cache)) {
            var tail = batch.get(size - 1);
            selectRawTail(tail, tail.getContent());
        }
        assertKnown(spans.get(4), 1);
        assertRejected(spans.get(5));
        assertKnown(spans.get(6), 1);
        assertCustomDurations(0, 1, 2);
    }

    @Test
    void largeBatchSdkWithoutProvider() throws Exception {
        cleanup();
        checkLargeSdkBatches();
        checkLargeCustomTransfers();
        assertThat(spans).isEmpty();
    }

    @Test
    void largeBatchSdkWithOnlyMetrics() throws Exception {
        cleanup();
        sdk =
                OpenTelemetrySdk.builder()
                        .setMeterProvider(
                                SdkMeterProvider.builder().registerMetricReader(reader).build())
                        .buildAndRegisterGlobal();
        checkLargeSdkBatches();
        checkLargeCustomTransfers();
        assertThat(spans).isEmpty();
        duration(CLIENT_DURATION, 1, null);
        assertCustomDurations(1, 0, 1);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void largeBatchSdkWithCaptureDisabled() throws Exception {
        checkLargeSdkBatches();
        checkLargeCustomTransfers();
        assertKnown(spans.get(1), 2048);
        assertKnown(spans.get(2), 2048);
        assertUnknown(spans.get(3));
        assertThat(spans)
                .allSatisfy(
                        s ->
                                assertThat(s.getAttributes().toString())
                                        .doesNotContain(
                                                "gen_ai.retrieval.documents",
                                                "gen_ai.retrieval.query.text"));
    }

    private void checkLargeSdkBatches() throws Exception {
        int size = 2048;
        var raw = Mockito.spy(KnowledgeTelemetry.<Object>mutableResults());
        var openSearch = Mockito.spy(KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults());
        var body = vikingBatchBody(size);
        var service = viking(() -> ok(body));
        try (var telemetry =
                Mockito.mockStatic(KnowledgeTelemetry.class, Mockito.CALLS_REAL_METHODS)) {
            telemetry.when(KnowledgeTelemetry::mutableResults).thenReturn(raw, openSearch);
            var converted = service.search("viking");
            assertThat(converted).hasSize(size);
            assertThat(converted.get(size - 1).getContent()).isEqualTo("viking-2047");
            var actual = custom((q, k) -> OpensearchResultsFixture.search(size)).search("open");
            assertThat(actual).isSameAs(openSearch);
            assertThat(raw).hasSize(size);
            assertThat(openSearch).hasSize(size);
            long rawReads = itemReads(raw);
            long openReads = itemReads(openSearch);
            assertThat(openReads)
                    .as(
                            "Viking reads %s including %s conversions, OpenSearch reads %s",
                            rawReads, size, openReads)
                    .isLessThanOrEqualTo(84);
            assertThat(rawReads).isEqualTo(size);
            assertThat(openSearch.get(0)).isNotSameAs(openSearch.get(size - 1));
        }
    }

    @Test
    void prefixAliasDoesNotProveASelectedConversion() throws Exception {
        checkPrefixAlias(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void prefixAliasWithoutCapture() throws Exception {
        checkPrefixAlias(false);
    }

    private void checkPrefixAlias(boolean capture) throws Exception {
        var rejected = rejectedHit();
        var original = new KnowledgebaseEntry(rejected.getContent(), rejected.getMetadata());
        var cache =
                KnowledgeTelemetry.independent(List.of(new KnowledgebaseEntry("safe", Map.of())), 1)
                        .get(0);
        for (var hit : List.of(original, cache, rejected)) {
            var parent = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
            parent.add(hit);
            parent.addAll(Collections.nCopies(19, cache));
            var derived =
                    KnowledgeTelemetry.forwardHit(
                            hit, new KnowledgebaseEntry(hit.getContent(), hit.getMetadata()));
            parent.add(derived);
            // Use a plain, unregistered materialized parent. Only the adapter selects the tail.
            var batch = capture ? new java.util.ArrayList<>(parent) : Mockito.spy(parent);
            var retained = batch.get(20);
            var selected = KnowledgeTelemetry.forward(batch, List.of(retained));
            assertThat(selected.get(0)).isSameAs(derived);
            var copy =
                    KnowledgeTelemetry.forwardHit(
                            selected.get(0),
                            new KnowledgebaseEntry(derived.getContent(), derived.getMetadata()));
            var result = custom((q, k) -> List.of(copy)).search("selected-query");
            assertThat(result).containsExactly(copy);
            if (!capture) Mockito.verify(batch, Mockito.times(1)).get(20);
            assertThat(copy.getContent()).isEqualTo(hit.getContent());
            assertThat(copy.getMetadata()).isSameAs(hit.getMetadata());
        }
        assertUnknown(spans.get(2));
        assertKnown(spans.get(3), 1);
        assertThat(spans.get(3).getAttributes().toString().contains("safe")).isEqualTo(capture);
        assertRejected(spans.get(4));
        assertCustomDurations(1, 1, 1);
    }

    @Test
    void shortForwardUnregisteredNull() throws Exception {
        checkShortForward(false, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void shortForwardUnregisteredNullWithoutCapture() throws Exception {
        checkShortForward(false, false);
    }

    @Test
    void shortForwardAdditionalHit() throws Exception {
        checkShortForward(true, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void shortForwardAdditionalHitWithoutCapture() throws Exception {
        checkShortForward(true, false);
    }

    private void checkShortForward(boolean extra, boolean capture) throws Exception {
        var rejected = rejectedHit();
        var cache = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cache", Map.of()));
        var source =
                extra
                        ? KnowledgeTelemetry.independent(List.of(cache), 1)
                        : Collections.<KnowledgebaseEntry>singletonList(null);
        for (boolean tracked : List.of(false, true)) {
            for (boolean immutable : List.of(false, true)) {
                // Every assertion starts with a fresh DTO, without inherited evidence.
                List<KnowledgebaseEntry> target =
                        tracked ? KnowledgeTelemetry.mutableResults() : new java.util.ArrayList<>();
                var foreign = new KnowledgebaseEntry("found", Map.of("id", "foreign"));
                if (extra) target.add(cache);
                target.add(foreign);
                var destination = immutable ? target.stream().toList() : target;
                var result = KnowledgeTelemetry.forward(source, destination);
                assertThat(custom((q, k) -> result).search("private-query")).isSameAs(destination);
                assertThat(result.get(result.size() - 1)).isSameAs(foreign);
            }
        }
        var mixed =
                KnowledgeTelemetry.forward(
                        source, List.of(new KnowledgebaseEntry("unknown", Map.of()), rejected));
        assertThat(custom((q, k) -> mixed).search("rejection")).isSameAs(mixed);
        var actualNull =
                KnowledgeTelemetry.forward(
                        Collections.singletonList(null),
                        Collections.<KnowledgebaseEntry>singletonList(null));
        assertThat(custom((q, k) -> actualNull).search("actual-null")).isSameAs(actualNull);
        var verified = KnowledgeTelemetry.forward(List.of(cache), List.of(cache));
        assertThat(custom((q, k) -> verified).search("cache-query")).containsExactly(cache);
        for (var span : spans.subList(2, 6)) assertUnknown(span);
        assertRejected(spans.get(6));
        assertKnown(spans.get(7), 1);
        assertKnown(spans.get(8), 1);
        assertThat(spans.get(8).getAttributes().toString().contains("cache-query"))
                .isEqualTo(capture);
        assertCustomDurations(4, 1, 2);
    }

    @Test
    void overlappingReorderDirectFirst() throws Exception {
        checkOverlappingReorder(false);
    }

    @Test
    void overlappingReorderConvertedFirst() throws Exception {
        checkOverlappingReorder(true);
    }

    private void checkOverlappingReorder(boolean convertedFirst) throws Exception {
        var a = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("A", Map.of()));
        var b = KnowledgeTelemetry.forwardHit(a, new KnowledgebaseEntry("B", Map.of()));
        var c = KnowledgeTelemetry.forwardHit(b, new KnowledgebaseEntry("C", Map.of()));
        var rest = successfulBatch().subList(0, 19);
        var source = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        source.add(a);
        source.add(b);
        source.addAll(rest);
        KnowledgeTelemetry.independent(source, source.size());
        var target = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        target.addAll(convertedFirst ? List.of(c, b) : List.of(b, c));
        target.addAll(rest);
        var result = KnowledgeTelemetry.forward(source, target);
        assertThat(custom((q, k) -> result).search("permutation")).isSameAs(target);
        assertKnown(spans.get(0), 21);
        assertCustomDurations(0, 0, 1);
    }

    @Test
    void mappedOpaqueIndependentHitsProveTheResult() throws Exception {
        checkMappedIndependent(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void mappedOpaqueIndependentHitsWithoutCapture() throws Exception {
        checkMappedIndependent(false);
    }

    private void checkMappedIndependent(boolean capture) throws Exception {
        var entries =
                java.util.stream.IntStream.range(0, 70)
                        .mapToObj(
                                i ->
                                        KnowledgeTelemetry.independentHit(
                                                new KnowledgebaseEntry("verified-" + i, Map.of())))
                        .toArray(KnowledgebaseEntry[]::new);
        var span = mapOpaque(entries);
        assertKnown(span, entries.length);
        var attrs = span.getAttributes().toString();
        assertThat(attrs.contains("mapped-query")).isEqualTo(capture);
        assertThat(attrs.contains("verified-19")).isEqualTo(capture);
        assertThat(attrs).doesNotContain("verified-20");
        assertCustomDurations(0, 0, 1);
    }

    @Test
    void mappedOpaqueUnverifiedRejectedAndEmptyRemainDistinct() throws Exception {
        var rejected = rejectedHit();
        var known = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cached", Map.of()));
        var foreign = new KnowledgebaseEntry("found", Map.of());
        assertUnknown(mapOpaque(known, foreign));
        assertRejected(mapOpaque(foreign, known, rejected));
        assertUnknown(mapOpaque());
        assertCustomDurations(2, 1, 0);
    }

    private SpanData mapOpaque(KnowledgebaseEntry... hits) throws Exception {
        var baseline = new OpaqueHits(hits);
        var expected = baseline.stream().map(KnowledgebaseEntry::getContent).toList();
        var source = new OpaqueHits(hits);
        var calls = new AtomicInteger();
        var result =
                KnowledgeTelemetry.mapHits(
                        source,
                        hit -> {
                            calls.incrementAndGet();
                            return new KnowledgebaseEntry(hit.getContent(), hit.getMetadata());
                        });
        assertThat(custom((q, k) -> result).search("mapped-query")).isSameAs(result);
        assertThat(result)
                .extracting(KnowledgebaseEntry::getContent)
                .containsExactlyElementsOf(expected);
        assertThat(calls.get()).isEqualTo(hits.length);
        assertThat(source.reads).isEqualTo(hits.length);
        assertThat(source.sizes).isEqualTo(baseline.sizes);
        return spans.get(spans.size() - 1);
    }

    @Test
    void nullMemberCannotCertifyForeignMutableHit() throws Exception {
        checkNullReorder(true, true);
    }

    @Test
    void nullMemberCannotCertifyForeignImmutableHit() throws Exception {
        checkNullReorder(false, true);
    }

    @Test
    void nullMemberReordersPreserveRepeatedNullsInMutableResult() throws Exception {
        checkNullReorder(true, false);
    }

    @Test
    void nullMemberReordersPreserveRepeatedNullsInImmutableResult() throws Exception {
        checkNullReorder(false, false);
    }

    private void checkNullReorder(boolean mutable, boolean foreign) throws Exception {
        var source = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        source.addAll(successfulBatch().subList(0, 20));
        source.add(null);
        if (!foreign) source.add(null);
        KnowledgeTelemetry.independent(source, source.size());
        var target = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        target.addAll(source);
        Collections.reverse(target);
        if (foreign) target.set(0, new KnowledgebaseEntry("foreign-body", Map.of()));
        var destination = mutable ? target : target.stream().toList();
        var result = KnowledgeTelemetry.forward(source, destination);
        var kb = custom((q, k) -> result);
        assertThat(kb.search("sync")).isSameAs(destination);
        assertThat(kb.searchAsync("async").blockingGet()).isSameAs(destination);
        assertThat(result).containsExactlyElementsOf(target);
        for (var span : spans) {
            if (foreign) assertUnknown(span);
            else assertKnown(span, 22);
        }
        if (foreign) {
            assertThat(result.get(0).getContent()).isEqualTo("foreign-body");
            assertCustomDurations(2, 0, 0);
        } else {
            assertThat(result.get(0)).isNull();
            assertThat(result.get(1)).isNull();
            assertCustomDurations(0, 0, 2);
            kb.searchKnowledgebase("tool").test().assertError(NullPointerException.class);
            assertThat(spans.get(2).getAttributes().get(AttributeKey.stringKey("error.type")))
                    .isEqualTo("NullPointerException");
        }
    }

    @Test
    void filteredRebuildFromAnOpaqueParentCanCarryOnlyTheSelectedHit() throws Exception {
        var rejected = rejectedHit();
        var lost = new KnowledgebaseEntry(rejected.getContent(), rejected.getMetadata());
        var source = new PagedResults(lost);
        // The adapter, not telemetry, chose to fetch this item.
        var retained = source.get(20);
        var selected = KnowledgeTelemetry.forward(source, List.of(retained));
        var rebuilt =
                KnowledgeTelemetry.forwardHit(
                        selected.get(0),
                        new KnowledgebaseEntry(retained.getContent(), retained.getMetadata()));
        var result = custom((q, k) -> List.of(rebuilt)).search("filtered");
        assertThat(result.get(0).getContent()).isEqualTo("found");
        assertThat(source.reads).isOne();
        assertUnknown(spans.get(2));
    }

    @Test
    void opaqueToolCopyPreservesImplicitUnknown() throws Exception {
        checkOpaqueToolCopy();
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void opaqueToolCopyPreservesImplicitUnknownWithoutCapture() throws Exception {
        checkOpaqueToolCopy();
    }

    private void checkOpaqueToolCopy() throws Exception {
        var original = rejectedHit();
        var rebuilt = new KnowledgebaseEntry(original.getContent(), original.getMetadata());
        var cache = new KnowledgebaseEntry("cache", Map.of());
        KnowledgeTelemetry.independent(List.of(cache), 1);
        var mixed = new OpaqueHits(rebuilt, cache);
        var kb = custom((q, k) -> mixed);
        assertThat(kb.search("direct")).isSameAs(mixed);
        assertThat(mixed.reads).isZero();
        assertUnknown(spans.get(2));
        var copy = kb.searchKnowledgebase("tool").blockingGet().getKnowledgebaseEntries();
        assertThat(mixed.reads).isEqualTo(2);
        assertThat(copy).containsExactly(rebuilt, cache);
        assertThat(copy.get(0).getMetadata()).isSameAs(original.getMetadata());
        assertUnknown(spans.get(3));
        assertThat(custom((q, k) -> copy).search("outer")).isSameAs(copy);
        assertUnknown(spans.get(4));
        var proven = new OpaqueHits(original, cache);
        var rejected =
                custom((q, k) -> proven)
                        .searchKnowledgebase("proven")
                        .blockingGet()
                        .getKnowledgebaseEntries();
        assertThat(proven.reads).isEqualTo(2);
        assertThat(rejected).containsExactly(original, cache);
        assertRejected(spans.get(5));
        var fallback = custom((q, k) -> List.of(copy.get(1)));
        assertThat(fallback.search("fallback")).containsExactly(cache);
        assertKnown(spans.get(6), 1);
        assertThat(custom((q, k) -> List.of(copy.get(0))).search("retained"))
                .containsExactly(rebuilt);
        assertUnknown(spans.get(7));
        assertCustomDurations(4, 1, 1);
    }

    @Test
    void unknownEmptyToolCopyDoesNotAffectSharedEmpty() throws Exception {
        checkEmptyUnknown(false);
    }

    @Test
    void unknownEmptyForwardDoesNotAffectSharedEmpty() throws Exception {
        checkEmptyUnknown(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void unknownEmptyWithCaptureOff() throws Exception {
        checkEmptyUnknown(true);
    }

    private void checkEmptyUnknown(boolean materialize) throws Exception {
        var first = KnowledgeTelemetry.forward(new OpaqueHits(), new OpaqueHits());
        List<KnowledgebaseEntry> shared = List.of();
        var result = materialize ? KnowledgeTelemetry.forward(first, shared) : first;
        var kb = custom((q, k) -> result);
        assertThat(kb.search("unknown")).isEmpty();
        assertUnknown(spans.get(0));
        var unknown = kb.searchKnowledgebase("tool").blockingGet().getKnowledgebaseEntries();
        assertThat(unknown).isEmpty();
        assertUnknown(spans.get(1));
        var success =
                custom((q, k) -> shared)
                        .searchKnowledgebase("success")
                        .blockingGet()
                        .getKnowledgebaseEntries();
        assertKnown(spans.get(2), 0);
        assertThat(success).isNotSameAs(unknown).isEmpty();
        assertThat(custom((q, k) -> unknown).search("outer")).isSameAs(unknown);
        assertUnknown(spans.get(3));
        assertThat(custom((q, k) -> success).search("outer")).isSameAs(success);
        assertKnown(spans.get(4), 0);
        var points = metric(RETRIEVAL_DURATION).getHistogramData().getPoints();
        assertThat(points)
                .hasSize(2)
                .allSatisfy(
                        point -> {
                            var attrs = point.getAttributes();
                            assertThat(attrs.get(AttributeKey.stringKey("error.type"))).isNull();
                            var outcome =
                                    attrs.get(AttributeKey.stringKey("veadk.retrieval.outcome"));
                            assertThat(point.getCount())
                                    .isEqualTo("unknown".equals(outcome) ? 3 : 2);
                        });
    }

    @Test
    void mixedEvidenceRejectionFirst() throws Exception {
        checkMixedEvidence(true, true);
    }

    @Test
    void mixedEvidenceUnknownFirst() throws Exception {
        checkMixedEvidence(false, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void mixedEvidenceRejectionFirstWithoutCapture() throws Exception {
        checkMixedEvidence(true, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void mixedEvidenceUnknownFirstWithoutCapture() throws Exception {
        checkMixedEvidence(false, false);
    }

    private static List<KnowledgebaseEntry> rebuildOnly(KnowledgebaseEntry retained) {
        var rebuilt =
                KnowledgeTelemetry.forwardHit(
                        retained,
                        new KnowledgebaseEntry(retained.getContent(), retained.getMetadata()));
        return KnowledgeTelemetry.forward(List.of(retained), List.of(rebuilt));
    }

    private void checkMixedEvidence(boolean rejectionFirst, boolean capture) throws Exception {
        var rejected = rejectedHit();
        var unknown = new KnowledgebaseEntry(rejected.getContent(), Map.of("id", "unverified"));
        var cache =
                KnowledgeTelemetry.independentHit(
                        new KnowledgebaseEntry("independent-cache", Map.of()));
        var opaque = new OpaqueHits(unknown);
        var output = List.of(rejected, unknown, cache);
        var failed = List.of(rejected);
        assertThat(KnowledgeTelemetry.forward(rejectionFirst ? failed : opaque, output))
                .isSameAs(output);
        assertThat(KnowledgeTelemetry.forward(rejectionFirst ? opaque : failed, output))
                .isSameAs(output);
        var mixed = custom((q, k) -> output);
        for (int selected : List.of(1, 0, 2)) {
            int start = spans.size();
            var first =
                    custom(
                            (q, k) -> {
                                var batch = mixed.search("mixed-query");
                                assertThat(batch)
                                        .isSameAs(output)
                                        .containsExactly(rejected, unknown, cache);
                                return rebuildOnly(batch.get(selected));
                            });
            var second = custom((q, k) -> rebuildOnly(first.search("filter-query").get(0)));
            var result = second.search("outer-query");
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getContent()).isEqualTo(output.get(selected).getContent());
            assertThat(result.get(0).getMetadata()).isSameAs(output.get(selected).getMetadata());
            assertThat(spans).hasSize(start + 3);
            assertRejected(spans.get(start));
            for (int i = start + 1; i <= start + 2; i++) {
                var span = spans.get(i);
                assertThat(spans.get(i - 1).getParentSpanId()).isEqualTo(span.getSpanId());
                if (selected == 1) assertUnknown(span);
                else if (selected == 0) assertRejected(span);
                else {
                    assertKnown(span, 1);
                    var attrs = span.getAttributes().toString();
                    assertThat(attrs.contains("independent-cache")).isEqualTo(capture);
                    assertThat(attrs.contains(i == start + 1 ? "filter-query" : "outer-query"))
                            .isEqualTo(capture);
                    assertThat(attrs).doesNotContain("found", "unverified");
                }
            }
        }
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        assertCustomDurations(2, 5, 2);
        duration(CLIENT_DURATION, 1, "VikingBusinessError");
    }

    @Test
    void viewNullAfterHistoryWrapRequiresEvidence() throws Exception {
        checkViewNull(false, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void viewNullAfterHistoryWrapWithoutCapture() throws Exception {
        checkViewNull(false, false);
    }

    @Test
    void viewNullWithValidBatchEvidence() throws Exception {
        checkViewNull(true, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void viewNullWithValidBatchEvidenceWithoutCapture() throws Exception {
        checkViewNull(true, false);
    }

    private void checkViewNull(boolean certified, boolean capture) throws Exception {
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        var cache =
                KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cache-body", Map.of()));
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        root.add(cache);
        root.add(null);
        var view = root.subList(1, 3);
        var opaque = new OpaqueHits();
        if (certified) KnowledgeTelemetry.independent(view, 2);
        else KnowledgeTelemetry.forward(opaque, view);
        var kb = custom((q, k) -> view);
        int edits = 0;
        for (int target : List.of(63, 64, 65)) {
            while (edits < target) {
                root.set(0, new KnowledgebaseEntry("outside-" + ++edits, Map.of()));
            }
            int start = spans.size();
            assertThat(kb.search("private-sync")).isSameAs(view).containsExactly(cache, null);
            assertThat(kb.searchAsync("private-async").blockingGet())
                    .isSameAs(view)
                    .containsExactly(cache, null);
            assertThat(spans).hasSize(start + 2);
            int successes = certified ? Math.min(start + 2, 4) : 0;
            assertAll(
                    "after " + target + " edits",
                    () ->
                            assertThat(spans.subList(start, start + 2))
                                    .allSatisfy(
                                            span -> {
                                                if (certified && target <= 64) {
                                                    assertKnown(span, 2);
                                                    var attrs = span.getAttributes().toString();
                                                    assertThat(attrs.contains("cache-body"))
                                                            .isEqualTo(capture);
                                                    assertThat(attrs.contains("private-"))
                                                            .isEqualTo(capture);
                                                } else assertUnknown(span);
                                            }),
                    () -> assertCustomDurations(start + 2 - successes, 0, successes));
        }
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        kb.searchKnowledgebase("tool").test().assertError(NullPointerException.class);
        assertRejected(spans.get(6), "NullPointerException");
        assertCustomDurations(certified ? 2 : 6, 1, certified ? 4 : 0, "NullPointerException");
    }

    @Test
    void viewNullCannotHideALaterRejectionOrTaintVerifiedCache() throws Exception {
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        var cache = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cache", Map.of()));
        var rejected = rejectedHit();
        root.add(cache);
        root.add(null);
        root.add(rejected);
        var view = root.subList(1, 3);
        KnowledgeTelemetry.forward(new OpaqueHits(), view);
        for (int i = 0; i < 65; i++) root.set(0, cache);
        var kb = custom((q, k) -> view);
        assertThat(kb.search("failed")).containsExactly(null, rejected);
        assertRejected(spans.get(2));
        view.set(0, cache);
        view.set(1, cache);
        assertThat(kb.search("success")).containsExactly(cache, cache);
        assertKnown(spans.get(3), 2);
        assertCustomDurations(0, 1, 1);
    }

    @Test
    void fullAliasSharesEmptySourceInBothRegistrationOrders() throws Exception {
        checkFullAliases(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void fullAliasSharesEmptySourceWithoutCapture() throws Exception {
        checkFullAliases(false);
    }

    private void checkFullAliases(boolean capture) throws Exception {
        record Source(String name, List<KnowledgebaseEntry> entries) {}
        var opaque = new OpaqueHits();
        var failed = viking(() -> new RawResponse(null, 10005, null, null, 503)).search("failed");
        var zero = viking(() -> ok("{}")).search("zero");
        var cache = KnowledgeTelemetry.independent(KnowledgeTelemetry.mutableResults(), 0);
        var sources =
                List.of(
                        new Source("503", failed),
                        new Source("unknown", opaque),
                        new Source("zero", zero),
                        new Source("cache", cache));
        var checks = new java.util.ArrayList<Executable>();
        for (var source : sources) {
            for (boolean nested : List.of(false, true)) {
                for (boolean early : List.of(false, true)) {
                    var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
                    if (nested) root.add(new KnowledgebaseEntry("outside", Map.of()));
                    var parent = nested ? root.subList(1, 1) : root;
                    if (!early) KnowledgeTelemetry.forward(source.entries(), parent);
                    var first = parent.subList(0, 0);
                    var alias = nested ? first.subList(0, 0) : first;
                    if (early) KnowledgeTelemetry.forward(source.entries(), parent);
                    String query =
                            source.name()
                                    + (nested ? "-nested" : "-root")
                                    + (early ? "-early" : "-late");
                    int start = spans.size();
                    var kb = custom((q, k) -> alias);
                    assertThat(custom((q, k) -> parent).search(query)).isSameAs(parent).isEmpty();
                    var direct = kb.search(query);
                    assertThat(direct).isSameAs(alias).isEmpty();
                    var copy =
                            kb.searchKnowledgebase(query).blockingGet().getKnowledgebaseEntries();
                    assertThat(copy).isEmpty();
                    for (var retained : List.of(direct, copy)) {
                        var outer =
                                custom((q, k) -> KnowledgeTelemetry.forward(retained, List.of()));
                        assertThat(outer.search(query)).isEmpty();
                    }
                    assertThat(spans).hasSize(start + 5);
                    checks.add(
                            () ->
                                    assertThat(spans.subList(start, start + 5))
                                            .as(query)
                                            .allSatisfy(
                                                    span ->
                                                            assertEmptySource(
                                                                    span,
                                                                    source.name(),
                                                                    query,
                                                                    capture)));
                }
            }
        }
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        // Four combinations per source, each producing five custom retrievals.
        checks.add(() -> assertCustomDurations(20, 20, 40, "503"));
        assertAll(checks);
    }

    private static void assertEmptySource(
            SpanData span, String source, String query, boolean capture) {
        switch (source) {
            case "503" -> assertRejected(span, "503");
            case "unknown" -> assertUnknown(span);
            default -> {
                assertKnown(span, 0);
                var attrs = span.getAttributes();
                assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                        .isEqualTo(capture ? query : null);
                assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.documents")))
                        .isEqualTo(capture ? "[]" : null);
            }
        }
    }

    @Test
    void fullAliasRegistrationLeavesFinishedSpansAndToolSnapshotsAlone() throws Exception {
        var failed = viking(() -> new RawResponse(null, 10005, null, null, 503)).search("failed");
        var parent = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        var alias = parent.subList(0, 0);
        var kb = custom((q, k) -> alias);
        var snapshot = kb.searchKnowledgebase("before").blockingGet().getKnowledgebaseEntries();
        assertKnown(spans.get(2), 0);
        KnowledgeTelemetry.forward(failed, parent);
        assertThat(kb.search("during")).isSameAs(alias).isEmpty();
        assertRejected(spans.get(3), "503");
        var hit = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cached", Map.of()));
        alias.add(hit);
        assertThat(kb.search("added")).containsExactly(hit);
        assertKnown(spans.get(4), 1);
        alias.clear();
        assertThat(kb.search("removed")).isEmpty();
        assertKnown(spans.get(5), 0);
        assertThat(custom((q, k) -> snapshot).search("snapshot")).isSameAs(snapshot).isEmpty();
        assertKnown(spans.get(6), 0);
        assertKnown(spans.get(2), 0);
        assertRejected(spans.get(3), "503");
        assertCustomDurations(0, 1, 4, "503");
    }

    private enum HitEvidence {
        UNCHANGED,
        UNKNOWN,
        REJECTED,
        INDEPENDENT
    }

    @Test
    void reusedToolCopyWithUnchangedHit() throws Exception {
        checkReusedToolCopy(HitEvidence.UNCHANGED, true);
    }

    @Test
    void reusedToolCopyWithLaterUnknownHit() throws Exception {
        checkReusedToolCopy(HitEvidence.UNKNOWN, true);
    }

    @Test
    void reusedToolCopyWithLaterRejection() throws Exception {
        checkReusedToolCopy(HitEvidence.REJECTED, true);
    }

    @Test
    void reusedToolCopyWithIndependentCacheHit() throws Exception {
        checkReusedToolCopy(HitEvidence.INDEPENDENT, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void reusedToolCopyWithUnchangedHitWithoutCapture() throws Exception {
        checkReusedToolCopy(HitEvidence.UNCHANGED, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void reusedToolCopyWithLaterUnknownHitWithoutCapture() throws Exception {
        checkReusedToolCopy(HitEvidence.UNKNOWN, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void reusedToolCopyWithLaterRejectionWithoutCapture() throws Exception {
        checkReusedToolCopy(HitEvidence.REJECTED, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void reusedToolCopyWithIndependentCacheHitWithoutCapture() throws Exception {
        checkReusedToolCopy(HitEvidence.INDEPENDENT, false);
    }

    private void checkReusedToolCopy(HitEvidence evidence, boolean capture) throws Exception {
        var metadata = Map.of("id", "match", "user", "untouched");
        var hit = new KnowledgebaseEntry("found", metadata);
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.add(hit);
        var response = custom((q, k) -> root).searchKnowledgebase("original").blockingGet();
        List<KnowledgebaseEntry> copy = response.getKnowledgebaseEntries();
        assertThat(copy).isNotSameAs(root).containsExactly(hit);
        assertThat(copy.get(0)).isSameAs(hit);
        assertThrows(UnsupportedOperationException.class, copy::clear);
        var serialized = JSONUtil.toJson(response);
        assertThat(serialized).contains("found", "untouched");
        assertThat(spans).hasSize(1);
        var original = spans.get(0);
        var attributes = original.getAttributes();
        assertToolCopySuccess(original, "original", capture);
        assertCustomDurations(0, 0, 1);
        var sample = metric(RETRIEVAL_DURATION).getHistogramData().getPoints().iterator().next();
        long elapsed = original.getEndEpochNanos() - original.getStartEpochNanos();
        assertThat(Math.round(sample.getSum() * 1e9)).isEqualTo(elapsed);

        var opaque = new OpaqueHits(hit);
        if (evidence == HitEvidence.INDEPENDENT) KnowledgeTelemetry.independentHit(hit);
        if (evidence != HitEvidence.UNCHANGED) {
            var alias = root.subList(0, root.size());
            assertThat(KnowledgeTelemetry.forward(opaque, alias)).isSameAs(alias);
        }
        if (evidence == HitEvidence.REJECTED) {
            // The adapter can now link this exact DTO to a rejected Viking hit.
            assertThat(KnowledgeTelemetry.forwardHit(rejectedHit(), hit)).isSameAs(hit);
        }
        assertCustomDurations(0, 0, 1);

        int next = evidence == HitEvidence.REJECTED ? 3 : 1;
        assertThat(spans).hasSize(next);
        var reused = custom((q, k) -> copy).search("reuse");
        assertThat(reused).isSameAs(copy).containsExactly(hit);
        assertThat(reused.get(0)).isSameAs(hit);
        assertThat(response.getKnowledgebaseEntries()).isSameAs(copy);
        assertThat(hit.getContent()).isEqualTo("found");
        assertThat(hit.getMetadata()).isSameAs(metadata);
        assertThat(JSONUtil.toJson(response)).isEqualTo(serialized);
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        assertThat(spans).hasSize(next + 1);
        var current = spans.get(next);
        assertThat(current.getSpanId()).isNotEqualTo(original.getSpanId());
        switch (evidence) {
            case UNKNOWN -> {
                assertUnknown(current);
                assertCustomDurations(1, 0, 1);
            }
            case REJECTED -> {
                assertRejected(current);
                assertCustomDurations(0, 1, 1);
            }
            case UNCHANGED, INDEPENDENT -> {
                assertToolCopySuccess(current, "reuse", capture);
                assertCustomDurations(0, 0, 2);
            }
        }

        // The original export and the reader's earlier cumulative point stay intact.
        assertThat(spans.get(0)).isSameAs(original);
        assertThat(original.getAttributes()).isEqualTo(attributes);
        assertToolCopySuccess(original, "original", capture);
        assertToolDurations(sample, elapsed, current);
    }

    private void assertToolDurations(HistogramPointData sample, long elapsed, SpanData current) {
        assertThat(sample.getCount()).isOne();
        assertThat(Math.round(sample.getSum() * 1e9)).isEqualTo(elapsed);
        long currentElapsed = current.getEndEpochNanos() - current.getStartEpochNanos();
        var backend = AttributeKey.stringKey("veadk.knowledge.backend");
        for (var point : metric(RETRIEVAL_DURATION).getHistogramData().getPoints()) {
            if (!"custom".equals(point.getAttributes().get(backend))) continue;
            long expected =
                    point.getAttributes().equals(sample.getAttributes()) ? elapsed : currentElapsed;
            if (point.getCount() == 2) expected += currentElapsed;
            assertThat(Math.round(point.getSum() * 1e9)).isEqualTo(expected);
        }
    }

    private static void assertToolCopySuccess(SpanData span, String query, boolean capture) {
        assertKnown(span, 1);
        var attrs = span.getAttributes();
        assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                .isEqualTo(capture ? query : null);
        var docs = attrs.get(AttributeKey.stringKey("gen_ai.retrieval.documents"));
        if (capture) assertThat(docs).contains("found", "match").doesNotContain("untouched");
        else assertThat(docs).isNull();
    }

    @Test
    void toolSnapshotChecksBeyondThePreview() {
        checkToolSnapshots(true, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void toolSnapshotChecksBeyondThePreviewWithoutCapture() {
        checkToolSnapshots(false, false);
    }

    @Test
    void toolSnapshotRetainsOriginalRegistrationAfterSecondToolCall() {
        checkToolSnapshots(true, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void toolSnapshotRetainsOriginalRegistrationAfterSecondToolCallWithoutCapture() {
        checkToolSnapshots(false, true);
    }

    @Test
    void toolSnapshotCanShareIdentityWithAFreshCertifiedGuavaSource() throws Exception {
        var copy =
                java.util.stream.IntStream.rangeClosed(1, 65)
                        .mapToObj(i -> new KnowledgebaseEntry("doc-" + i, Map.of()))
                        .collect(ImmutableList.toImmutableList());
        KnowledgeTelemetry.independent(copy, 65);
        var backend = custom((q, k) -> copy);
        assertThat(backend.search("fresh")).isSameAs(copy);
        assertThat(backend.searchKnowledgebase("original").blockingGet().getKnowledgebaseEntries())
                .isSameAs(copy);
        var saved = ToolSnapshotFixture.savedSuccess(copy);
        assertKnown(spans.get(0), 65);
        assertSnapshotSuccess(spans.get(1), "original", 65, true);

        var tail = copy.get(64);
        KnowledgeTelemetry.forward(new OpaqueHits(tail), List.of(tail));
        assertThat(backend.search("direct")).isSameAs(copy);
        assertThat(backend.searchKnowledgebase("tool").blockingGet().getKnowledgebaseEntries())
                .isSameAs(copy);
        assertUnknown(spans.get(2));
        assertUnknown(spans.get(3));
        assertThat(ToolSnapshotFixture.savedSuccess(copy)).isSameAs(saved);
        assertCustomDurations(2, 0, 2);
    }

    @Test
    void toolSnapshotKeepsExplicitBatchRejectionBeyondTheProofLimit() throws Exception {
        var retained = rejectedHit();
        var hits = new KnowledgebaseEntry[65];
        java.util.Arrays.setAll(hits, i -> new KnowledgebaseEntry("doc-" + i, Map.of()));
        hits[64] = retained;
        var source = KnowledgeTelemetry.forward(List.of(retained), new OpaqueHits(hits));
        var copy =
                custom((q, k) -> source)
                        .searchKnowledgebase("original")
                        .blockingGet()
                        .getKnowledgebaseEntries();
        assertThat(copy.get(64)).isSameAs(retained);
        var backend = custom((q, k) -> copy);
        assertThat(backend.search("direct")).isSameAs(copy);
        assertThat(backend.searchKnowledgebase("tool").blockingGet().getKnowledgebaseEntries())
                .isSameAs(copy);
        assertThat(spans.subList(2, 5)).allSatisfy(KnowledgeTelemetryTest::assertRejected);
        assertCustomDurations(0, 3, 0);
    }

    private void checkToolSnapshots(boolean capture, boolean tool) {
        var checks = new java.util.ArrayList<Executable>();
        for (int position : List.of(1, 20, 21, 64, 65)) {
            for (var evidence : HitEvidence.values()) {
                int size = position == 1 ? 1 : Math.max(21, position);
                checks.add(
                        () ->
                                assertAll(
                                        "size=" + size + ", position=" + position + ", " + evidence,
                                        () ->
                                                checkToolSnapshot(
                                                        size, position, evidence, capture, tool)));
            }
        }
        checks.add(() -> checkToolSnapshot(21, 1, HitEvidence.UNKNOWN, capture, tool));
        // Even an unverified tail cannot mask a rejection in the checked prefix.
        checks.add(() -> checkToolSnapshot(65, 64, HitEvidence.REJECTED, capture, tool));
        assertAll(checks);
    }

    private void checkToolSnapshot(
            int size, int position, HitEvidence evidence, boolean capture, boolean tool)
            throws Exception {
        install(Sampler.alwaysOn(), true);
        spans.clear();
        var metadata = Map.of("user", "untouched");
        var hits = new KnowledgebaseEntry[size];
        for (int i = 0; i < size; i++) hits[i] = new KnowledgebaseEntry("doc-" + (i + 1), metadata);
        var hit = hits[position - 1];
        var source = new OpaqueHits(hits);
        KnowledgeTelemetry.independent(source, size);
        assertThat(source.reads).isZero();
        assertThat(source.sizes).isZero();
        var first = custom((q, k) -> source).searchKnowledgebase("original").blockingGet();
        var copy = first.getKnowledgebaseEntries();
        var saved = ToolSnapshotFixture.savedSuccess(copy);
        assertThat(source.reads).isEqualTo(size);
        int sizes = source.sizes;
        assertThat(copy).hasSize(size);
        assertThat(copy.get(position - 1)).isSameAs(hit);
        var serialized = JSONUtil.toJson(first);
        assertThat(spans).hasSize(1);
        var original = spans.get(0);
        var attributes = original.getAttributes();
        assertSnapshotSuccess(original, "original", size, capture);
        assertCustomDurations(0, 0, 1);
        var sample = metric(RETRIEVAL_DURATION).getHistogramData().getPoints().iterator().next();
        long elapsed = original.getEndEpochNanos() - original.getStartEpochNanos();
        assertThat(Math.round(sample.getSum() * 1e9)).isEqualTo(elapsed);

        var opaque = new OpaqueHits(hit);
        if (evidence == HitEvidence.INDEPENDENT) KnowledgeTelemetry.independentHit(hit);
        if (evidence != HitEvidence.UNCHANGED) KnowledgeTelemetry.forward(opaque, List.of(hit));
        if (evidence == HitEvidence.REJECTED) KnowledgeTelemetry.forwardHit(rejectedHit(), hit);
        assertThat(ToolSnapshotFixture.savedSuccess(copy)).isSameAs(saved);
        var backend = custom((q, k) -> copy);
        int next = spans.size();
        // The second tool call must finish copying before we read the registration again.
        var actual =
                tool
                        ? backend.searchKnowledgebase("reuse")
                                .blockingGet()
                                .getKnowledgebaseEntries()
                        : backend.search("reuse");
        assertThat(actual).isSameAs(copy);
        assertThat(first.getKnowledgebaseEntries()).isSameAs(copy);
        for (int i = 0; i < size; i++) assertThat(actual.get(i)).isSameAs(hits[i]);
        assertThat(hit.getMetadata()).isSameAs(metadata);
        assertThat(JSONUtil.toJson(first)).isEqualTo(serialized);
        assertThat(source.reads).isEqualTo(size);
        assertThat(source.sizes).isEqualTo(sizes);
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        assertThat(spans).hasSize(next + 1);
        assertThat(spans.get(0)).isSameAs(original);
        assertThat(original.getAttributes()).isEqualTo(attributes);
        assertSnapshotSuccess(original, "original", size, capture);
        var current = spans.get(next);
        assertThat(current.getSpanId()).isNotEqualTo(original.getSpanId());
        assertAll(
                () -> assertThat(ToolSnapshotFixture.savedSuccess(copy)).isSameAs(saved),
                () -> {
                    if (evidence == HitEvidence.REJECTED && position <= 64) {
                        assertRejected(current);
                        assertCustomDurations(0, 1, 1);
                    } else if (size > 64 || evidence == HitEvidence.UNKNOWN) {
                        // Only the old batch count covers an unchecked tail.
                        assertUnknown(current);
                        assertCustomDurations(1, 0, 1);
                    } else {
                        assertSnapshotSuccess(current, "reuse", size, capture);
                        assertCustomDurations(0, 0, 2);
                    }
                },
                () -> assertToolDurations(sample, elapsed, current));
    }

    private static void assertSnapshotSuccess(
            SpanData span, String query, int size, boolean capture) {
        assertKnown(span, size);
        var attrs = span.getAttributes();
        assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                .isEqualTo(capture ? query : null);
        var docs = attrs.get(AttributeKey.stringKey("gen_ai.retrieval.documents"));
        if (capture) {
            var preview =
                    java.util.stream.IntStream.rangeClosed(1, Math.min(20, size))
                            .mapToObj(i -> Map.of("content", "doc-" + i))
                            .toList();
            assertThat(docs).isEqualTo(JSONUtil.toJson(preview));
        } else assertThat(docs).isNull();
    }

    private enum Replay {
        SYNC,
        ASYNC,
        TOOL
    }

    private enum LateEvidence {
        UNKNOWN_TAIL,
        REJECTED_TAIL,
        REJECTED_PREFIX,
        FORWARDED_REJECTION
    }

    @Test
    void sharedGuavaRegistrationBeforeTailChanges() {
        checkGuavaRegistration(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void sharedGuavaRegistrationBeforeTailChangesWithoutCapture() {
        checkGuavaRegistration(false);
    }

    private void checkGuavaRegistration(boolean capture) {
        var checks = new java.util.ArrayList<Executable>();
        for (var path : Replay.values()) {
            for (var evidence : LateEvidence.values()) {
                for (boolean register : List.of(false, true)) {
                    checks.add(
                            () ->
                                    assertAll(
                                            path + " " + evidence + " register=" + register,
                                            () ->
                                                    checkGuavaRegistration(
                                                            capture, path, evidence, register)));
                }
            }
        }
        assertAll(checks);
    }

    private void checkGuavaRegistration(
            boolean capture, Replay path, LateEvidence evidence, boolean register)
            throws Exception {
        var first = new SharedGuava(65, capture);
        var cache = first.cache;
        // At this point all hits are still independent. Change them only afterwards.
        if (register) assertThat(KnowledgeTelemetry.independent(cache, 65)).isSameAs(cache);
        var tail = cache.get(64);
        var opaque = new OpaqueHits(tail);
        switch (evidence) {
            case UNKNOWN_TAIL -> KnowledgeTelemetry.forward(opaque, List.of(tail));
            case REJECTED_PREFIX -> KnowledgeTelemetry.forwardHit(rejectedHit(), cache.get(63));
            case REJECTED_TAIL, FORWARDED_REJECTION -> {
                KnowledgeTelemetry.forwardHit(rejectedHit(), tail);
                if (evidence == LateEvidence.FORWARDED_REJECTION)
                    assertThat(KnowledgeTelemetry.forward(List.of(tail), cache)).isSameAs(cache);
            }
        }
        var expected =
                switch (evidence) {
                    case UNKNOWN_TAIL, REJECTED_TAIL -> HitEvidence.UNKNOWN;
                    case REJECTED_PREFIX, FORWARDED_REJECTION -> HitEvidence.REJECTED;
                };
        assertAll(
                first::assertHistory,
                () -> first.replay(cache, path, expected),
                first::assertHistory);
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
    }

    @Test
    void sharedGuavaForwardPreservesFirstToolRegistration() {
        checkGuavaForward(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void sharedGuavaForwardPreservesFirstToolRegistrationWithoutCapture() {
        checkGuavaForward(false);
    }

    private void checkGuavaForward(boolean capture) {
        var checks = new java.util.ArrayList<Executable>();
        for (var evidence : HitEvidence.values()) {
            for (boolean same : List.of(true, false)) {
                checks.add(
                        () ->
                                assertAll(
                                        evidence + " same=" + same,
                                        () -> checkGuavaForward(capture, evidence, same)));
            }
        }
        assertAll(checks);
    }

    private void checkGuavaForward(boolean capture, HitEvidence evidence, boolean same)
            throws Exception {
        var first = new SharedGuava(1, capture);
        var copy = first.cache;
        var hit = copy.get(0);
        var opaque = new OpaqueHits(hit);
        if (evidence == HitEvidence.INDEPENDENT) KnowledgeTelemetry.independentHit(hit);
        if (evidence != HitEvidence.UNCHANGED) KnowledgeTelemetry.forward(opaque, List.of(hit));
        if (evidence == HitEvidence.REJECTED) KnowledgeTelemetry.forwardHit(rejectedHit(), hit);
        first.assertHistory();

        var target = same ? ImmutableList.copyOf(copy) : ImmutableList.of(hit);
        if (same) assertThat(target).isSameAs(copy);
        else assertThat(target).isNotSameAs(copy);
        assertThat(KnowledgeTelemetry.forward(copy, target)).isSameAs(target);
        // Check both moments even if forwarding has already overwritten the record.
        assertAll(
                first::assertHistory,
                () -> first.replay(target, Replay.TOOL, evidence),
                first::assertHistory);
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
    }

    private final class SharedGuava {
        final ImmutableList<KnowledgebaseEntry> cache;
        final boolean capture;
        final Object saved;
        final String serialized;
        final SpanData original;
        final HistogramPointData sample;
        final long elapsed;
        final Map<String, String> metadata = Map.of("user", "untouched");

        SharedGuava(int size, boolean capture) throws Exception {
            install(Sampler.alwaysOn(), true);
            spans.clear();
            this.capture = capture;
            cache =
                    java.util.stream.IntStream.rangeClosed(1, size)
                            .mapToObj(i -> new KnowledgebaseEntry("doc-" + i, metadata))
                            .collect(ImmutableList.toImmutableList());
            // The short case starts without any individual hit credential.
            if (size > 1) KnowledgeTelemetry.independent(cache, size);
            var snapshot =
                    custom((q, k) -> cache)
                            .searchKnowledgebase("original")
                            .blockingGet()
                            .getKnowledgebaseEntries();
            assertThat(snapshot).isSameAs(cache);
            saved = ToolSnapshotFixture.savedSuccess(snapshot);
            serialized = JSONUtil.toJson(snapshot);
            original = spans.get(0);
            elapsed = original.getEndEpochNanos() - original.getStartEpochNanos();
            assertCustomDurations(0, 0, 1);
            sample = metric(RETRIEVAL_DURATION).getHistogramData().getPoints().iterator().next();
            assertHistory();
        }

        void assertHistory() throws Exception {
            assertThat(spans.get(0)).isSameAs(original);
            assertSnapshotSuccess(original, "original", cache.size(), capture);
            assertThat(sample.getCount()).isOne();
            assertThat(Math.round(sample.getSum() * 1e9)).isEqualTo(elapsed);
            assertThat(JSONUtil.toJson(cache)).isEqualTo(serialized);
            assertThat(ToolSnapshotFixture.savedSuccess(cache)).isSameAs(saved);
        }

        void replay(ImmutableList<KnowledgebaseEntry> target, Replay path, HitEvidence expected)
                throws Exception {
            var backend = custom((q, k) -> target);
            int next = spans.size();
            var actual =
                    switch (path) {
                        case SYNC -> backend.search("reuse");
                        case ASYNC -> backend.searchAsync("reuse").blockingGet();
                        case TOOL ->
                                backend.searchKnowledgebase("reuse")
                                        .blockingGet()
                                        .getKnowledgebaseEntries();
                    };
            assertThat(actual).isSameAs(target);
            for (int i = 0; i < cache.size(); i++) {
                assertThat(actual.get(i)).isSameAs(cache.get(i));
                assertThat(actual.get(i).getMetadata()).isSameAs(metadata);
            }
            assertThat(spans).hasSize(next + 1);
            var span = spans.get(next);
            assertThat(span.getSpanId()).isNotEqualTo(original.getSpanId());
            assertToolDurations(sample, elapsed, span);
            switch (expected) {
                case UNKNOWN -> {
                    assertUnknown(span);
                    assertCustomDurations(1, 0, 1);
                }
                case REJECTED -> {
                    assertRejected(span);
                    assertCustomDurations(0, 1, 1);
                }
                case UNCHANGED, INDEPENDENT -> {
                    assertSnapshotSuccess(span, "reuse", cache.size(), capture);
                    assertCustomDurations(0, 0, 2);
                }
            }
        }
    }

    @Test
    void emptyViewHistoryPreserves503() throws Exception {
        checkEmptyView(true, false);
    }

    @Test
    void emptyViewHistoryPreservesUnknown() throws Exception {
        checkEmptyView(false, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void emptyViewHistoryPreserves503WithoutCapture() throws Exception {
        checkEmptyView(true, false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void emptyViewHistoryPreservesUnknownWithoutCapture() throws Exception {
        checkEmptyView(false, false);
    }

    @Test
    void emptyViewAliasPreserves503() throws Exception {
        checkEmptyView(true, true);
    }

    @Test
    void emptyViewAliasPreservesUnknown() throws Exception {
        checkEmptyView(false, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void emptyViewAliasPreserves503WithoutCapture() throws Exception {
        checkEmptyView(true, true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void emptyViewAliasPreservesUnknownWithoutCapture() throws Exception {
        checkEmptyView(false, true);
    }

    private void checkEmptyView(boolean rejected, boolean alias) throws Exception {
        var opaque = new OpaqueHits();
        var source =
                rejected
                        ? viking(() -> new RawResponse(null, 10005, null, null, 503))
                                .search("viking")
                        : KnowledgeTelemetry.forward(opaque, List.<KnowledgebaseEntry>of());
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        var view = root.subList(0, 0);
        assertThat(KnowledgeTelemetry.forward(source, view)).isSameAs(view);
        var result = alias ? view.subList(0, 0) : view;
        var kb = custom((q, k) -> result);
        List<KnowledgebaseEntry> shared = List.of();
        int edits = 0;
        int first = spans.size();
        for (int target : alias ? List.of(0, 63, 64, 65) : List.of(63, 64, 65)) {
            while (edits < target) {
                root.set(0, new KnowledgebaseEntry("outside-" + ++edits, Map.of()));
            }
            int start = spans.size();
            var direct = kb.search("sync-" + target);
            var copy =
                    kb.searchKnowledgebase("tool-" + target)
                            .blockingGet()
                            .getKnowledgebaseEntries();
            assertThat(direct).isSameAs(result).isEmpty();
            assertThat(copy).isEmpty();
            for (var from : List.of(direct, copy)) {
                var outer = custom((q, k) -> KnowledgeTelemetry.forward(from, shared));
                assertThat(outer.search("forward-" + target)).isEmpty();
            }
            assertThat(spans).hasSize(start + 4);
            int total = spans.size() - first;
            assertAll(
                    "after " + target + " root replacements",
                    () ->
                            assertThat(spans.subList(start, start + 4))
                                    .allSatisfy(
                                            span -> {
                                                if (rejected) assertRejected(span, "503");
                                                else assertUnknown(span);
                                            }),
                    () ->
                            assertCustomDurations(
                                    rejected ? 0 : total, rejected ? total : 0, 0, "503"));
        }
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        if (rejected) duration(CLIENT_DURATION, 1, "503");
        int expected = spans.size() - first;
        var clean = custom((q, k) -> shared);
        assertThat(clean.search("shared")).isSameAs(shared).isEmpty();
        assertKnown(spans.get(spans.size() - 1), 0);
        assertThat(clean.searchKnowledgebase("clean").blockingGet().getKnowledgebaseEntries())
                .isEmpty();
        assertKnown(spans.get(spans.size() - 1), 0);
        assertCustomDurations(rejected ? 0 : expected, rejected ? expected : 0, 2, "503");
    }

    @Test
    void emptyViewAliasEditsReplaceTheInheritedFailure() throws Exception {
        var failure = viking(() -> new RawResponse(null, 10005, null, null, 503)).search("viking");
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        var view = KnowledgeTelemetry.forward(failure, root.subList(1, 1));
        for (int i = 0; i < 65; i++) root.set(0, root.get(0));
        var alias = view.subList(0, 0);
        var kb = custom((q, k) -> alias);
        assertThat(kb.search("failed")).isSameAs(alias).isEmpty();
        assertRejected(spans.get(2), "503");
        var inserted = new KnowledgebaseEntry("unverified", Map.of());
        alias.add(inserted);
        assertThat(kb.search("added")).containsExactly(inserted);
        assertUnknown(spans.get(3));
        var cache = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cached", Map.of()));
        root.set(1, cache);
        assertThat(kb.search("cached")).containsExactly(cache);
        assertKnown(spans.get(4), 1);
        assertThat(alias.remove(0)).isSameAs(cache);
        assertThat(kb.search("cleared")).isSameAs(alias).isEmpty();
        assertKnown(spans.get(5), 0);
        assertThat(view).isEmpty();
        assertCustomDurations(1, 1, 2, "503");
    }

    @Test
    void emptyViewSuccessfulZeroHitsAndIndependentCache() throws Exception {
        checkSuccessfulEmptyView(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void emptyViewSuccessfulZeroHitsAndIndependentCacheWithoutCapture() throws Exception {
        checkSuccessfulEmptyView(false);
    }

    private void checkSuccessfulEmptyView(boolean capture) throws Exception {
        var zero = viking(() -> ok("{}")).search("no-hits");
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.add(new KnowledgebaseEntry("outside", Map.of()));
        var view = root.subList(0, 0);
        var cache = KnowledgeTelemetry.independent(root.subList(1, 1), 0);
        KnowledgeTelemetry.forward(zero, view);
        for (int i = 0; i < 65; i++) root.set(0, root.get(0));
        for (var batch : List.of(view, cache)) {
            var alias = batch.subList(0, 0);
            var kb = custom((q, k) -> alias);
            assertThat(kb.search("zero")).isSameAs(alias).isEmpty();
            assertThat(kb.searchKnowledgebase("zero").blockingGet().getKnowledgebaseEntries())
                    .isEmpty();
        }
        assertThat(spans).hasSize(6);
        assertKnown(spans.get(1), 0);
        for (var span : spans.subList(2, 6)) {
            assertKnown(span, 0);
            var attrs = span.getAttributes();
            assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.query.text")))
                    .isEqualTo(capture ? "zero" : null);
            assertThat(attrs.get(AttributeKey.stringKey("gen_ai.retrieval.documents")))
                    .isEqualTo(capture ? "[]" : null);
        }
        assertCustomDurations(0, 0, 4);
        duration(CLIENT_DURATION, 1, null);
    }

    @Test
    void resultViewEmptyCertificationExpiresOnInsertion() throws Exception {
        var rejected = rejectedHit();
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        var view = root.subList(0, 0);
        KnowledgeTelemetry.independent(view, 0);
        var kb = custom((q, k) -> view);
        assertThat(kb.search("empty")).isSameAs(view).isEmpty();
        assertKnown(spans.get(2), 0);
        view.add(rejected);
        assertThat(kb.search("insertion")).isSameAs(view).containsExactly(rejected);
        assertThat(spans.get(3).getAttributes().toString())
                .doesNotContain("insertion", "veadk.retrieval.result_count");
        assertRejected(spans.get(3));
        assertCustomDurations(0, 1, 1);
    }

    @Test
    void resultViewRetainsUnknownAfterRemovingRejectedMember() throws Exception {
        var rejected = rejectedHit();
        var unknown = new KnowledgebaseEntry("unverified", Map.of());
        var cache =
                KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("known-cache", Map.of()));
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.addAll(List.of(rejected, unknown, cache));
        var view = root.subList(0, 3);
        var opaque = new OpaqueHits(unknown);
        KnowledgeTelemetry.forward(List.of(rejected), view);
        KnowledgeTelemetry.forward(opaque, view);
        var kb = custom((q, k) -> view);
        assertThat(kb.search("before")).containsExactly(rejected, unknown, cache);
        assertRejected(spans.get(2));
        view.subList(0, 2).removeIf(hit -> hit == rejected);
        assertThat(kb.search("mixed")).isSameAs(view).containsExactly(unknown, cache);
        assertUnknown(spans.get(3));
        assertThat(custom((q, k) -> rebuildOnly(view.get(0))).search("unknown"))
                .extracting(KnowledgebaseEntry::getContent)
                .containsExactly("unverified");
        assertUnknown(spans.get(4));
        view.removeIf(hit -> hit == unknown);
        assertThat(kb.search("cache")).isSameAs(view).containsExactly(cache);
        assertKnown(spans.get(5), 1);
        assertThat(spans.get(5).getAttributes().toString()).contains("known-cache");
        assertThat(opaque.reads).isZero();
        assertThat(opaque.sizes).isZero();
        assertCustomDurations(2, 1, 1);
    }

    @Test
    void resultViewNestedRemovalInvalidatesBothViews() throws Exception {
        checkViewRemoval(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void resultViewNestedRemovalWithoutCapture() throws Exception {
        checkViewRemoval(false);
    }

    private void checkViewRemoval(boolean capture) throws Exception {
        var rejected = rejectedHit();
        var cache =
                KnowledgeTelemetry.independentHit(
                        new KnowledgebaseEntry("retained-cache", Map.of()));
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.addAll(List.of(rejected, cache, rejected, cache, rejected));
        var parent = root.subList(1, 4);
        var child = parent.subList(1, 3);
        for (var view : List.of(parent, child)) {
            assertThat(KnowledgeTelemetry.forward(List.of(rejected), view)).isSameAs(view);
        }
        var kb = custom((q, k) -> q.equals("parent") ? parent : child);
        assertThat(child.removeIf(hit -> false)).isFalse();
        assertThat(kb.search("parent")).containsExactly(cache, rejected, cache);
        assertThat(kb.search("child")).containsExactly(rejected, cache);
        assertRejected(spans.get(2));
        assertRejected(spans.get(3));
        assertThat(child.removeIf(hit -> hit == rejected)).isTrue();
        assertThat(kb.search("parent")).isSameAs(parent).containsExactly(cache, cache);
        assertThat(kb.search("child")).isSameAs(child).containsExactly(cache);
        assertThat(root).containsExactly(rejected, cache, cache, rejected);
        for (int i = 4; i <= 5; i++) {
            var span = spans.get(i);
            assertKnown(span, 6 - i);
            var attrs = span.getAttributes().toString();
            assertThat(attrs.contains("retained-cache")).isEqualTo(capture);
            assertThat(attrs.contains(i == 4 ? "parent" : "child")).isEqualTo(capture);
            assertThat(attrs).doesNotContain("found");
        }
        assertCustomDurations(0, 2, 2);
    }

    @Test
    void resultViewRootReplacementInvalidatesParentAndChild() throws Exception {
        checkViewReplacement(true);
    }

    @Test
    void resultViewChildReplacementInvalidatesParentAndChild() throws Exception {
        checkViewReplacement(false);
    }

    private void checkViewReplacement(boolean viaRoot) throws Exception {
        var rejected = rejectedHit();
        var cache = KnowledgeTelemetry.independentHit(new KnowledgebaseEntry("cached", Map.of()));
        var unknown = new KnowledgebaseEntry("unverified-content", Map.of());
        var root = KnowledgeTelemetry.<KnowledgebaseEntry>mutableResults();
        root.addAll(List.of(rejected, cache, cache, rejected));
        var parent = root.subList(1, 3);
        var child = parent.subList(1, 2);
        KnowledgeTelemetry.independent(parent, 2);
        KnowledgeTelemetry.independent(child, 1);
        var kb = custom((q, k) -> q.equals("parent") ? parent : child);
        var editor = viaRoot ? root : child;
        int offset = viaRoot ? 2 : 0;
        assertThat(editor.set(offset, unknown)).isSameAs(cache);
        assertThat(kb.search("parent")).isSameAs(parent).containsExactly(cache, unknown);
        assertThat(kb.search("child")).isSameAs(child).containsExactly(unknown);
        assertUnknown(spans.get(2));
        assertUnknown(spans.get(3));
        assertThat(editor.set(offset, rejected)).isSameAs(unknown);
        assertThat(kb.search("parent")).containsExactly(cache, rejected);
        assertThat(kb.search("child")).containsExactly(rejected);
        assertRejected(spans.get(4));
        assertRejected(spans.get(5));
        KnowledgeTelemetry.forward(List.of(rejected), parent);
        KnowledgeTelemetry.forward(List.of(rejected), child);
        assertThat(editor.set(offset, cache)).isSameAs(rejected);
        assertThat(kb.search("parent")).containsExactly(cache, cache);
        assertThat(kb.search("child")).containsExactly(cache);
        assertKnown(spans.get(6), 2);
        assertKnown(spans.get(7), 1);
        assertThat(spans.get(7).getAttributes().toString()).contains("cached", "child");
        assertCustomDurations(2, 2, 2);
    }

    @Test
    void filteredRebuildKeepsUnknownSeparateFromIndependentCache() throws Exception {
        checkFilteredRebuild(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void filteredRebuildKeepsUnknownWithoutCapture() throws Exception {
        checkFilteredRebuild(false);
    }

    private void checkFilteredRebuild(boolean capture) throws Exception {
        var rejected = rejectedHit();
        var opaque = new OpaqueHits(rejected);
        var rebuilt = new KnowledgebaseEntry(rejected.getContent(), rejected.getMetadata());
        var cache = new KnowledgebaseEntry("independent-cache", Map.of());
        KnowledgeTelemetry.independent(List.of(cache), 1);
        var first = KnowledgeTelemetry.forward(opaque, List.of(rebuilt, cache));
        var inner = custom((q, k) -> first).search("mixed");
        assertUnknown(spans.get(2));
        assertThat(opaque.reads).isZero();
        var outer =
                custom(
                        (q, k) -> {
                            var retained = inner.get(q.equals("keep-unknown") ? 0 : 1);
                            var converted =
                                    KnowledgeTelemetry.forwardHit(
                                            retained,
                                            new KnowledgebaseEntry(
                                                    retained.getContent(), retained.getMetadata()));
                            return KnowledgeTelemetry.forward(
                                    List.of(retained), List.of(converted));
                        });
        var output = outer.search("keep-unknown").get(0);
        assertThat(output.getContent()).isEqualTo("found");
        assertThat(output.getMetadata()).isSameAs(rejected.getMetadata());
        assertThat(JSONUtil.toJson(output))
                .contains("found")
                .doesNotContain("retrievalOrigin", "unknown");
        assertUnknown(spans.get(3));
        assertThat(custom((q, k) -> List.of(output)).search("reuse")).containsExactly(output);
        assertUnknown(spans.get(4));
        assertThat(outer.search("keep-cache").get(0).getContent()).isEqualTo("independent-cache");
        assertKnown(spans.get(5), 1);
        assertThat(spans.get(5).getAttributes().toString().contains("independent-cache"))
                .isEqualTo(capture);
        assertThat(custom((q, k) -> List.of(rejected, output)).search("rejection"))
                .containsExactly(rejected, output);
        assertRejected(spans.get(6));
        assertCustomDurations(3, 1, 1);
    }

    @Test
    void toolCopyTransfersBatchWithoutAdditionalPageRead() throws Exception {
        var rejected = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42"))).search("inner");
        var paged = new PagedResults(rejected.get(0));
        var output =
                custom((q, k) -> KnowledgeTelemetry.forward(rejected, paged))
                        .searchKnowledgebase("tool")
                        .blockingGet()
                        .getKnowledgebaseEntries();
        assertThat(paged.reads).isEqualTo(21);
        assertThat(paged.nextPageReads).isOne();
        assertThat(output.get(20)).isSameAs(rejected.get(0));
        assertThat(custom((q, k) -> output).search("outer")).isSameAs(output);
        assertThat(spans.subList(2, 4))
                .allSatisfy(
                        s -> {
                            assertThat(s.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                            assertThat(s.getAttributes().toString())
                                    .doesNotContain(
                                            "veadk.retrieval.result_count",
                                            "gen_ai.retrieval.query.text",
                                            "gen_ai.retrieval.documents",
                                            "found",
                                            "cached-first-page");
                        });
    }

    private static final class PagedResults extends java.util.AbstractList<KnowledgebaseEntry> {
        final KnowledgebaseEntry cached =
                new KnowledgebaseEntry("cached-first-page", Map.of("user", "untouched"));
        final KnowledgebaseEntry last;
        int reads;
        int nextPageReads;

        PagedResults(KnowledgebaseEntry last) {
            this.last = last;
        }

        public int size() {
            return 21;
        }

        public KnowledgebaseEntry get(int index) {
            java.util.Objects.checkIndex(index, size());
            reads++;
            if (index == 20) {
                nextPageReads++;
                return last;
            }
            return cached;
        }
    }

    @Test
    void untraceableTailIsUnknown() throws Exception {
        assertMixedTail(false);
    }

    @Test
    void forwardedRejectionInTailFailsWithoutReadingNextPage() throws Exception {
        assertMixedTail(true);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void untraceableTailIsUnknownWithoutCapture() throws Exception {
        assertMixedTail(false);
    }

    @Test
    @SetEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", value = "false")
    void forwardedRejectionInTailFailsWithoutCapture() throws Exception {
        assertMixedTail(true);
    }

    private void assertMixedTail(boolean forward) throws Exception {
        var rejected = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var paged = new AtomicReference<PagedResults>();
        var outer =
                custom(
                        (q, k) -> {
                            var source = rejected.search("inner");
                            var mixed = new PagedResults(source.get(0));
                            paged.set(mixed);
                            return forward ? KnowledgeTelemetry.forward(source, mixed) : mixed;
                        });

        var result = outer.search("outer-query");
        var mixed = paged.get();
        assertThat(result).isSameAs(mixed);
        assertThat(mixed.nextPageReads).isZero();
        assertThat(mixed.reads).isZero();
        assertThat(spans).hasSize(3);
        var outerSpan = spans.get(2);
        var attrs = outerSpan.getAttributes();
        var error = AttributeKey.stringKey("error.type");
        var outcome = AttributeKey.stringKey("veadk.retrieval.outcome");
        assertThat(outerSpan.getStatus().getStatusCode())
                .isEqualTo(forward ? StatusCode.ERROR : StatusCode.UNSET);
        assertThat(attrs.get(outcome)).isEqualTo(forward ? null : "unknown");
        assertThat(attrs.get(error)).isEqualTo(forward ? "VikingBusinessError" : null);
        assertThat(attrs.toString())
                .doesNotContain(
                        "veadk.retrieval.result_count",
                        "gen_ai.retrieval.query.text",
                        "gen_ai.retrieval.documents",
                        "outer-query",
                        "cached-first-page",
                        "found");
        var backend = AttributeKey.stringKey("veadk.knowledge.backend");
        assertThat(metric(RETRIEVAL_DURATION).getHistogramData().getPoints())
                .filteredOn(p -> "custom".equals(p.getAttributes().get(backend)))
                .singleElement()
                .satisfies(
                        p -> {
                            assertThat(p.getCount()).isOne();
                            assertThat(p.getAttributes().get(error)).isEqualTo(attrs.get(error));
                            assertThat(p.getAttributes().get(outcome))
                                    .isEqualTo(attrs.get(outcome));
                            assertThat(p.getAttributes().toString())
                                    .doesNotContain("outer-query", "cached-first-page", "found");
                        });
        duration(CLIENT_DURATION, 1, "VikingBusinessError");
        assertThat(result.get(20)).isSameAs(mixed.last);
        assertThat(mixed.nextPageReads).isOne();
        assertThat(mixed.last.getContent()).isEqualTo("found");
        assertThat(mixed.last.getMetadata())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("user", "private", "id", "match", "score", "0"));
        assertThat(mixed.cached.getMetadata())
                .containsExactlyEntriesOf(Map.of("user", "untouched"));

        // The unmodified cache hit remains a valid independent fallback.
        assertThat(custom((q, k) -> List.of(mixed.cached)).search("cache").get(0))
                .isSameAs(mixed.cached);
        var cache = spans.get(3);
        assertThat(cache.getAttributes().get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(1L);
        assertThat(cache.getAttributes().get(error)).isNull();
        assertThat(cache.getAttributes().get(outcome)).isNull();
    }

    private static final class CountingList extends java.util.AbstractList<KnowledgebaseEntry>
            implements java.util.RandomAccess {
        int sizes;
        int reads;

        @Override
        public java.util.Iterator<KnowledgebaseEntry> iterator() {
            throw new AssertionError("telemetry must not open a lazy iterator");
        }

        public int size() {
            sizes++;
            return 100_000;
        }

        public KnowledgebaseEntry get(int index) {
            reads++;
            return new KnowledgebaseEntry("cached", Map.of());
        }
    }

    @Test
    void noProviderDoesNotReadLazyResultsBeforeCaller() throws Exception {
        cleanup();
        var lazy = new CountingList();
        var outer = custom((q, k) -> lazy);
        var sync = outer.search("sync");
        var async = outer.searchAsync("async").blockingGet();
        assertThat(lazy.reads).isZero();
        assertThat(lazy.sizes).isZero();
        assertThat(sync.get(0).getContent()).isEqualTo("cached");
        assertThat(async.get(0).getContent()).isEqualTo("cached");
        assertThat(lazy.reads).isEqualTo(2);
    }

    @Test
    void earlierFailureDoesNotForceFullTraversalOfLazyFallback() throws Exception {
        var inner = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var lazy = new CountingList();
        var outer =
                custom(
                        (q, k) -> {
                            inner.search(q);
                            return KnowledgeTelemetry.independent(lazy, 100_000);
                        });
        var result = outer.search("query");
        assertThat(lazy.sizes).isZero();
        assertThat(lazy.reads).isZero();
        assertThat(result).isSameAs(lazy);
        assertThat(spans.get(2).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(
                        spans.get(2)
                                .getAttributes()
                                .get(AttributeKey.longKey("veadk.retrieval.result_count")))
                .isEqualTo(100_000L);
        assertThat(spans.get(2).getAttributes().toString())
                .doesNotContain("veadk.retrieval.outcome", "cached", "found");
        assertThat(result.get(0).getContent()).isEqualTo("cached");
        assertThat(lazy.reads).isOne();
    }

    @Test
    void cancellationReachesActiveGrandchildAfterMiddleSearchReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var middleReturned = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exported = new CountDownLatch(4);
        onExport = exported::countDown;
        var worker = Executors.newSingleThreadExecutor();
        var grandchild = Executors.newSingleThreadExecutor();
        var inner =
                viking(
                        () -> {
                            entered.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return ok(HIT);
                        });
        var middle =
                custom(
                        (q, k) -> {
                            grandchild.submit(
                                    Context.current()
                                            .wrap(
                                                    (Callable<List<KnowledgebaseEntry>>)
                                                            () -> inner.search("child")));
                            assertThat(
                                            Uninterruptibles.awaitUninterruptibly(
                                                    entered, 5, TimeUnit.SECONDS))
                                    .isTrue();
                            return List.of();
                        });
        var outer =
                custom(
                        (q, k) -> {
                            middle.search("middle");
                            middleReturned.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return List.of();
                        });
        try {
            var pending = outer.searchAsync("outer").subscribeOn(Schedulers.from(worker)).test();
            assertThat(middleReturned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(spans)
                    .singleElement()
                    .satisfies(
                            s ->
                                    assertThat(s.getStatus().getStatusCode())
                                            .isEqualTo(StatusCode.UNSET));
            pending.dispose();
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            var cancelled = spans.subList(1, 4);
            assertThat(cancelled)
                    .extracting(SpanData::getName)
                    .containsExactlyInAnyOrder(CLIENT, "retrieval", "retrieval");
            assertThat(cancelled)
                    .allSatisfy(
                            span -> {
                                assertThat(span.getStatus().getStatusCode())
                                        .isEqualTo(StatusCode.ERROR);
                                assertThat(
                                                span.getAttributes()
                                                        .get(AttributeKey.stringKey("error.type")))
                                        .isEqualTo("CancellationException");
                                assertThat(span.getAttributes().toString())
                                        .doesNotContain(
                                                "found",
                                                "question",
                                                "gen_ai.retrieval.query.text",
                                                "gen_ai.retrieval.documents",
                                                "veadk.retrieval.result_count",
                                                "veadk.knowledge.viking.request",
                                                "veadk.knowledge.viking.response");
                            });
            duration(CLIENT_DURATION, 1, "CancellationException");
            var backend = AttributeKey.stringKey("veadk.knowledge.backend");
            var error = AttributeKey.stringKey("error.type");
            assertThat(metric(RETRIEVAL_DURATION).getHistogramData().getPoints())
                    .filteredOn(p -> "viking".equals(p.getAttributes().get(backend)))
                    .singleElement()
                    .satisfies(
                            p -> {
                                assertThat(p.getCount()).isOne();
                                assertThat(p.getAttributes().get(error))
                                        .isEqualTo("CancellationException");
                            });
            release.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            grandchild.submit(() -> {}).get(5, TimeUnit.SECONDS);
            pending.assertNoValues().assertNoErrors();
            assertThat(spans).hasSize(4);
            duration(CLIENT_DURATION, 1, "CancellationException");
            assertThat(metric(RETRIEVAL_DURATION).getHistogramData().getPoints())
                    .allSatisfy(p -> assertThat(p.getCount()).isOne())
                    .hasSize(3);
        } finally {
            release.countDown();
            worker.shutdownNow();
            grandchild.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
            grandchild.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void preassembledWorkerResultStillCarriesRejection() throws Exception {
        var work =
                viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")))
                        .searchAsync("inner")
                        .subscribeOn(Schedulers.io());
        var outer = custom((query, topK) -> work.blockingGet());
        assertThat(outer.search("outer").get(0).getContent()).isEqualTo("found");
        assertThat(spans)
                .hasSize(3)
                .allSatisfy(
                        span -> {
                            assertThat(
                                            span.getAttributes()
                                                    .get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("VikingBusinessError");
                            assertThat(span.getAttributes().toString())
                                    .doesNotContain(
                                            "found",
                                            "gen_ai.retrieval.documents",
                                            "gen_ai.retrieval.query.text",
                                            "veadk.retrieval.result_count");
                        });
        var points = metric(RETRIEVAL_DURATION).getHistogramData().getPoints();
        assertThat(points)
                .hasSize(2)
                .allSatisfy(
                        point -> {
                            assertThat(point.getCount()).isOne();
                            assertThat(
                                            point.getAttributes()
                                                    .get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("VikingBusinessError");
                        });
    }

    @Test
    void lazyForwardDoesNotHoldCancellationLock() throws Exception {
        var failed = wrapper(() -> ok("{\"code\":42,\"data\":{}}"));
        var inspecting = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var cleanup = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        var disposer = Executors.newSingleThreadExecutor();
        var exported = new CountDownLatch(2);
        onExport = exported::countDown;
        try {
            var kb =
                    custom(
                            (query, topK) -> {
                                var source =
                                        failed.searchKnowledge(
                                                "fixture", query, topK, null, false, 0);
                                var lazy = new CountingList();
                                var forwarded = KnowledgeTelemetry.forward(source, lazy);
                                assertThat(lazy.sizes).isZero();
                                assertThat(lazy.reads).isZero();
                                // Only the backend itself blocks. Forwarding must not initiate a
                                // read.
                                inspecting.countDown();
                                try {
                                    cleanup.await();
                                } catch (InterruptedException ex) {
                                    interrupted.countDown();
                                    Thread.currentThread().interrupt();
                                }
                                return forwarded;
                            });
            var observer =
                    kb.searchAsync("query").subscribeOn(Schedulers.from(worker, true)).test();
            assertThat(inspecting.await(5, TimeUnit.SECONDS)).isTrue();
            disposer.submit(observer::dispose).get(3, TimeUnit.SECONDS);
            assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            observer.assertNoValues().assertNoErrors();
            duration(RETRIEVAL_DURATION, 1, "CancellationException");
        } finally {
            cleanup.countDown();
            worker.shutdownNow();
            disposer.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
            disposer.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void preassembledToolResponseCarriesOnlyRejectedEntries() throws Exception {
        var inner = viking(() -> ok(HIT.replace("\"code\":0", "\"code\":42")));
        var task =
                inner.searchKnowledgebase("inner")
                        .map(response -> response.getKnowledgebaseEntries())
                        .subscribeOn(Schedulers.io());
        var outer =
                custom(
                        (query, topK) -> {
                            var entries = new java.util.ArrayList<>(task.blockingGet());
                            if (query.equals("replace")) {
                                entries.set(0, new KnowledgebaseEntry("cached", Map.of()));
                            }
                            return entries;
                        });
        var rejected = outer.search("forward");
        assertThat(rejected.get(0).getContent()).isEqualTo("found");
        assertThat(JSONUtil.toJson(rejected))
                .contains("found")
                .doesNotContain("retrievalError", "VikingBusinessError");
        assertThat(spans.get(2).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("VikingBusinessError");
        assertThat(spans.get(2).getAttributes().toString())
                .doesNotContain(
                        "found", "gen_ai.retrieval.documents", "veadk.retrieval.result_count");
        assertThat(outer.search("replace").get(0).getContent()).isEqualTo("cached");
        assertThat(spans.get(5).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(spans.get(5).getAttributes().toString()).contains("cached");
    }

    @Test
    void failedForwardDoesNotBreakLazyCaller() throws Exception {
        var failed = wrapper(() -> ok("{\"code\":42,\"data\":{}}"));
        var kb =
                custom(
                        (query, topK) -> {
                            var source =
                                    failed.searchKnowledge("fixture", query, topK, null, false, 0);
                            return KnowledgeTelemetry.forward(
                                    source,
                                    new java.util.AbstractList<KnowledgebaseEntry>() {
                                        public int size() {
                                            throw new IllegalStateException("not loaded");
                                        }

                                        public KnowledgebaseEntry get(int index) {
                                            return new KnowledgebaseEntry("unavailable", Map.of());
                                        }
                                    });
                        });
        assertThat(kb.search("query").get(0).getContent()).isEqualTo("unavailable");
        assertThat(spans.get(1).getAttributes().toString())
                .doesNotContain("unavailable", "gen_ai.retrieval.documents");
    }

    @Test
    void cancellingAssemblerDoesNotCancelIndependentSubscriber() throws Exception {
        var assembled = new CountDownLatch(1);
        var subscribed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var request =
                new AtomicReference<io.reactivex.rxjava3.core.Single<List<KnowledgebaseEntry>>>();
        var inner =
                viking(
                        () -> {
                            subscribed.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return ok(HIT);
                        });
        var assembler =
                custom(
                        (query, topK) -> {
                            request.set(inner.searchAsync("independent"));
                            assembled.countDown();
                            Uninterruptibles.awaitUninterruptibly(release);
                            return List.of();
                        });
        var a = Executors.newSingleThreadExecutor();
        var b = Executors.newSingleThreadExecutor();
        var parent = sdk.getTracer("test").spanBuilder("subscriber").startSpan();
        var exported = new CountDownLatch(3);
        onExport = exported::countDown;
        try {
            var first = assembler.searchAsync("assemble").subscribeOn(Schedulers.from(a)).test();
            assertThat(assembled.await(5, TimeUnit.SECONDS)).isTrue();
            var hits =
                    b.submit(
                            () -> {
                                try (var scope = parent.makeCurrent()) {
                                    return request.get().blockingGet();
                                }
                            });
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
            first.dispose();
            release.countDown();
            assertThat(hits.get(5, TimeUnit.SECONDS)).hasSize(1);
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(spans)
                    .filteredOn(s -> s.getTraceId().equals(parent.getSpanContext().getTraceId()))
                    .hasSize(2)
                    .allSatisfy(
                            s ->
                                    assertThat(s.getStatus().getStatusCode())
                                            .isEqualTo(StatusCode.UNSET));
        } finally {
            release.countDown();
            a.shutdownNow();
            b.shutdownNow();
            a.awaitTermination(5, TimeUnit.SECONDS);
            b.awaitTermination(5, TimeUnit.SECONDS);
            parent.end();
        }
    }

    @Test
    void disposedToolSkipsLateResponseConversion() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        var exported = new CountDownLatch(1);
        onExport = exported::countDown;
        var unhandled = new CopyOnWriteArrayList<Throwable>();
        var previous = io.reactivex.rxjava3.plugins.RxJavaPlugins.getErrorHandler();
        io.reactivex.rxjava3.plugins.RxJavaPlugins.setErrorHandler(unhandled::add);
        try {
            var tool =
                    custom(
                            (query, topK) -> {
                                entered.countDown();
                                Uninterruptibles.awaitUninterruptibly(release);
                                return Collections.singletonList(null);
                            });
            var observer =
                    tool.searchKnowledgebase("late").subscribeOn(Schedulers.from(worker)).test();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            observer.dispose();
            release.countDown();
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            observer.assertNoValues().assertNoErrors();
            assertThat(unhandled).isEmpty();
            duration(RETRIEVAL_DURATION, 1, "CancellationException");
        } finally {
            release.countDown();
            worker.shutdownNow();
            io.reactivex.rxjava3.plugins.RxJavaPlugins.setErrorHandler(previous);
        }
    }

    @Test
    void workerSpanDoesNotHideEnclosingFailure() throws Exception {
        var inner = viking(() -> new RawResponse(null, 10005, null, null, 503));
        var outer =
                custom(
                        (query, topK) -> {
                            var work = inner.searchAsync(query);
                            return CompletableFuture.supplyAsync(
                                            () -> {
                                                var worker =
                                                        sdk.getTracer("test")
                                                                .spanBuilder("worker")
                                                                .setNoParent()
                                                                .startSpan();
                                                try (var ignored = worker.makeCurrent()) {
                                                    return work.blockingGet();
                                                } finally {
                                                    worker.end();
                                                }
                                            })
                                    .join();
                        });
        assertThat(outer.search("forward")).isEmpty();
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly(CLIENT, "retrieval", "worker", "retrieval");
        assertThat(spans.get(1).getParentSpanId()).isEqualTo(spans.get(2).getSpanId());
        assertThat(spans.get(3).getAttributes().get(AttributeKey.stringKey("error.type")))
                .isEqualTo("503");
    }

    @Test
    void toolConversionFailureDoesNotEmitSuccessfulRetrieval() {
        custom((q, k) -> Collections.singletonList(null))
                .searchKnowledgebase("question")
                .test()
                .assertError(NullPointerException.class);
        assertThat(spans)
                .singleElement()
                .satisfies(
                        span -> {
                            assertThat(
                                            span.getAttributes()
                                                    .get(AttributeKey.stringKey("error.type")))
                                    .isEqualTo("NullPointerException");
                            assertThat(span.getAttributes().toString())
                                    .doesNotContain(
                                            "question",
                                            "veadk.retrieval.result_count",
                                            "gen_ai.retrieval.documents");
                        });
        duration(RETRIEVAL_DURATION, 1, "NullPointerException");
    }

    @Test
    void slowCancellationExporterCannotDeliverLateSuccess() throws Exception {
        var entered = new CountDownLatch(1);
        var releaseBackend = new CountDownLatch(1);
        var exporting = new CountDownLatch(1);
        var releaseExport = new CountDownLatch(1);
        var exported = new CountDownLatch(1);
        var scheduler = Executors.newSingleThreadExecutor();
        var disposer = Executors.newSingleThreadExecutor();
        onExport =
                () -> {
                    exporting.countDown();
                    Uninterruptibles.awaitUninterruptibly(releaseExport);
                    exported.countDown();
                };
        try {
            var pending =
                    custom(
                                    (q, k) -> {
                                        entered.countDown();
                                        Uninterruptibles.awaitUninterruptibly(releaseBackend);
                                        return List.of();
                                    })
                            .searchAsync("question")
                            .subscribeOn(Schedulers.from(scheduler))
                            .test();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var disposed = disposer.submit(pending::dispose);
            assertThat(exporting.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pending.isDisposed()).isTrue();
            releaseBackend.countDown();
            scheduler.submit(() -> {}).get(5, TimeUnit.SECONDS);
            pending.assertNoValues().assertNoErrors();
            disposed.get(5, TimeUnit.SECONDS);
            duration(RETRIEVAL_DURATION, 1, "CancellationException");
        } finally {
            releaseBackend.countDown();
            releaseExport.countDown();
            scheduler.shutdownNow();
            disposer.shutdownNow();
        }
        assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void nestedCancellationClaimsBothRetrievalsBeforeExportAndStaysCancelled() throws Exception {
        var entered = new CountDownLatch(1);
        var releaseBackend = new CountDownLatch(1);
        var exporting = new CountDownLatch(1);
        var releaseExport = new CountDownLatch(1);
        var exported = new CountDownLatch(3);
        var scheduler = Executors.newSingleThreadExecutor();
        var disposer = Executors.newSingleThreadExecutor();
        var later = new AtomicReference<Runnable>();
        var wrapper = wrapper(() -> ok(HIT));
        var inner =
                viking(
                        () -> {
                            later.set(
                                    Context.current()
                                            .wrap(
                                                    (Runnable)
                                                            () ->
                                                                    wrapper.searchKnowledge(
                                                                            "fixture", "later", 1,
                                                                            null, false, 0)));
                            entered.countDown();
                            Uninterruptibles.awaitUninterruptibly(releaseBackend);
                            return ok(HIT);
                        });
        onExport =
                () -> {
                    exporting.countDown();
                    Uninterruptibles.awaitUninterruptibly(releaseExport);
                    exported.countDown();
                };
        try {
            var pending =
                    custom((q, k) -> inner.search(q))
                            .searchAsync("question")
                            .subscribeOn(Schedulers.from(scheduler))
                            .test();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var disposed = disposer.submit(pending::dispose);
            assertThat(exporting.await(5, TimeUnit.SECONDS)).isTrue();
            releaseBackend.countDown();
            scheduler.submit(() -> {}).get(5, TimeUnit.SECONDS);
            pending.assertNoValues().assertNoErrors();
            disposed.get(5, TimeUnit.SECONDS);
            releaseExport.countDown();
            assertThat(exported.await(5, TimeUnit.SECONDS)).isTrue();
            // All active observations use the cancellation time, not the time the exporter resumes.
            assertThat(spans)
                    .extracting(SpanData::getEndEpochNanos)
                    .containsOnly(spans.get(0).getEndEpochNanos());
            later.get().run();
            assertThat(spans)
                    .hasSize(4)
                    .allSatisfy(
                            span -> {
                                assertThat(
                                                span.getAttributes()
                                                        .get(AttributeKey.stringKey("error.type")))
                                        .isEqualTo("CancellationException");
                                assertThat(span.getAttributes().toString())
                                        .doesNotContain(
                                                "found",
                                                "question",
                                                "later",
                                                "veadk.retrieval.result_count");
                            });
            duration(CLIENT_DURATION, 2, "CancellationException");
        } finally {
            releaseBackend.countDown();
            releaseExport.countDown();
            scheduler.shutdownNow();
            disposer.shutdownNow();
        }
    }

    @Test
    void nestedSearchRestoresOuterClientAndMeasuresEachExecution() throws Exception {
        var nested = viking(() -> ok("{}"));
        var outer =
                viking(
                        () -> {
                            var client = Span.current();
                            nested.searchAsync("nested").blockingGet();
                            assertThat(Span.current()).isSameAs(client);
                            return ok(HIT);
                        });
        var caller = Span.current();
        assertThat(outer.search("question")).hasSize(1);
        assertThat(Span.current()).isSameAs(caller);
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly(CLIENT, "retrieval", CLIENT, "retrieval");
        for (int i = 0; i < 3; i++) {
            assertThat(spans.get(i).getParentSpanId()).isEqualTo(spans.get(i + 1).getSpanId());
        }
        duration(CLIENT_DURATION, 2, null);
        duration(RETRIEVAL_DURATION, 2, null);
    }

    @Test
    void noMetricReaderStillRecordsBothSpans() throws Exception {
        install(Sampler.alwaysOn(), false);
        assertThat(viking(() -> ok(HIT)).search("question")).hasSize(1);
        assertThat(spans).extracting(SpanData::getName).containsExactly(CLIENT, "retrieval");
    }

    @Test
    void noSpanProcessorStillRecordsBothDurations() throws Exception {
        cleanup();
        sdk =
                OpenTelemetrySdk.builder()
                        .setMeterProvider(
                                SdkMeterProvider.builder().registerMetricReader(reader).build())
                        .buildAndRegisterGlobal();
        assertThat(viking(() -> ok(HIT)).search("question")).hasSize(1);
        assertThat(spans).isEmpty();
        duration(CLIENT_DURATION, 1, null);
        duration(RETRIEVAL_DURATION, 1, null);
    }

    @Test
    void invalidUserTextCannotCorruptTheSerializedPreview() throws Exception {
        String invalid = "bad" + (char) 0xd800;
        var kb =
                KnowledgeBase.builder()
                        .backendInstance(
                                new BaseKnowledgebaseBackend() {
                                    public void precheckIndexNaming() {}

                                    public List<KnowledgebaseEntry> search(String query, int topK) {
                                        return List.of(
                                                new KnowledgebaseEntry(
                                                        invalid, Map.of("id", invalid)));
                                    }
                                })
                        .build();
        var result = kb.search(invalid);
        assertThat(result.get(0).getMetadata()).containsEntry("id", invalid);
        var attrs = spans.get(0).getAttributes();
        var docs = attrs.get(AttributeKey.stringKey("gen_ai.retrieval.documents"));
        assertThat(JSONUtil.parseJson(docs).get(0).has("id")).isFalse();
        assertThat(StandardCharsets.UTF_8.newEncoder().canEncode(docs)).isTrue();
        assertThat(
                        StandardCharsets.UTF_8
                                .newEncoder()
                                .canEncode(
                                        attrs.get(
                                                AttributeKey.stringKey(
                                                        "gen_ai.retrieval.query.text"))))
                .isTrue();
    }

    @Test
    void subscriptionKeepsOwnContextWithoutAnySpan() {
        assertSubscriberContext(Span.getInvalid());
    }

    @Test
    void subscriptionWithoutSpanNeverJoinsAnotherRequestsAssemblyTrace() {
        var parent = sdk.getTracer("test").spanBuilder("assembly").startSpan();
        try {
            assertSubscriberContext(parent);
        } finally {
            parent.end();
        }
    }

    private void assertSubscriberContext(Span assemblySpan) {
        ContextKey<String> key = ContextKey.named("subscriber-context");
        var caller =
                Context.root()
                        .with(assemblySpan)
                        .with(Baggage.builder().put("tenant", "assembly").build())
                        .with(key, "assembly");
        var subscriber =
                Context.root()
                        .with(Baggage.builder().put("tenant", "subscriber").build())
                        .with(key, "subscriber");
        io.reactivex.rxjava3.core.Single<List<KnowledgebaseEntry>> single;
        try (var ignored = caller.makeCurrent()) {
            single =
                    viking(
                                    () -> {
                                        assertThat(Baggage.current().getEntryValue("tenant"))
                                                .isEqualTo("subscriber");
                                        assertThat(Context.current().get(key))
                                                .isEqualTo("subscriber");
                                        return ok(HIT);
                                    })
                            .searchAsync("question");
        }
        try (var ignored = subscriber.makeCurrent()) {
            assertThat(single.blockingGet()).hasSize(1);
            assertThat(single.blockingGet()).hasSize(1);
            assertThat(Context.current()).isSameAs(subscriber);
        }
        assertThat(spans.get(1).getParentSpanId())
                .isEqualTo(Span.getInvalid().getSpanContext().getSpanId());
        assertThat(spans.get(1).getTraceId()).isNotEqualTo(spans.get(3).getTraceId());
    }

    @Test
    void subscriptionSpanOverridesAssemblySpan() {
        var tracer = sdk.getTracer("test");
        var assembly = tracer.spanBuilder("assembly").startSpan();
        io.reactivex.rxjava3.core.Single<List<KnowledgebaseEntry>> single;
        try (var ignored = assembly.makeCurrent()) {
            single = viking(() -> ok(HIT)).searchAsync("question");
        } finally {
            assembly.end();
        }
        var subscriber = tracer.spanBuilder("subscriber").startSpan();
        try (var ignored = subscriber.makeCurrent()) {
            single.blockingGet();
            assertThat(Span.current()).isSameAs(subscriber);
        } finally {
            subscriber.end();
        }
        assertThat(spans)
                .extracting(SpanData::getName)
                .containsExactly("assembly", CLIENT, "retrieval", "subscriber");
        assertThat(spans.get(2).getParentSpanId())
                .isEqualTo(subscriber.getSpanContext().getSpanId());
    }

    @Test
    void recordingFailuresDoNotAffectSearchOrSubsequentInitialization() throws Exception {
        GlobalOpenTelemetry.resetForTest();
        var kb = viking(() -> ok(HIT));
        assertThat(kb.search("question")).hasSize(1);
        var broken = org.mockito.Mockito.mock(io.opentelemetry.api.OpenTelemetry.class);
        org.mockito.Mockito.when(broken.getTracerProvider())
                .thenThrow(new IllegalStateException("tracing"));
        org.mockito.Mockito.when(broken.getMeterProvider())
                .thenThrow(new IllegalStateException("metrics"));
        GlobalOpenTelemetry.set(broken);
        assertThat(kb.search("question")).hasSize(1);
        assertThat(spans).isEmpty();
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(sdk);
        assertThat(kb.search("question")).hasSize(1);
        duration(CLIENT_DURATION, 1, null);
        duration(RETRIEVAL_DURATION, 1, null);
    }

    private static final class Reader implements MetricReader {
        CollectionRegistration registration;

        public void register(CollectionRegistration registration) {
            this.registration = registration;
        }

        public AggregationTemporality getAggregationTemporality(InstrumentType type) {
            return AggregationTemporality.CUMULATIVE;
        }

        public CompletableResultCode forceFlush() {
            return CompletableResultCode.ofSuccess();
        }

        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
