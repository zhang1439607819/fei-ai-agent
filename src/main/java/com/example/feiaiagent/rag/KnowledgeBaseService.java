package com.example.feiaiagent.rag;

import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.rag.model.KnowledgeChunk;
import com.example.feiaiagent.rag.model.KnowledgeDocument;
import com.example.feiaiagent.rag.model.RetrievalResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enterprise Knowledge Base & Hybrid Retrieval Service.
 *
 * Features:
 * 1. Heading-aware Markdown chunking + SHA-256 deduplication.
 * 2. PostgreSQL metadata/chunk persistence + pgvector/SimpleVectorStore dense index + Okapi BM25 sparse index.
 * 3. Hybrid Search (Vector + BM25) combined via Reciprocal Rank Fusion (RRF), with automatic degradation
 *    to BM25 if the embedding/vector store backend is unavailable.
 */
@Slf4j
@Service
public class KnowledgeBaseService {

    public enum SearchMode {
        HYBRID, VECTOR, BM25
    }

    private final AgentProperties properties;
    private final MarkdownChunker chunker;
    private final Bm25Index bm25Index;
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;
    private final ResourcePatternResolver resourceResolver;

    private final Map<String, KnowledgeDocument> documents = new ConcurrentHashMap<>();
    private final Map<String, String> hashToDocId = new ConcurrentHashMap<>();
    private final Map<String, List<KnowledgeChunk>> docChunks = new ConcurrentHashMap<>();

    @Autowired
    public KnowledgeBaseService(AgentProperties properties,
                                MarkdownChunker chunker,
                                Bm25Index bm25Index,
                                @Qualifier("knowledgeVectorStore") ObjectProvider<VectorStore> vectorStoreProvider,
                                ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
                                ObjectProvider<ResourcePatternResolver> resourceResolverProvider) {
        this.properties = properties;
        this.chunker = chunker;
        this.bm25Index = bm25Index;
        this.vectorStore = vectorStoreProvider.getIfAvailable();
        this.jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        this.resourceResolver = resourceResolverProvider.getIfAvailable();
    }

    /** Direct constructor for deterministic unit tests and offline benchmarks. */
    public KnowledgeBaseService(AgentProperties properties,
                                MarkdownChunker chunker,
                                Bm25Index bm25Index,
                                VectorStore vectorStore) {
        this.properties = properties;
        this.chunker = chunker;
        this.bm25Index = bm25Index;
        this.vectorStore = vectorStore;
        this.jdbcTemplate = null;
        this.resourceResolver = null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        CompletableFuture.runAsync(() -> {
            loadPersistedChunks();
            if (properties.getRag().isBootstrapEnabled()) {
                bootstrapClasspathDocuments();
            }
        });
    }

    public KnowledgeDocument ingestDocument(String title, String category, String content, String source) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("文档标题不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("文档内容不能为空");
        }
        String normalizedCategory = (category == null || category.isBlank()) ? "architecture" : category.trim().toLowerCase(Locale.ROOT);
        String normalizedSource = (source == null || source.isBlank()) ? "upload" : source.trim();
        String contentHash = chunker.sha256(content);

        // SHA-256 deduplication
        String existingDocId = hashToDocId.get(contentHash);
        if (existingDocId != null && documents.containsKey(existingDocId)) {
            log.info("Skipping duplicate document ingest: title={}, docId={}", title, existingDocId);
            return documents.get(existingDocId);
        }

        String docId = UUID.randomUUID().toString();
        List<KnowledgeChunk> chunks = chunker.chunk(
                docId,
                title.trim(),
                normalizedCategory,
                content,
                properties.getRag().getChunkSize(),
                properties.getRag().getChunkOverlap()
        );
        KnowledgeDocument doc = new KnowledgeDocument(
                docId,
                title.trim(),
                normalizedCategory,
                normalizedSource,
                contentHash,
                chunks.size(),
                content.length(),
                Instant.now()
        );

        documents.put(docId, doc);
        hashToDocId.put(contentHash, docId);
        docChunks.put(docId, chunks);
        bm25Index.addChunks(chunks);

        persistDocumentToPostgres(doc, chunks);
        indexChunksToVectorStore(chunks);

