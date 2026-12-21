/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.volcengine.veadk.utils.JSONUtil;
import io.opentelemetry.api.trace.Span;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class KnowledgePreview {
    private static final int MAX_TEXT = 1024;
    private static final int MAX_HITS = 20;
    private static final int MAX_ID = 256;

    private KnowledgePreview() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getenv("OBSERVABILITY_OPENTELEMETRY_TRACE_CONTENT"))
                && Boolean.parseBoolean(
                        System.getenv()
                                .getOrDefault("ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", "true"));
    }

    static void retrieval(Span span, String query, List<KnowledgebaseEntry> entries) {
        if (query != null)
            span.setAttribute("gen_ai.retrieval.query.text", preview(query, MAX_TEXT));
        int remaining = MAX_TEXT;
        List<Map<String, Object>> documents = new ArrayList<>();
        for (int i = 0; i < Math.min(entries.size(), MAX_HITS); i++) {
            var entry = entries.get(i);
            Map<String, Object> doc = new LinkedHashMap<>();
            if (entry != null) {
                var metadata = entry.getMetadata();
                if (metadata != null) {
                    id(doc, "id", metadata.get("id"));
                    String score = metadata.get("score");
                    if (score != null && score.length() <= MAX_ID) {
                        try {
                            var number = new java.math.BigDecimal(score);
                            if (Double.isFinite(number.doubleValue())) doc.put("score", number);
                        } catch (NumberFormatException ignored) {
                            // Keep user metadata intact even when its score is nonnumeric.
                        }
                    }
                }
                if (remaining > 0 && entry.getContent() != null && !entry.getContent().isEmpty()) {
                    String content = preview(entry.getContent(), remaining);
                    remaining -= content.codePointCount(0, content.length());
                    doc.put("content", content);
                }
            }
            documents.add(doc);
        }
        span.setAttribute("gen_ai.retrieval.documents", JSONUtil.toJson(documents));
    }

    static void viking(Span span, String query, int topK, JsonNode hits) {
        Map<String, Object> request = new LinkedHashMap<>();
        if (query != null) request.put("query", preview(query, MAX_TEXT));
        if (topK > 0) request.put("limit", topK);
        span.setAttribute("veadk.knowledge.viking.request", JSONUtil.toJson(request));
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (int i = 0; hits.isArray() && i < Math.min(MAX_HITS, hits.size()); i++) {
            var hit = hits.get(i);
            if (!hit.isObject()) continue;
            Map<String, Object> doc = new LinkedHashMap<>();
            id(doc, "point_id", hit.path("point_id").textValue());
            id(doc, "doc_id", hit.path("doc_info").path("doc_id").textValue());
            var chunk = hit.path("chunk_id");
            if (chunk.isIntegralNumber() && chunk.canConvertToLong())
                doc.put("chunk_id", chunk.longValue());
            else id(doc, "chunk_id", chunk.textValue());
            for (String key : List.of("score", "rerank_score")) {
                var score = hit.path(key);
                if (score.isNumber() && Double.isFinite(score.doubleValue()))
                    doc.put(key, score.numberValue());
            }
            summaries.add(doc);
        }
        span.setAttribute(
                "veadk.knowledge.viking.response",
                JSONUtil.toJson(Map.of("result_list", summaries)));
    }

    private static void id(Map<String, Object> doc, String key, String value) {
        if (value != null
                && value.length() <= MAX_ID * 2
                && value.codePointCount(0, value.length()) <= MAX_ID
                && !value.isBlank()
                && StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            doc.put(key, value);
        }
    }

    private static String preview(String value, int limit) {
        StringBuilder text = new StringBuilder(Math.min(value.length(), limit));
        int offset = 0;
        for (int i = 0; i < limit && offset < value.length(); i++) {
            int cp = value.codePointAt(offset);
            // Replace only unpaired UTF-16 surrogates. A pair is one full code point.
            text.appendCodePoint(
                    cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE ? 0xfffd : cp);
            offset += Character.charCount(cp);
        }
        return text.toString();
    }
}
