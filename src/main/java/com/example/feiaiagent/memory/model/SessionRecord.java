package com.example.feiaiagent.memory.model;

import java.time.Instant;

public record SessionRecord(
        String sessionId,
        String title,
        String rollingSummary,
        int summaryMessageCount,
        long totalTokens,
        Instant createdAt,
        Instant updatedAt
) {
}
