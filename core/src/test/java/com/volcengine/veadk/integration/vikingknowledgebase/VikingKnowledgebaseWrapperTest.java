package com.volcengine.veadk.integration.vikingknowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;

import com.volcengine.error.SdkError;
import com.volcengine.model.response.RawResponse;
import com.volcengine.veadk.utils.JSONUtil;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.ReadableSpan;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ClearEnvironmentVariable;
import org.mockito.Mockito;

class VikingKnowledgebaseWrapperTest {

    private VikingKnowledgebaseWrapper vikingKnowledgebaseWrapper;

    @BeforeEach
    void setUp() {
        vikingKnowledgebaseWrapper = Mockito.spy(new VikingKnowledgebaseWrapper("ak", "sk"));
    }

    @Test
    void isCollectionExists_true() throws Exception {
        byte[] data =
                JSONUtil.toJson(
                                Collections.singletonMap(
                                        "data", Collections.singletonMap("resource_id", "some-id")))
                        .getBytes();
        RawResponse mockResponse = new RawResponse(data, SdkError.SUCCESS.getNumber(), null);
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertTrue(vikingKnowledgebaseWrapper.isCollectionExists("test-collection"));
    }

    @Test
    void isCollectionExists_false() throws Exception {
        RawResponse mockResponse =
                new RawResponse(
                        null, SdkError.EHTTP.getNumber(), new Exception("collection not exist"));
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertFalse(vikingKnowledgebaseWrapper.isCollectionExists("test-collection"));
    }

    @Test
    void createCollection_true() throws Exception {
        byte[] data =
                JSONUtil.toJson(
                                Collections.singletonMap(
                                        "data", Collections.singletonMap("resource_id", "some-id")))
                        .getBytes();
        RawResponse mockResponse = new RawResponse(data, SdkError.SUCCESS.getNumber(), null);
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertTrue(vikingKnowledgebaseWrapper.createCollection("test-collection"));
    }

    @Test
    void createCollection_false() throws Exception {
        RawResponse mockResponse =
                new RawResponse(
                        null,
                        SdkError.EHTTP.getNumber(),
                        new Exception("collection already exist"));
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertFalse(vikingKnowledgebaseWrapper.createCollection("test-collection"));
    }

    @Test
    void addDoc_true() throws Exception {
        byte[] data =
                JSONUtil.toJson(
                                Collections.singletonMap(
                                        "data", Collections.singletonMap("doc_id", "some-doc-id")))
                        .getBytes();
        RawResponse mockResponse = new RawResponse(data, SdkError.SUCCESS.getNumber(), null);
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertTrue(vikingKnowledgebaseWrapper.addDoc("test-collection", "tos://some-url"));
    }

    @Test
    void addDoc_false() throws Exception {
        RawResponse mockResponse =
                new RawResponse(null, SdkError.EHTTP.getNumber(), new Exception("add doc failed"));
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        assertFalse(vikingKnowledgebaseWrapper.addDoc("test-collection", "tos://some-url"));
    }

    @Test
    void searchKnowledge_success() throws Exception {
        String responseData =
                "{\"data\":{\"result_list\":[{\"content\":\"test"
                    + " content\",\"doc_info\":{\"doc_meta\":\"[{\\\"field_name\\\":\\\"key\\\",\\\"field_value\\\":\\\"value\\\"}]\"}}]}}";
        RawResponse mockResponse =
                new RawResponse(responseData.getBytes(), SdkError.SUCCESS.getNumber(), null);
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        List<KnowledgebaseEntry> result =
                vikingKnowledgebaseWrapper.searchKnowledge(
                        "test-collection", "query", 1, new HashMap<>(), false, 0);
        assertEquals(1, result.size());
        assertEquals("test content", result.get(0).getContent());
        assertEquals("value", result.get(0).getMetadata().get("key"));
    }

    @Test
    void searchKnowledge_empty() throws Exception {
        RawResponse mockResponse =
                new RawResponse(null, SdkError.EHTTP.getNumber(), new Exception("search failed"));
        when(vikingKnowledgebaseWrapper.json(anyString(), isNull(), anyString()))
                .thenReturn(mockResponse);

        List<KnowledgebaseEntry> result =
                vikingKnowledgebaseWrapper.searchKnowledge(
                        "test-collection", "query", 1, new HashMap<>(), false, 0);
        assertTrue(result.isEmpty());
    }

