package com.example.feiaiagent.rag;

import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.rag.model.KnowledgeDocument;
import com.example.feiaiagent.rag.model.RetrievalResult;
import com.example.feiaiagent.tools.KnowledgeSearchTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Agentic RAG Hybrid Search (Vector + Okapi BM25 + RRF fusion),
 * SHA-256 deduplication, category filtering, automatic BM25 fallback,
 * and measures Recall@3 / MRR across exact-term and semantic queries.
 */
class HybridRetrievalBenchmarkTest {

    @Test
    void hybridRrfOutperformsSingleChannelAndSupportsFallback() throws Exception {
        AgentProperties props = new AgentProperties();
        props.getRag().setChunkSize(450);
        props.getRag().setChunkOverlap(60);

        MarkdownChunker chunker = new MarkdownChunker();
        Bm25Index bm25 = new Bm25Index();

        // Simulate a dense vector store that is strong on broad semantic paraphrases
        // but weak on exact parameter names like proxy_buffering or agentTaskExecutor.
        StubSemanticVectorStore vectorStore = new StubSemanticVectorStore();
        KnowledgeBaseService kb = new KnowledgeBaseService(props, chunker, bm25, vectorStore);

        String archDoc = Files.readString(Path.of("src/main/resources/knowledge/微服务高可用与容错架构规范.md"), StandardCharsets.UTF_8);
        String agentDoc = Files.readString(Path.of("src/main/resources/knowledge/AI_Agent_架构与上下文工程指南.md"), StandardCharsets.UTF_8);
        String devopsDoc = Files.readString(Path.of("src/main/resources/knowledge/云原生部署与SSE流式网关运维手册.md"), StandardCharsets.UTF_8);

        KnowledgeDocument d1 = kb.ingestDocument("微服务高可用与容错架构规范", "architecture", archDoc, "test");
        KnowledgeDocument d2 = kb.ingestDocument("AI_Agent_架构与上下文工程指南", "ai-agent", agentDoc, "test");
        KnowledgeDocument d3 = kb.ingestDocument("云原生部署与SSE流式网关运维手册", "devops", devopsDoc, "test");

        // 1. SHA-256 deduplication must return identical docId without duplicating chunks
        int chunksBeforeDup = kb.totalChunkCount();
        KnowledgeDocument dup = kb.ingestDocument("微服务高可用与容错架构规范-副本", "architecture", archDoc, "test");
        assertEquals(d1.docId(), dup.docId());
        assertEquals(chunksBeforeDup, kb.totalChunkCount());
        assertTrue(d1.chunkCount() >= 3 && d2.chunkCount() >= 3 && d3.chunkCount() >= 3);

        // 2. Benchmark 6 queries mixing exact technical identifiers + semantic paraphrases
        record EvalCase(String query, String expectedKeyword) {}
        List<EvalCase> evalCases = List.of(
                new EvalCase("proxy_buffering off 为什么必须关闭缓冲", "proxy_buffering"),
                new EvalCase("agentTaskExecutor 核心线程数和队列容量", "agentTaskExecutor"),
                new EvalCase("RRF 倒数排名融合公式平滑常数 k=60", "RRF"),
                new EvalCase("长对话历史超窗怎么压缩节省费用", "Rolling Summary"),
                new EvalCase("如何防止多实例取消请求落到不同后端节点", "agent:cancel"),
                new EvalCase("避免文件下载路径穿越的安全校验方法", "normalize")
        );

        int vectorHits = 0;
        int bm25Hits = 0;
        int hybridHits = 0;
        double hybridMrr = 0.0;

        for (EvalCase ec : evalCases) {
            List<RetrievalResult> vRes = kb.search(ec.query(), "all", 3, KnowledgeBaseService.SearchMode.VECTOR);
            List<RetrievalResult> bRes = kb.search(ec.query(), "all", 3, KnowledgeBaseService.SearchMode.BM25);
            List<RetrievalResult> hRes = kb.search(ec.query(), "all", 3, KnowledgeBaseService.SearchMode.HYBRID);

            if (containsKeyword(vRes, ec.expectedKeyword())) vectorHits++;
            if (containsKeyword(bRes, ec.expectedKeyword())) bm25Hits++;
            int rank = findRank(hRes, ec.expectedKeyword());
            if (rank > 0) {
                hybridHits++;
                hybridMrr += 1.0 / rank;
            }
        }
        hybridMrr /= evalCases.size();

        System.out.printf("RAG BENCHMARK -> Vector Recall@3: %d/%d, BM25 Recall@3: %d/%d, Hybrid(RRF) Recall@3: %d/%d, Hybrid MRR@3: %.3f%n",
                vectorHits, evalCases.size(), bm25Hits, evalCases.size(), hybridHits, evalCases.size(), hybridMrr);

        assertEquals(evalCases.size(), hybridHits, "Hybrid RRF should hit all benchmark queries in Top-3");
        assertTrue(hybridHits >= vectorHits, "Hybrid Recall@3 must meet or exceed vector-only");
        assertTrue(hybridMrr >= 0.80, "Hybrid MRR@3 should be >= 0.80, actual=" + hybridMrr);

        // 3. Category metadata filter
        List<RetrievalResult> devopsOnly = kb.search("Redis", "devops", 5, KnowledgeBaseService.SearchMode.HYBRID);
        assertFalse(devopsOnly.isEmpty());
        assertTrue(devopsOnly.stream().allMatch(r -> "devops".equals(r.chunk().category())));

        // 4. Agentic RAG tool returns [KB-n] citations
        KnowledgeSearchTool tool = new KnowledgeSearchTool(kb);
        String toolOut = tool.searchKnowledgeBase("proxy_buffering off SSE", "all", 3);
        assertTrue(toolOut.contains("[KB-1]"));
        assertTrue(toolOut.contains("proxy_buffering"));

        // 5. Graceful degradation when VectorStore throws an exception
        vectorStore.failSearches = true;
        List<RetrievalResult> degraded = kb.search("agentTaskExecutor", "all", 3, KnowledgeBaseService.SearchMode.HYBRID);
        assertFalse(degraded.isEmpty(), "Must degrade cleanly to BM25 when VectorStore fails");
        assertTrue(degraded.get(0).channels().contains("bm25"));
    }

