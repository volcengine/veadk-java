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
package com.volcengine.veadk.knowledgebase;

import java.lang.ref.WeakReference;
import java.util.Map;

public class KnowledgebaseEntry {
    private String content;
    private Map<String, String> metadata;

    // Per-hit provenance survives filtering and DTO conversion, outside user data.
    transient volatile FailureTracker.Outcome retrievalOrigin;
    // A converted hit can prove membership in a reorder while its source exists.
    transient WeakReference<Object> convertedFrom;

    public KnowledgebaseEntry(String content, Map<String, String> metadata) {
        this.content = content;
        this.metadata = metadata;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Map<String, String> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, String> metadata) {
        this.metadata = metadata;
    }

    @Override
    public String toString() {
        return "KnowledgebaseEntry{"
                + "content='"
                + content
                + '\''
                + ", metadata="
                + metadata
                + '}';
    }
}
