package com.example.feiaiagent.rag;

import com.example.feiaiagent.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;

import static org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgDistanceType.COSINE_DISTANCE;
import static org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgIndexType.HNSW;

/**
 * Configures the dense VectorStore backend:
 * - Uses PostgreSQL pgvector (HNSW + COSINE_DISTANCE) when configured and reachable.
 * - Gracefully degrades to SimpleVectorStore when running without PostgreSQL.
 */
@Slf4j
@Configuration
public class KnowledgeVectorStoreConfig {

    @Bean(name = "knowledgeVectorStore")
    public VectorStore knowledgeVectorStore(AgentProperties properties,
                                            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
                                            ObjectProvider<DataSource> dataSourceProvider,
                                            ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        if (embeddingModel == null) {
            log.warn("EmbeddingModel not configured; VectorStore disabled (BM25 retrieval remains active)");
            return null;
        }

        String mode = properties.getRag().getVectorStore();
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        DataSource dataSource = dataSourceProvider.getIfAvailable();

        if ("pgvector".equalsIgnoreCase(mode) && jdbcTemplate != null && isPostgresReachable(dataSource)) {
            try {
                PgVectorStore pgVectorStore = PgVectorStore.builder(jdbcTemplate, embeddingModel)
                        .dimensions(1536)
                        .distanceType(COSINE_DISTANCE)
                        .indexType(HNSW)
                        .initializeSchema(true)
                        .schemaName("public")
                        .vectorTableName("vector_store")
                        .maxDocumentBatchSize(10000)
                        .build();
                log.info("Initialized PgVectorStore (HNSW, COSINE_DISTANCE, 1536 dims)");
                return pgVectorStore;
            } catch (Exception e) {
                log.warn("PgVectorStore initialization failed ({}); falling back to SimpleVectorStore",
                        e.getMessage());
            }
        }

        log.info("Initialized in-memory SimpleVectorStore (mode={})", mode);
        return SimpleVectorStore.builder(embeddingModel).build();
    }

    private boolean isPostgresReachable(DataSource dataSource) {
        if (dataSource == null) return false;
        try (Connection connection = dataSource.getConnection()) {
            return connection.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres");
        } catch (Exception e) {
            log.warn("PostgreSQL unreachable for pgvector ({}); using SimpleVectorStore", e.getClass().getSimpleName());
            return false;
        }
    }
}