    private boolean containsKeyword(List<RetrievalResult> results, String keyword) {
        return findRank(results, keyword) > 0;
    }

    private int findRank(List<RetrievalResult> results, String keyword) {
        String lower = keyword.toLowerCase(Locale.ROOT);
        for (int i = 0; i < results.size(); i++) {
            String hay = (results.get(i).chunk().sectionTitle() + " " + results.get(i).chunk().content()).toLowerCase(Locale.ROOT);
            if (hay.contains(lower)) return i + 1;
        }
        return -1;
    }

    /**
     * Deterministic semantic vector store stub: scores broad conceptual Chinese phrases
     * (simulating dense embeddings) while ignoring exact ASCII identifiers.
     */
    private static final class StubSemanticVectorStore implements VectorStore {
        final List<Document> docs = new ArrayList<>();
        boolean failSearches = false;

        @Override
        public void add(List<Document> documents) {
            docs.addAll(documents);
        }

        @Override
        public void delete(List<String> idList) {
            docs.removeIf(d -> idList.contains(d.getId()));
        }

        @Override
        public void delete(Filter.Expression filterExpression) {
            // no-op for stub
        }

        @Override
        public List<Document> similaritySearch(SearchRequest request) {
            if (failSearches) throw new IllegalStateException("pgvector connection refused");
            String q = request.getQuery();
            // Simulate semantic embedding matching broad Chinese concepts only
            List<String> concepts = List.of("压缩", "摘要", "多实例", "取消", "安全", "路径", "线程池", "流式");
            return docs.stream()
                    .sorted((a, b) -> Integer.compare(scoreSemantic(b.getText(), q, concepts), scoreSemantic(a.getText(), q, concepts)))
                    .filter(d -> scoreSemantic(d.getText(), q, concepts) > 0)
                    .limit(request.getTopK())
                    .toList();
        }

        private int scoreSemantic(String text, String query, List<String> concepts) {
            int s = 0;
            for (String c : concepts) {
                if (query.contains(c) && text.contains(c)) s += 2;
            }
            return s;
        }
    }
}
