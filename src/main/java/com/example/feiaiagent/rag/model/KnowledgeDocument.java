package com.example.feiaiagent.rag.model;

import java.time.Instant;

/**
 * Metadata record for an ingested knowledge base document.
 */
public record KnowledgeDocument(
        String docId,
        String title,
        String category,
        String source,
        String contentHash,
        int chunkCount,
        int charCount,
        Instant createdAt
) {
}