        log.info("Ingested knowledge document: title='{}', category={}, chunks={}", doc.title(), doc.category(), chunks.size());
        return doc;
    }

    public boolean deleteDocument(String docId) {
        KnowledgeDocument removed = documents.remove(docId);
        if (removed == null) return false;
        hashToDocId.remove(removed.contentHash());
        List<KnowledgeChunk> removedChunks = docChunks.remove(docId);
        bm25Index.removeByDocId(docId);
        deleteFromPostgres(docId);
        if (vectorStore != null && removedChunks != null && !removedChunks.isEmpty()) {
            try {
                vectorStore.delete(removedChunks.stream().map(KnowledgeChunk::chunkId).toList());
            } catch (Exception e) {
                log.warn("Failed to remove chunks from VectorStore for docId={}: {}", docId, e.getMessage());
            }
        }
        return true;
    }

    public List<KnowledgeDocument> listDocuments() {
        return documents.values().stream()
                .sorted(Comparator.comparing(KnowledgeDocument::createdAt).reversed())
                .toList();
    }

    public int totalChunkCount() {
        return bm25Index.size();
    }

    public List<RetrievalResult> search(String query, String category, Integer topKOverride, SearchMode mode) {
        if (query == null || query.isBlank()) return List.of();
        int topK = (topKOverride != null && topKOverride > 0) ? Math.min(topKOverride, 20) : properties.getRag().getTopK();
        int recallDepth = Math.max(topK * 3, 12);
        SearchMode effectiveMode = mode == null ? SearchMode.HYBRID : mode;

        List<KnowledgeChunk> bm25Ranked = List.of();
        List<KnowledgeChunk> vectorRanked = List.of();

        if (effectiveMode == SearchMode.HYBRID || effectiveMode == SearchMode.BM25) {
            bm25Ranked = bm25Index.search(query, category, recallDepth).stream()
                    .map(Bm25Index.ScoredChunk::chunk)
                    .toList();
        }
        if (effectiveMode == SearchMode.HYBRID || effectiveMode == SearchMode.VECTOR) {
            vectorRanked = searchVectorChannel(query, category, recallDepth);
        }

        if (effectiveMode == SearchMode.BM25) {
            return RrfFusion.fuse(List.of(), bm25Ranked, properties.getRag().getRrfK(), 0.0, 1.0, topK);
        }
        if (effectiveMode == SearchMode.VECTOR) {
            return RrfFusion.fuse(vectorRanked, List.of(), properties.getRag().getRrfK(), 1.0, 0.0, topK);
        }
        // HYBRID with graceful degradation: if vector channel failed/empty, BM25 still returns ranked citations.
        return RrfFusion.fuse(
                vectorRanked,
                bm25Ranked,
                properties.getRag().getRrfK(),
                properties.getRag().getVectorWeight(),
                properties.getRag().getBm25Weight(),
                topK
        );
    }

    private List<KnowledgeChunk> searchVectorChannel(String query, String category, int recallDepth) {
        if (vectorStore == null) return List.of();
        try {
            SearchRequest.Builder builder = SearchRequest.builder()
                    .query(query)
                    .topK(recallDepth);
            if (category != null && !category.isBlank() && !"all".equalsIgnoreCase(category)) {
                Filter.Expression filter = new FilterExpressionBuilder()
                        .eq("category", category.trim().toLowerCase(Locale.ROOT))
                        .build();
                builder.filterExpression(filter);
            }
            List<Document> hits = vectorStore.similaritySearch(builder.build());
            if (hits == null || hits.isEmpty()) return List.of();

            List<KnowledgeChunk> chunks = new ArrayList<>(hits.size());
            for (Document doc : hits) {
                Map<String, Object> meta = doc.getMetadata();
                String chunkId = String.valueOf(meta.getOrDefault("chunkId", doc.getId()));
                Optional<KnowledgeChunk> indexed = bm25Index.findChunk(chunkId);
                if (indexed.isPresent()) {
                    chunks.add(indexed.get());
                } else {
                    chunks.add(new KnowledgeChunk(
                            chunkId,
                            String.valueOf(meta.getOrDefault("docId", "")),
                            String.valueOf(meta.getOrDefault("docTitle", "知识库文档")),
                            String.valueOf(meta.getOrDefault("category", "general")),
                            ((Number) meta.getOrDefault("chunkIndex", 0)).intValue(),
                            String.valueOf(meta.getOrDefault("sectionTitle", "")),
                            doc.getText() == null ? "" : doc.getText()
                    ));
                }
            }
            return chunks;
        } catch (Exception e) {
            log.warn("Vector retrieval degraded to BM25 ({}): {}", e.getClass().getSimpleName(), e.getMessage());
            return List.of();
        }
    }

    private void indexChunksToVectorStore(List<KnowledgeChunk> chunks) {
        if (vectorStore == null || chunks.isEmpty()) return;
        try {
            List<Document> springDocs = chunks.stream()
                    .map(c -> new Document(
                            UUID.nameUUIDFromBytes(c.chunkId().getBytes(StandardCharsets.UTF_8)).toString(),
                            c.citationLabel() + "\n" + c.content(),
                            Map.of(
                                    "chunkId", c.chunkId(),
                                    "docId", c.docId(),
                                    "docTitle", c.docTitle(),
                                    "category", c.category(),
                                    "chunkIndex", c.chunkIndex(),
                                    "sectionTitle", c.sectionTitle()
                            )
                    ))
                    .toList();
            vectorStore.add(springDocs);
        } catch (Exception e) {
            log.warn("VectorStore indexing failed ({}); BM25 index remains fully functional", e.getMessage());
        }
    }

    private void bootstrapClasspathDocuments() {
        if (resourceResolver == null) return;
        try {
            Resource[] resources = resourceResolver.getResources("classpath:knowledge/*.md");
            for (Resource resource : resources) {
                String filename = resource.getFilename();
                if (filename == null) continue;
                String title = filename.replaceAll("\\.md$", "");
                String category = inferCategory(title);
                String content = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                ingestDocument(title, category, content, "builtin:" + filename);
            }
        } catch (Exception e) {
            log.warn("Failed to bootstrap built-in knowledge documents: {}", e.getMessage());
        }
    }

    private String inferCategory(String title) {
        if (title.contains("Agent") || title.contains("检索")) return "ai-agent";
        if (title.contains("部署") || title.contains("运维") || title.contains("SSE")) return "devops";
        return "architecture";
    }

    private void loadPersistedChunks() {
        if (jdbcTemplate == null) return;
        try {
            List<KnowledgeDocument> loadedDocs = jdbcTemplate.query(
                    "SELECT doc_id, title, category, source, content_hash, chunk_count, char_count, created_at FROM kb_document",
                    (rs, rowNum) -> new KnowledgeDocument(
                            rs.getString("doc_id"),
                            rs.getString("title"),
                            rs.getString("category"),
                            rs.getString("source"),
                            rs.getString("content_hash"),
                            rs.getInt("chunk_count"),
                            rs.getInt("char_count"),
                            rs.getTimestamp("created_at").toInstant()
                    )
            );
            for (KnowledgeDocument doc : loadedDocs) {
                documents.put(doc.docId(), doc);
                hashToDocId.put(doc.contentHash(), doc.docId());
                List<KnowledgeChunk> chunks = jdbcTemplate.query(
                        "SELECT chunk_id, doc_id, chunk_index, section_title, content FROM kb_chunk WHERE doc_id = ? ORDER BY chunk_index",
                        (rs, rowNum) -> new KnowledgeChunk(
                                rs.getString("chunk_id"),
                                rs.getString("doc_id"),
                                doc.title(),
                                doc.category(),
                                rs.getInt("chunk_index"),
                                rs.getString("section_title"),
                                rs.getString("content")
                        ),
                        doc.docId()
                );
                docChunks.put(doc.docId(), chunks);
                bm25Index.addChunks(chunks);
            }
            if (!loadedDocs.isEmpty()) {
                log.info("Loaded {} persisted knowledge documents ({} chunks) from PostgreSQL", loadedDocs.size(), bm25Index.size());
            }
        } catch (Exception e) {
            log.debug("Skipping PostgreSQL knowledge reload ({})", e.getClass().getSimpleName());
        }
    }

    private void persistDocumentToPostgres(KnowledgeDocument doc, List<KnowledgeChunk> chunks) {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.update(
                    "INSERT INTO kb_document (doc_id, title, category, source, content_hash, chunk_count, char_count, created_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (content_hash) DO NOTHING",
                    doc.docId(), doc.title(), doc.category(), doc.source(), doc.contentHash(),
                    doc.chunkCount(), doc.charCount(), Timestamp.from(doc.createdAt())
            );
            for (KnowledgeChunk chunk : chunks) {
                jdbcTemplate.update(
                        "INSERT INTO kb_chunk (chunk_id, doc_id, chunk_index, section_title, content) " +
                                "VALUES (?, ?, ?, ?, ?) ON CONFLICT (chunk_id) DO NOTHING",
                        chunk.chunkId(), chunk.docId(), chunk.chunkIndex(), chunk.sectionTitle(), chunk.content()
                );
            }
        } catch (Exception e) {
            log.debug("PostgreSQL knowledge persist skipped ({})", e.getClass().getSimpleName());
        }
    }

    private void deleteFromPostgres(String docId) {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.update("DELETE FROM kb_document WHERE doc_id = ?", docId);
        } catch (Exception e) {
            log.debug("PostgreSQL knowledge delete skipped ({})", e.getClass().getSimpleName());
        }
    }
}
