package com.example.feiaiagent.rag;

import com.example.feiaiagent.rag.model.KnowledgeChunk;
import com.example.feiaiagent.rag.model.RetrievalResult;

import java.util.*;

/**
 * Reciprocal Rank Fusion (RRF) combiner for dense vector + sparse BM25 retrieval lists.
 * Formula: score(d) = w_v / (k + rank_v(d)) + w_b / (k + rank_b(d)).
 */
public final class RrfFusion {

    private RrfFusion() {}

    public static List<RetrievalResult> fuse(List<KnowledgeChunk> vectorRanked,
                                             List<KnowledgeChunk> bm25Ranked,
                                             int rrfK,
                                             double vectorWeight,
                                             double bm25Weight,
                                             int topK) {
        int effectiveK = Math.max(1, rrfK);
        Map<String, Candidate> candidates = new LinkedHashMap<>();

        for (int i = 0; i < vectorRanked.size(); i++) {
            KnowledgeChunk chunk = vectorRanked.get(i);
            int rank = i + 1;
            Candidate c = candidates.computeIfAbsent(chunk.chunkId(), id -> new Candidate(chunk));
            c.vectorRank = rank;
            c.score += vectorWeight / (effectiveK + rank);
        }

        for (int i = 0; i < bm25Ranked.size(); i++) {
            KnowledgeChunk chunk = bm25Ranked.get(i);
            int rank = i + 1;
            Candidate c = candidates.computeIfAbsent(chunk.chunkId(), id -> new Candidate(chunk));
            c.bm25Rank = rank;
            c.score += bm25Weight / (effectiveK + rank);
        }

        List<Candidate> sorted = candidates.values().stream()
                .sorted(Comparator.comparingDouble((Candidate c) -> c.score).reversed())
                .limit(Math.max(1, topK))
                .toList();

        List<RetrievalResult> results = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            Candidate c = sorted.get(i);
            List<String> channels = new ArrayList<>(2);
            if (c.vectorRank != null) channels.add("vector");
            if (c.bm25Rank != null) channels.add("bm25");
            String citation = String.format("[KB-%d][%s]", i + 1, c.chunk.citationLabel());
            results.add(new RetrievalResult(
                    c.chunk,
                    Math.round(c.score * 10000.0) / 10000.0,
                    c.vectorRank,
                    c.bm25Rank,
                    channels,
                    citation
            ));
        }
        return results;
    }

    private static final class Candidate {
        final KnowledgeChunk chunk;
        double score;
        Integer vectorRank;
        Integer bm25Rank;

        Candidate(KnowledgeChunk chunk) {
            this.chunk = chunk;
        }
    }
}
