package com.example.feiaiagent.memory.model;

import java.time.Instant;

public record StoredMessage(
        long id,
        String sessionId,
        String runId,
        String role,
        String content,
        int estimatedTokens,
        Instant createdAt
) {
}
