/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;

/**
 * Participation of a dedicated Viking search probe in this context. Generic HTTP instrumentation
 * should neither set this key nor consult the suppression flag.
 */
public enum VikingKnowledgeProbe {
    /** The probe owns both client signals. */
    ACTIVE,
    /** The probe skips both signals when {@link #isSuppressed()} returns true. */
    SUPPORTS_LOCAL_SUPPRESSION;

    public static final ContextKey<VikingKnowledgeProbe> KEY =
            ContextKey.named("veadk-viking-knowledge-probe");
    static final ContextKey<Boolean> SUPPRESSED =
            ContextKey.named("veadk-viking-knowledge-suppressed");

    public static boolean isSuppressed() {
        return Boolean.TRUE.equals(Context.current().get(SUPPRESSED));
    }

    static VikingKnowledgeProbe current(Context context) {
        var probe = context.get(KEY);
        if (probe != null) return probe;
        try {
            String configured = System.getProperty("veadk.viking.knowledge.probe");
            if (configured == null || configured.isBlank()) return null;
            return valueOf(configured.trim());
        } catch (IllegalArgumentException | SecurityException unavailable) {
            // An unrecognized probe cannot safely yield a client measurement.
            return ACTIVE;
        }
    }
}
