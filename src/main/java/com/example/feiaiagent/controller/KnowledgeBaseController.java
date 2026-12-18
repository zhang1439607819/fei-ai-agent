package com.example.feiaiagent.controller;

import com.example.feiaiagent.rag.KnowledgeBaseService;
import com.example.feiaiagent.rag.model.KnowledgeDocument;
import com.example.feiaiagent.rag.model.RetrievalResult;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Enterprise Knowledge Base management & Hybrid Search (Vector + BM25 + RRF) inspection API.
 */
@RestController
@RequestMapping("/kb")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    public record IngestRequest(String title, String category, String content, String source) {}

    @GetMapping("/documents")
    public Map<String, Object> listDocuments() {
        List<KnowledgeDocument> docs = knowledgeBaseService.listDocuments();
        return Map.of(
                "totalDocuments", docs.size(),
                "totalChunks", knowledgeBaseService.totalChunkCount(),
                "documents", docs
        );
    }

    @PostMapping("/documents")
    public ResponseEntity<?> ingestDocument(@RequestBody IngestRequest request) {
        if (request == null || request.title() == null || request.title().isBlank()
                || request.content() == null || request.content().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "title 和 content 不能为空"));
        }
        KnowledgeDocument doc = knowledgeBaseService.ingestDocument(
                request.title(),
                request.category(),
                request.content(),
                request.source() == null ? "api-upload" : request.source()
        );
        return ResponseEntity.ok(doc);
    }

    @DeleteMapping("/documents/{docId}")
    public ResponseEntity<Map<String, Object>> deleteDocument(@PathVariable String docId) {
        boolean deleted = knowledgeBaseService.deleteDocument(docId);
        return ResponseEntity.ok(Map.of("docId", docId, "deleted", deleted));
    }

    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam String query,
                                      @RequestParam(required = false) String category,
                                      @RequestParam(defaultValue = "5") int topK,
                                      @RequestParam(defaultValue = "HYBRID") String mode) {
        KnowledgeBaseService.SearchMode searchMode;
        try {
            searchMode = KnowledgeBaseService.SearchMode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            searchMode = KnowledgeBaseService.SearchMode.HYBRID;
        }
        long start = System.currentTimeMillis();
        List<RetrievalResult> results = knowledgeBaseService.search(query, category, topK, searchMode);
        long elapsedMs = System.currentTimeMillis() - start;
        return Map.of(
                "query", query,
                "mode", searchMode.name(),
                "elapsedMs", elapsedMs,
                "count", results.size(),
                "results", results
        );
    }
}
