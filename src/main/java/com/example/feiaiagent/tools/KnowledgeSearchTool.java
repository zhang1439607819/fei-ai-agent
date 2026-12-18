package com.example.feiaiagent.tools;

import com.example.feiaiagent.rag.KnowledgeBaseService;
import com.example.feiaiagent.rag.model.RetrievalResult;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Agentic RAG tool allowing the Agent to autonomously query the internal enterprise knowledge base
 * using Hybrid Search (pgvector + BM25 + RRF) and receive grounded citations.
 */
public class KnowledgeSearchTool {

    private final KnowledgeBaseService knowledgeBaseService;

    public KnowledgeSearchTool(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @Tool(description = "Search the internal enterprise knowledge base using Hybrid Search (Vector + BM25 + RRF fusion). "
            + "Use this first when answering questions about internal architecture specs, Java concurrency, RAG, Agent design, "
            + "Docker/Nginx/SSE deployment, or user-uploaded documents. Cite returned [KB-n] sources in your final answer.")
    public String searchKnowledgeBase(
            @ToolParam(description = "Search query in Chinese or English, including exact technical terms when applicable") String query,
            @ToolParam(description = "Optional category filter: architecture, ai-agent, devops, or all", required = false) String category,
            @ToolParam(description = "Number of top chunks to return (default 4, max 8)", required = false) Integer topK) {
        if (query == null || query.isBlank()) {
            return "Error: 查询词不能为空。";
        }
        int limit = (topK == null || topK <= 0) ? 4 : Math.min(topK, 8);
        List<RetrievalResult> results = knowledgeBaseService.search(
                query, category, limit, KnowledgeBaseService.SearchMode.HYBRID);

        if (results.isEmpty()) {
            return "知识库中未检索到与 \"" + query + "\" 高度相关的内容。如需外部实时资料，请改用 searchWeb 工具。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("企业知识库混合检索命中 ").append(results.size()).append(" 条片段（请使用 [KB-n] 标注来源）：\n\n");
        for (RetrievalResult result : results) {
            String channels = String.join("+", result.channels());
            sb.append(result.citation())
                    .append(" (rrfScore=").append(result.score())
                    .append(", channels=").append(channels).append(")\n")
                    .append(result.chunk().content().trim())
                    .append("\n\n");
        }
        return sb.toString().trim();
    }
}
