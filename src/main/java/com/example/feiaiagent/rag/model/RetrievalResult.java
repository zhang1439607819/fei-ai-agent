package com.example.feiaiagent.rag.model;

import java.util.List;

/**
 * Unified retrieval result carrying RRF / channel scores and citation provenance.
 */
public record RetrievalResult(
        KnowledgeChunk chunk,
        double score,
        Integer vectorRank,
        Integer bm25Rank,
        List<String> channels,
        String citation
) {
}
