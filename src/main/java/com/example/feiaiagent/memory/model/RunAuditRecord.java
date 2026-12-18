package com.example.feiaiagent.memory.model;

import java.time.Instant;

public record RunAuditRecord(
        String runId,
        String sessionId,
        String userPrompt,
        String status,
        String planJson,
        int stepCount,
        int toolCallCount,
        int savedTokens,
        long latencyMs,
        String errorMessage,
        Instant createdAt,
        Instant finishedAt
) {
}
