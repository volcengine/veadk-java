/** Copyright (c) 2026 Beijing Volcano Engine Technology Co., Ltd. */
package com.volcengine.veadk.knowledgebase;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

/** Read the historical batch independently of the current retrieval's classification. */
public final class ToolSnapshotFixture {
    private ToolSnapshotFixture() {}

    public static Object savedSuccess(List<?> copy) throws ReflectiveOperationException {
        return savedSuccess(FailureTracker.VIKING, copy);
    }

    static Object savedSuccess(FailureTracker tracker, List<?> copy)
            throws ReflectiveOperationException {
        var method = FailureTracker.class.getDeclaredMethod("batchOrigin", List.class);
        method.setAccessible(true);
        var record = method.invoke(tracker, copy);
        assertEquals(FailureTracker.Outcome.success(copy.size()), record);
        return record;
    }
}