    @Test
    void failedSearchReturnsIndependentEmptyResultsWithLegacyNoOpOperations() {
        var failed = new CapturingTransport(503, "");
        var wrapper = new VikingKnowledgebaseWrapper(null, null, "api-key", failed);
        var first = wrapper.searchKnowledge("fixture", "one", 2, null, true, 3);
        var second = wrapper.searchKnowledge("fixture", "two", 2, null, true, 3);

        assertNotSame(first, second);
        first.sort(null);
        assertFalse(first.removeIf(entry -> true));
        assertThrows(UnsupportedOperationException.class, () -> first.add(null));
    }

    @Test
    void signedSearchDecodesPointIdsAsUtf8() {
        String body =
                """
                {"data":{"result_list":[{"point_id":"文档一","content":"命中"}]}}
                """;
        var response = new RawResponse(body.getBytes(StandardCharsets.UTF_8), 0, null);
        Mockito.doReturn(response)
                .when(vikingKnowledgebaseWrapper)
                .json(anyString(), isNull(), anyString());

        var hits = vikingKnowledgebaseWrapper.searchKnowledge("fixture", "q", 2, null, true, 3);
        assertEquals("文档一", hits.get(0).getMetadata().get("id"));
        assertEquals("命中", hits.get(0).getContent());
    }

    @Test
    @ClearEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS")
    void signedSearchSkipsOnlyPointIdsWithMalformedUtf8() throws Exception {
        assertPointIds(false);
    }

    @Test
    @ClearEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS")
    void apiKeySearchSkipsOnlyPointIdsWithMalformedUtf8() throws Exception {
        assertPointIds(true);
    }

