package com.example.feiaiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Centralized strongly-typed configuration for the Agent orchestration,
 * context engineering, and hybrid RAG subsystems.
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "agent")
public class AgentProperties {

    private Orchestrator orchestrator = new Orchestrator();
    private Memory memory = new Memory();
    private Rag rag = new Rag();

    @Data
    public static class Orchestrator {
        private int maxSteps = 15;
        private boolean planningEnabled = true;
        private boolean parallelToolExecution = true;
        private int toolTimeoutSeconds = 15;
        private int maxConcurrentRuns = 16;
        private int loopRepeatThreshold = 2;
    }

    @Data
    public static class Memory {
        private int windowSize = 10;
        private int maxContextTokens = 6000;
        private int maxToolOutputChars = 2500;
        private int redisTtlMinutes = 60;
    }

    @Data
    public static class Rag {
        private boolean bootstrapEnabled = true;
        private String vectorStore = "memory";
        private int chunkSize = 500;
        private int chunkOverlap = 80;
        private int topK = 5;
        private int rrfK = 60;
        private double vectorWeight = 1.0;
        private double bm25Weight = 1.0;
    }
}
