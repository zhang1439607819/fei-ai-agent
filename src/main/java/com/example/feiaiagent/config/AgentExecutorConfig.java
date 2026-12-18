package com.example.feiaiagent.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated bounded thread pools for Agent execution loops and parallel tool calls.
 * Prevents starving the JVM common ForkJoinPool and enables graceful shutdown.
 */
@Slf4j
@Configuration
public class AgentExecutorConfig {

    private ThreadPoolExecutor agentExecutor;
    private ThreadPoolExecutor toolExecutor;

    @Bean(name = "agentTaskExecutor")
    public ExecutorService agentTaskExecutor(AgentProperties properties) {
        int maxRuns = Math.max(4, properties.getOrchestrator().getMaxConcurrentRuns());
        int core = Math.min(8, maxRuns);
        this.agentExecutor = new ThreadPoolExecutor(
                core,
                maxRuns,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(maxRuns * 2),
                namedThreadFactory("agent-run-"),
                new ThreadPoolExecutor.AbortPolicy()
        );
        return this.agentExecutor;
    }

    @Bean(name = "toolCallExecutor")
    public ExecutorService toolCallExecutor() {
        this.toolExecutor = new ThreadPoolExecutor(
                8,
                32,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(128),
                namedThreadFactory("agent-tool-"),
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
        return this.toolExecutor;
    }

    private static ThreadFactory namedThreadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    @PreDestroy
    public void shutdown() {
        shutdownPool("agentTaskExecutor", agentExecutor);
        shutdownPool("toolCallExecutor", toolExecutor);
    }

    private void shutdownPool(String name, ExecutorService pool) {
        if (pool == null) return;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("{} did not terminate gracefully, forcing shutdown", name);
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }
}
