/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase.backends.opensearch;

import com.volcengine.veadk.knowledgebase.KnowledgebaseEntry;
import dev.langchain4j.data.embedding.Embedding;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.mockito.Mockito;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;

/** Exercise the real SDK result builder with a local OpenSearch response. */
public final class OpensearchResultsFixture {
    private OpensearchResultsFixture() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static List<KnowledgebaseEntry> search(int size) throws IOException {
        var client = Mockito.mock(OpenSearchClient.class);
        SearchResponse<Map> response =
                Mockito.mock(SearchResponse.class, Mockito.RETURNS_DEEP_STUBS);
        Hit<Map> hit = Mockito.mock(Hit.class);
        Mockito.when(hit.source()).thenReturn(Map.of("text", "opensearch-hit"));
        Mockito.when(response.hits().hits()).thenReturn(Collections.nCopies(size, hit));
        Mockito.doReturn(response)
                .when(client)
                .search(Mockito.any(java.util.function.Function.class), Mockito.eq(Map.class));
        return new OpensearchSdkVectorStore(client)
                .search("offline", Embedding.from(new float[] {1}), size);
    }
}