    private void assertPointIds(boolean apiKey) throws Exception {
        byte[] body =
                """
                {"data":{"result_list":[
                    {"point_id":"p!","content":"first","score":0},
                    {"point_id":"p?","content":"second"},
                    {"point_id":"p\uFFFD","content":"bad!"},
                    {"point_id":"p\\uFFFD"},
                    {"point_id":"p!","doc_info":{"doc_meta":"[{\\"field_name\\":\\"id\\",\\"field_value\\":\\"existing\\"}]"}}
                ]}}
                """
                        .getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < body.length; i++) {
            if (body[i] == '!') body[i] = (byte) 0xff;
            if (body[i] == '?') body[i] = (byte) 0x80;
        }
        var span = new AtomicReference<Span>();
        GlobalOpenTelemetry.resetForTest();
        try (var sdk = OpenTelemetrySdk.builder().buildAndRegisterGlobal()) {
            VikingKnowledgebaseWrapper wrapper;
            if (apiKey) {
                wrapper = apiKeyTransport(body, span, "application/json");
            } else {
                Mockito.doAnswer(
                                invocation -> {
                                    span.set(Span.current());
                                    return new RawResponse(body, 0, null);
                                })
                        .when(vikingKnowledgebaseWrapper)
                        .json(anyString(), isNull(), anyString());
                wrapper = vikingKnowledgebaseWrapper;
            }
            var hits = wrapper.searchKnowledge("fixture", "q", 5, null, true, 3);
            assertEquals(5, hits.size());
            assertEquals("first", hits.get(0).getContent());
            assertEquals("0", hits.get(0).getMetadata().get("score"));
            assertFalse(hits.get(0).getMetadata().containsKey("id"));
            assertFalse(hits.get(1).getMetadata().containsKey("id"));
            assertEquals("p\uFFFD", hits.get(2).getMetadata().get("id"));
            assertEquals("bad\uFFFD", hits.get(2).getContent());
            assertEquals("p\uFFFD", hits.get(3).getMetadata().get("id"));
            assertEquals("existing", hits.get(4).getMetadata().get("id"));
            var preview = clientPreview(span);
            assertEquals(5, preview.size());
            assertFalse(preview.get(0).has("point_id"));
            assertFalse(preview.get(1).has("point_id"));
            assertEquals("p\uFFFD", preview.get(2).path("point_id").textValue());
            assertEquals("p\uFFFD", preview.get(3).path("point_id").textValue());
            assertFalse(preview.get(4).has("point_id"));
        } finally {
            GlobalOpenTelemetry.resetForTest();
        }
    }

    @Test
    @ClearEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS")
    void asciiTransportSkipsOnlyCorruptPointIds() throws Exception {
        byte[] body =
                """
                {"data":{"result_list":[
                {"point_id":"p!","content":"first"},
                {"point_id":"p?","content":"second"},
                {"point_id":"p\\uFFFD","content":"escaped"},
                {"point_id":"p!","content":"original","doc_info":{"doc_meta":"[{\\"field_name\\":\\"id\\",\\"field_value\\":\\"existing\\"}]"}}
                ]}}
                """
                        .getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < body.length; i++) {
            if (body[i] == '!') body[i] = (byte) 0xff;
            if (body[i] == '?') body[i] = (byte) 0xfe;
        }
        var span = new AtomicReference<Span>();
        GlobalOpenTelemetry.resetForTest();
        try (var sdk = OpenTelemetrySdk.builder().buildAndRegisterGlobal()) {
            var wrapper = apiKeyTransport(body, span, "application/json; charset=US-ASCII");
            var hits = wrapper.searchKnowledge("fixture", "q", 4, null, true, 3);
            assertEquals(
                    List.of("first", "second", "escaped", "original"),
                    hits.stream().map(KnowledgebaseEntry::getContent).toList());
            assertFalse(hits.get(0).getMetadata().containsKey("id"));
            assertFalse(hits.get(1).getMetadata().containsKey("id"));
            assertEquals("p\uFFFD", hits.get(2).getMetadata().get("id"));
            assertEquals("existing", hits.get(3).getMetadata().get("id"));
            var preview = clientPreview(span);
            assertEquals(4, preview.size());
            assertFalse(preview.get(0).has("point_id"));
            assertFalse(preview.get(1).has("point_id"));
            assertEquals("p\uFFFD", preview.get(2).path("point_id").textValue());
            assertFalse(preview.get(3).has("point_id"));
        } finally {
            GlobalOpenTelemetry.resetForTest();
        }
    }

    private com.fasterxml.jackson.databind.JsonNode clientPreview(AtomicReference<Span> span)
            throws IOException {
        var key = AttributeKey.stringKey("veadk.knowledge.viking.response");
        return JSONUtil.parseJson(((ReadableSpan) span.get()).toSpanData().getAttributes().get(key))
                .path("result_list");
    }

    @Test
    @ClearEnvironmentVariable(key = "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS")
    void apiKeySearchStillHonorsDeclaredResponseCharset() throws Exception {
        byte[] body =
                """
                {"data":{"result_list":[{"content":"café","point_id":"résumé"}]}}
                """
                        .getBytes(StandardCharsets.ISO_8859_1);
        var span = new AtomicReference<Span>();
        GlobalOpenTelemetry.resetForTest();
        try (var sdk = OpenTelemetrySdk.builder().buildAndRegisterGlobal()) {
            var wrapper = apiKeyTransport(body, span, "application/json; charset=ISO-8859-1");
            var hit = wrapper.searchKnowledge("fixture", "q", 1, null, true, 3).get(0);
            assertEquals("café", hit.getContent());
            assertEquals("résumé", hit.getMetadata().get("id"));
            assertEquals("résumé", clientPreview(span).get(0).path("point_id").textValue());
        } finally {
            GlobalOpenTelemetry.resetForTest();
        }
    }

    // Feed bytes through the JDK body handler chosen by the real API key transport.
    private VikingKnowledgebaseWrapper apiKeyTransport(
            byte[] body, AtomicReference<Span> span, String contentType) throws Exception {
        var client = Mockito.mock(HttpClient.class);
        when(client.send(Mockito.any(HttpRequest.class), Mockito.any()))
                .thenAnswer(
                        invocation -> {
                            span.set(Span.current());
                            HttpResponse.BodyHandler<?> handler = invocation.getArgument(1);
                            var info = Mockito.mock(HttpResponse.ResponseInfo.class);
                            var headers =
                                    HttpHeaders.of(
                                            Collections.singletonMap(
                                                    "Content-Type", List.of(contentType)),
                                            (k, v) -> true);
                            when(info.headers()).thenReturn(headers);
                            var subscriber = handler.apply(info);
                            subscriber.onSubscribe(Mockito.mock(Flow.Subscription.class));
                            subscriber.onNext(List.of(ByteBuffer.wrap(body)));
                            subscriber.onComplete();
                            var response = Mockito.mock(HttpResponse.class);
                            when(response.statusCode()).thenReturn(200);
                            when(response.headers()).thenReturn(headers);
                            when(response.body())
                                    .thenReturn(subscriber.getBody().toCompletableFuture().join());
                            return response;
                        });
        try (var factory = Mockito.mockStatic(HttpClient.class)) {
            factory.when(HttpClient::newHttpClient).thenReturn(client);
            return new VikingKnowledgebaseWrapper(null, null, "api-key");
        }
    }

    @Test
    void searchKnowledge_withApiKey_postsBearerRequest() throws Exception {
        CapturingTransport transport =
                new CapturingTransport(
                        200,
                        "{\"data\":{\"result_list\":[{\"content\":\"api key content\","
                            + "\"doc_info\":{\"doc_meta\":\"[{\\\"field_name\\\":\\\"source\\\","
                            + "\\\"field_value\\\":\\\"unit\\\"}]\"}}]}}");
        VikingKnowledgebaseWrapper wrapper =
                new VikingKnowledgebaseWrapper(null, null, "api-key", transport);

        List<KnowledgebaseEntry> result =
                wrapper.searchKnowledge(
                        "test_collection",
                        "query",
                        2,
                        Collections.singletonMap("kind", "doc"),
                        true,
                        3);

        assertEquals(1, result.size());
        assertEquals("api key content", result.get(0).getContent());
        assertEquals("unit", result.get(0).getMetadata().get("source"));
        assertEquals(
                "https://api-knowledgebase.mlp.cn-beijing.volces.com/api/knowledge/collection/search_knowledge",
                transport.request.uri().toString());
        assertEquals(
                Optional.of("Bearer api-key"),
                transport.request.headers().firstValue("Authorization"));
        assertTrue(readBody(transport.request).contains("\"name\":\"test_collection\""));
        assertTrue(readBody(transport.request).contains("\"query\":\"query\""));
    }

    @Test
    void searchKnowledge_withApiKeyFailure_returnsEmptyList() {
        CapturingTransport transport =
                new CapturingTransport(401, "{\"message\":\"unauthorized\"}");
        VikingKnowledgebaseWrapper wrapper =
                new VikingKnowledgebaseWrapper(null, null, "api-key", transport);

        List<KnowledgebaseEntry> result =
                wrapper.searchKnowledge("test_collection", "query", 2, null, true, 3);

        assertTrue(result.isEmpty());
    }

    @Test
    void searchKnowledge_timeoutKeepsEmptyResultAndReportsClientError() {
        GlobalOpenTelemetry.resetForTest();
        try (var sdk = OpenTelemetrySdk.builder().buildAndRegisterGlobal()) {
            var client = new AtomicReference<Span>();
            var wrapper =
                    new VikingKnowledgebaseWrapper(
                            null,
                            null,
                            "api-key",
                            request -> {
                                client.set(Span.current());
                                throw new HttpTimeoutException("timed out");
                            });
            var result = wrapper.searchKnowledge("fixture", "question", 2, null, true, 3);
            assertTrue(result.isEmpty());
            result.sort(null);
            assertFalse(result.removeIf(entry -> true));
            var span = ((ReadableSpan) client.get()).toSpanData();
            assertTrue(span.hasEnded());
            assertEquals(
                    "HttpTimeoutException",
                    span.getAttributes().get(AttributeKey.stringKey("error.type")));
        } finally {
            GlobalOpenTelemetry.resetForTest();
        }
    }

    @Test
    void searchKnowledge_withApiKeyInterrupted_returnsEmptyListAndRestoresInterrupt() {
        VikingKnowledgebaseWrapper wrapper =
                new VikingKnowledgebaseWrapper(null, null, "api-key", new InterruptingTransport());

        try {
            List<KnowledgebaseEntry> result =
                    wrapper.searchKnowledge("test_collection", "query", 2, null, true, 3);

            assertTrue(result.isEmpty());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static String readBody(HttpRequest request) throws Exception {
        Optional<HttpRequest.BodyPublisher> publisher = request.bodyPublisher();
        if (publisher.isEmpty()) {
            return "";
        }
        BodyCaptureSubscriber subscriber = new BodyCaptureSubscriber();
        publisher.get().subscribe(subscriber);
        return subscriber.getBody();
    }

    private static class CapturingTransport
            implements VikingKnowledgebaseWrapper.VikingHttpTransport {
        private final int statusCode;
        private final String body;
        private HttpRequest request;

        private CapturingTransport(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }

        @Override
        public VikingKnowledgebaseWrapper.VikingHttpResponse send(HttpRequest request) {
            this.request = request;
            return new VikingKnowledgebaseWrapper.VikingHttpResponse(statusCode, body);
        }
    }

    private static class InterruptingTransport
            implements VikingKnowledgebaseWrapper.VikingHttpTransport {

        @Override
        public VikingKnowledgebaseWrapper.VikingHttpResponse send(HttpRequest request)
                throws InterruptedException {
            throw new InterruptedException("interrupted");
        }
    }

    private static class BodyCaptureSubscriber implements Flow.Subscriber<ByteBuffer> {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final CountDownLatch done = new CountDownLatch(1);
        private Throwable error;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ByteBuffer item) {
            byte[] bytes = new byte[item.remaining()];
            item.get(bytes);
            try {
                output.write(bytes);
            } catch (IOException e) {
                error = e;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
            done.countDown();
        }

        @Override
        public void onComplete() {
            done.countDown();
        }

        private String getBody() throws Exception {
            done.await(5, TimeUnit.SECONDS);
            if (error != null) {
                throw new IOException(error);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }
}
