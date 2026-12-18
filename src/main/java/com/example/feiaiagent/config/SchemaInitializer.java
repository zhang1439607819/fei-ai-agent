package com.example.feiaiagent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * Ensures PostgreSQL tables and pgvector extension exist on startup.
 * Degrades cleanly if no DataSource is reachable (e.g. lightweight local runs).
 */
@Slf4j
@Component
public class SchemaInitializer {

    private final ObjectProvider<DataSource> dataSourceProvider;

    public SchemaInitializer(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSourceProvider = dataSourceProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            log.info("No DataSource configured; running with in-memory fallback storage");
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            if (!product.toLowerCase().contains("postgres")) {
                log.info("Skipping PostgreSQL schema init for database: {}", product);
                return;
            }
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource("sql/schema.sql"));
            populator.setContinueOnError(true);
            populator.execute(dataSource);
            log.info("PostgreSQL schema initialized successfully");
        } catch (Exception e) {
            log.warn("PostgreSQL unavailable during schema init ({}); storage services will degrade gracefully",
                    e.getClass().getSimpleName());
        }
    }
}
