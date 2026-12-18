package com.example.feiaiagent.agent;

import com.example.feiaiagent.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates active Agent runs:
 * - Enforces concurrency limits via bounded permits
 * - Supports cooperative cancellation across SSE disconnect and explicit cancel API
 * - Synchronizes cancellation flags via Redis (agent:cancel:{runId}) for multi-instance deployments
 */
@Slf4j
@Component
public class RunCoordinator {

    private static final String CANCEL_KEY_PREFIX = "agent:cancel:";
    private static final Duration CANCEL_TTL = Duration.ofMinutes(10);

    private final Semaphore concurrencyPermits;
    private final StringRedisTemplate redisTemplate;
    private final Map<String, CancelToken> activeRuns = new ConcurrentHashMap<>();

    public final class CancelToken {
        private final String runId;
        private final AtomicBoolean localCancelled = new AtomicBoolean(false);
        private final Runnable onCancelHook;

        CancelToken(String runId, Runnable onCancelHook) {
            this.runId = runId;
            this.onCancelHook = onCancelHook;
        }

        public String runId() {
            return runId;
        }

        public void cancel() {
            if (localCancelled.compareAndSet(false, true)) {
                markCancelledInRedis(runId);
                if (onCancelHook != null) {
                    try { onCancelHook.run(); } catch (Exception ignored) {}
                }
            }
        }

        public boolean isCancelled() {
            if (localCancelled.get()) return true;
            if (isCancelledInRedis(runId)) {
                localCancelled.set(true);
                return true;
            }
            return Thread.currentThread().isInterrupted();
        }
    }

    @Autowired
    public RunCoordinator(AgentProperties properties,
                          ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        int maxRuns = Math.max(2, properties.getOrchestrator().getMaxConcurrentRuns());
        this.concurrencyPermits = new Semaphore(maxRuns);
        this.redisTemplate = redisTemplateProvider.getIfAvailable();
    }

    /** Standalone constructor for unit tests. */
    public RunCoordinator(int maxConcurrentRuns) {
        this.concurrencyPermits = new Semaphore(Math.max(1, maxConcurrentRuns));
        this.redisTemplate = null;
    }

    public CancelToken tryAcquire(String runId) {
        if (!concurrencyPermits.tryAcquire()) {
            return null;
        }
        CancelToken token = new CancelToken(runId, null);
        activeRuns.put(runId, token);
        return token;
    }

    public boolean cancel(String runId) {
        if (runId == null || runId.isBlank()) return false;
        markCancelledInRedis(runId);
        CancelToken token = activeRuns.get(runId);
        if (token != null) {
            token.cancel();
            log.info("Cancelled active agent run: {}", runId);
            return true;
        }
        return false;
    }

    public void release(String runId) {
        if (runId == null) return;
        CancelToken removed = activeRuns.remove(runId);
        if (removed != null) {
            concurrencyPermits.release();
        }
    }

    public int activeCount() {
        return activeRuns.size();
    }

    private void markCancelledInRedis(String runId) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.opsForValue().set(CANCEL_KEY_PREFIX + runId, "1", CANCEL_TTL);
        } catch (Exception e) {
            log.debug("Redis cancel mark skipped ({})", e.getClass().getSimpleName());
        }
    }

    private boolean isCancelledInRedis(String runId) {
        if (redisTemplate == null) return false;
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(CANCEL_KEY_PREFIX + runId));
        } catch (Exception e) {
            return false;
        }
    }
}
