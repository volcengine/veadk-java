/**
 * Copyright (c) 2025 Beijing Volcano Engine Technology Co., Ltd. and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.volcengine.veadk.integration.vikingknowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.volcengine.error.SdkError;
import com.volcengine.helper.Const;
import com.volcengine.model.ApiInfo;
import com.volcengine.model.Credentials;
import com.volcengine.model.ServiceInfo;
import com.volcengine.model.response.RawResponse;
import com.volcengine.service.BaseServiceImpl;
import com.volcengine.veadk.knowledgebase.KnowledgeTelemetry;
import com.volcengine.veadk.utils.EnvUtil;
import com.volcengine.veadk.utils.JSONUtil;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.Header;
import org.apache.http.ParseException;
import org.apache.http.entity.ContentType;
import org.apache.http.message.BasicHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class VikingKnowledgebaseWrapper extends BaseServiceImpl {

    private static final Logger log = LoggerFactory.getLogger(VikingKnowledgebaseWrapper.class);
    private static final String BASE_URL = "https://api-knowledgebase.mlp.cn-beijing.volces.com";
    private static final String SEARCH_KNOWLEDGE_PATH =
            "/api/knowledge/collection/search_knowledge";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

    private final String apiKey;
    private final VikingHttpTransport transport;

    private static ServiceInfo SERVICE_INFO =
            new ServiceInfo(
                    new HashMap<String, Object>() {
                        {
                            put(Const.CONNECTION_TIMEOUT, 5000);
                            put(Const.SOCKET_TIMEOUT, 5000);
                            put(Const.Host, "api-knowledgebase.mlp.cn-beijing.volces.com");
                            put(
                                    Const.Header,
                                    new ArrayList<Header>() {
                                        {
                                            add(new BasicHeader("Accept", "application/json"));
                                        }
                                    });
                            put(Const.Credentials, new Credentials("cn-beijing", "air"));
                        }
                    });

    private static Map<String, ApiInfo> API_INFO_LIST =
            new HashMap<String, ApiInfo>() {
                {
                    put(
                            "GetCollection",
                            new ApiInfo(
                                    new HashMap<String, Object>() {
                                        {
                                            put(Const.Method, "POST");
                                            put(Const.Path, "/api/knowledge/collection/info");
                                            put(
                                                    Const.Header,
                                                    Arrays.asList(
                                                            new BasicHeader(
                                                                    "Accept", "application/json"),
                                                            new BasicHeader(
                                                                    "Content-Type",
                                                                    "application/json")));
                                        }
                                    }));
                    put(
                            "CreateCollection",
                            new ApiInfo(
                                    new HashMap<String, Object>() {
                                        {
                                            put(Const.Method, "POST");
                                            put(Const.Path, "/api/knowledge/collection/create");
                                            put(
                                                    Const.Header,
                                                    Arrays.asList(
                                                            new BasicHeader(
                                                                    "Accept", "application/json"),
                                                            new BasicHeader(
                                                                    "Content-Type",
                                                                    "application/json")));
                                        }
                                    }));
                    put(
                            "AddDoc",
                            new ApiInfo(
                                    new HashMap<String, Object>() {
                                        {
                                            put(Const.Method, "POST");
                                            put(Const.Path, "/api/knowledge/doc/add");
                                            put(
                                                    Const.Header,
                                                    Arrays.asList(
                                                            new BasicHeader(
                                                                    "Accept", "application/json"),
                                                            new BasicHeader(
                                                                    "Content-Type",
                                                                    "application/json")));
                                        }
                                    }));
                    put(
                            "SearchKnowledge",
                            new ApiInfo(
                                    new HashMap<String, Object>() {
                                        {
                                            put(Const.Method, "POST");
                                            put(
                                                    Const.Path,
                                                    "/api/knowledge/collection/search_knowledge");
                                            put(
                                                    Const.Header,
                                                    Arrays.asList(
                                                            new BasicHeader(
                                                                    "Accept", "application/json"),
                                                            new BasicHeader(
                                                                    "Content-Type",
                                                                    "application/json")));
                                        }
                                    }));
                }
            };

    public VikingKnowledgebaseWrapper(String accessKey, String secretKey) {
        this(accessKey, secretKey, null);
    }

    public VikingKnowledgebaseWrapper(String accessKey, String secretKey, String apiKey) {
        this(accessKey, secretKey, apiKey, new JdkVikingHttpTransport());
    }

    VikingKnowledgebaseWrapper(
            String accessKey, String secretKey, String apiKey, VikingHttpTransport transport) {
        super(SERVICE_INFO, API_INFO_LIST);
        if (StringUtils.isNotBlank(accessKey)) {
            setAccessKey(accessKey);
        }
        if (StringUtils.isNotBlank(secretKey)) {
            setSecretKey(secretKey);
        }
        this.apiKey = EnvUtil.sanitizeApiKey(apiKey);
        this.transport = transport;
    }

    public boolean isCollectionExists(String collectionName) {
        try {
            Map<String, String> body = new HashMap<>();
            body.put("name", collectionName);
            String bodyStr = JSONUtil.toJson(body);
            RawResponse response = json("GetCollection", null, bodyStr);
            if (response.getCode() != SdkError.SUCCESS.getNumber()) {
                // java.lang.Exception: {"code":1000005,"message":"collection not
                // exist","request_id":"02176500905802200000000000000000000ffffac130a31e8d8af"}
                log.error(
                        "GetCollection request:{}, raw response:{}",
                        bodyStr,
                        response.getException().getMessage());
                return false;
            }

            log.debug(
                    "GetCollection request:{}, raw response:{}",
                    bodyStr,
                    JSONUtil.parseJson(response.getData()));

            JsonNode rootNode = JSONUtil.parseJson(response.getData());
            JsonNode resourceId = rootNode.path("data").path("resource_id");
            return !resourceId.isMissingNode() && !resourceId.isNull();
        } catch (IOException e) {
            log.error("isCollectionExists failed, collectionName:" + collectionName, e);
            return false;
        }
    }

    public boolean createCollection(String collectionName) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("name", collectionName);
            body.put("description", "Created by Volcengine Agent Development Kit VeADK");

            String bodyStr = JSONUtil.toJson(body);
            RawResponse response = json("CreateCollection", null, bodyStr);
            if (response.getCode() != SdkError.SUCCESS.getNumber()) {
                log.error(
                        "CreateCollection request:{}, raw response:{}",
                        bodyStr,
                        response.getException());
                return false;
            }

            log.debug(
                    "CreateCollection request:{}, raw response:{}",
                    bodyStr,
                    JSONUtil.parseJson(response.getData()));

            JsonNode rootNode = JSONUtil.parseJson(response.getData());
            JsonNode resourceId = rootNode.path("data").path("resource_id");
            return !resourceId.isMissingNode() && !resourceId.isNull();
        } catch (IOException e) {
            log.error("createCollection failed, collectionName:" + collectionName, e);
            return false;
        }
    }

    public boolean addDoc(String collectionName, String tosUrl) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("collection_name", collectionName);
            body.put("add_type", "tos");
            body.put("tos_path", tosUrl);

            String bodyStr = JSONUtil.toJson(body);
            RawResponse response = json("AddDoc", null, bodyStr);

            if (response.getCode() != SdkError.SUCCESS.getNumber()) {
                log.error("AddDoc request:{}, raw response:{}", bodyStr, response.getException());
                return false;
            }
            log.debug(
                    "AddDoc request:{}, raw response:{}",
                    bodyStr,
                    JSONUtil.parseJson(response.getData()));

            JsonNode rootNode = JSONUtil.parseJson(response.getData());
            JsonNode docId = rootNode.path("data").path("doc_id");

            return !docId.isMissingNode() && !docId.isNull();
        } catch (IOException e) {
            log.error("addDoc failed", e);
            return false;
        }
    }

    public List<KnowledgebaseEntry> searchKnowledge(
            String collectionName,
            String query,
            int topK,
            Map<String, String> metadata,
            boolean rerank,
            int chunkDiffusionCount) {
        var observation = KnowledgeTelemetry.viking(collectionName, query, topK);
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("name", collectionName);
            body.put("query", query);
            body.put("limit", topK);

            if (metadata != null && !metadata.isEmpty()) {
                Map<String, Object> queryParam = new HashMap<>();
                queryParam.put("op", "and");
                List<Map<String, Object>> conds = new ArrayList<>();
                for (Map.Entry<String, String> entry : metadata.entrySet()) {
                    Map<String, Object> cond = new HashMap<>();
                    cond.put("op", "must");
                    cond.put("field", entry.getKey());
                    cond.put("conds", Collections.singletonList(entry.getValue()));
                    conds.add(cond);
                }
                queryParam.put("conds", conds);
                body.put("query_param", queryParam);
            }

            Map<String, Object> postProcessing = new HashMap<>();
            postProcessing.put("rerank_switch", rerank);
            postProcessing.put("chunk_diffusion_count", chunkDiffusionCount);
            body.put("post_processing", postProcessing);

            String bodyStr = JSONUtil.toJson(body);
            VikingHttpResponse response =
                    StringUtils.isNotBlank(apiKey)
                            ? postWithApiKey(SEARCH_KNOWLEDGE_PATH, bodyStr)
                            : postWithAkSk("SearchKnowledge", bodyStr);

            if (!response.isSuccess()) {
                log.warn(
                        "SearchKnowledge failed, path:{}, status:{}",
                        SEARCH_KNOWLEDGE_PATH,
                        response.statusCode());
                int status = response.statusCode();
                observation.failed(
                        status >= 400 && status < 600
                                ? Integer.toString(status)
                                : "VikingSdkError");
                // A distinct empty array-backed list keeps sort and removeIf as no-ops while
                // preserving each failed request's identity for the enclosing retrieval.
                return observation.outcome(Arrays.asList());
            }

            JsonNode rootNode = response.parseBody();
            JsonNode code = rootNode.path("code");
            if ((code.isNumber() && code.doubleValue() != 0)
                    || (code.isTextual() && !"0".equals(code.textValue()))) {
                // Preserve the SDK's result while attributing a rejected business request.
                observation.failed("VikingBusinessError");
            }
            JsonNode data = rootNode.path("data");
            JsonNode resultList = data.path("result_list");

            // Jackson returns a missing node for an empty body. Preserve the empty list for
            // callers, but do not report malformed responses as successful zero-hit searches.
            if (!rootNode.isObject()
                    || (!data.isMissingNode() && !data.isObject())
                    || (!resultList.isMissingNode()
                            && !resultList.isNull()
                            && !resultList.isArray())) {
                observation.failed("VikingInvalidResponse");
            }
            List<KnowledgebaseEntry> entries = KnowledgeTelemetry.mutableResults();
            if (resultList.isArray()) {
                for (JsonNode result : resultList) {
                    if (!result.isObject()) observation.failed("VikingInvalidResponse");
                    String content = result.path("content").asText("");
                    JsonNode docMetaRawStr = result.path("doc_info").path("doc_meta");
                    Map<String, String> entryMetadata = new HashMap<>();
                    if (!docMetaRawStr.isMissingNode()
                            && !docMetaRawStr.isNull()
                            && docMetaRawStr.isTextual()) {
                        JsonNode docMetaList = JSONUtil.parseJson(docMetaRawStr.asText());
                        if (docMetaList.isArray()) {
                            for (JsonNode meta : docMetaList) {
                                String fieldName = meta.path("field_name").asText();
                                String fieldValue = meta.path("field_value").asText();
                                entryMetadata.put(fieldName, fieldValue);
                            }
                        }
                    }
                    String pointId = result.path("point_id").textValue();
                    if (pointId != null
                            && !pointId.isBlank()
                            && StandardCharsets.UTF_8.newEncoder().canEncode(pointId)) {
                        entryMetadata.putIfAbsent("id", pointId);
                    }
                    JsonNode score = result.path("score");
                    if (score.isNumber() && Double.isFinite(score.doubleValue())) {
                        entryMetadata.putIfAbsent("score", score.asText());
                    }
                    entries.add(observation.hit(new KnowledgebaseEntry(content, entryMetadata)));
                }
            }
            observation.response(resultList);
            return observation.outcome(entries);
        } catch (IOException e) {
            log.error("searchKnowledge failed", e);
            observation.failed(e.getClass().getSimpleName());
            return observation.outcome(Arrays.asList());
        } catch (RuntimeException | Error e) {
            observation.failed(e.getClass().getSimpleName());
            throw e;
        } finally {
            observation.close();
        }
    }

    private VikingHttpResponse postWithAkSk(String action, String bodyStr) throws IOException {
        RawResponse response = json(action, null, bodyStr);
        byte[] data = response.getData();
        int status = response.getCode();
        if (status != SdkError.SUCCESS.getNumber() && response.getHttpCode() >= 400)
            status = response.getHttpCode();
        return new VikingHttpResponse(status, data, StandardCharsets.UTF_8);
    }

    private VikingHttpResponse postWithApiKey(String path, String bodyStr) throws IOException {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(BASE_URL + path))
                        .timeout(HTTP_TIMEOUT)
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(bodyStr))
                        .build();
        try {
            return transport.send(request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while calling Viking KnowledgeBase API.", e);
        }
    }

    interface VikingHttpTransport {
        VikingHttpResponse send(HttpRequest request) throws IOException, InterruptedException;
    }

    static class VikingHttpResponse {
        private final int statusCode;
        private final String body;
        private final byte[] rawBody;
        private final Charset charset;

        VikingHttpResponse(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
            this.rawBody = null;
            this.charset = StandardCharsets.UTF_8;
        }

        private VikingHttpResponse(int statusCode, byte[] data, Charset charset) {
            this.statusCode = statusCode;
            this.body = data == null ? "" : new String(data, charset);
            this.rawBody = data;
            this.charset = charset;
        }

        boolean isSuccess() {
            return statusCode == SdkError.SUCCESS.getNumber()
                    || (statusCode >= 200 && statusCode < 300);
        }

        int statusCode() {
            return statusCode;
        }

        String body() {
            return body;
        }

        JsonNode parseBody() throws IOException {
            JsonNode root = JSONUtil.parseJson(body());
            JsonNode hits = root.path("data").path("result_list");
            if (rawBody == null || !hits.isArray() || body.indexOf('\uFFFD') < 0) return root;

            // A literal U+FFFD is a valid ID character. Only an ID whose decoded value
            // changes with the decoder's replacement character contains malformed bytes.
            String alternate =
                    charset.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPLACE)
                            .onUnmappableCharacter(CodingErrorAction.REPLACE)
                            .replaceWith("\uFFFC")
                            .decode(ByteBuffer.wrap(rawBody))
                            .toString();
            if (body.equals(alternate)) return root;
            JsonNode check = JSONUtil.parseJson(alternate).path("data").path("result_list");
            for (int i = 0; i < hits.size(); i++) {
                if (hits.get(i) instanceof ObjectNode hit
                        && hit.path("point_id").isTextual()
                        && !hit.path("point_id").equals(check.path(i).path("point_id"))) {
                    hit.remove("point_id");
                }
            }
            return root;
        }
    }

    private static class JdkVikingHttpTransport implements VikingHttpTransport {
        private final HttpClient httpClient;

        JdkVikingHttpTransport() {
            this.httpClient = HttpClient.newHttpClient();
        }

        @Override
        public VikingHttpResponse send(HttpRequest request)
                throws IOException, InterruptedException {
            var response = httpClient.send(request, BodyHandlers.ofByteArray());
            // Keep the declared charset behavior of BodyHandlers.ofString() while retaining
            // the original bytes for point ID validation with the same decoder.
            Charset charset;
            try {
                charset =
                        response.headers()
                                .firstValue("Content-Type")
                                .map(ContentType::parse)
                                .map(ContentType::getCharset)
                                .orElse(StandardCharsets.UTF_8);
            } catch (ParseException | IllegalArgumentException ignored) {
                charset = StandardCharsets.UTF_8;
            }
            return new VikingHttpResponse(response.statusCode(), response.body(), charset);
        }
    }
}
