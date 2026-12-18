package com.example.feiaiagent.memory;

import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.memory.model.RunAuditRecord;
import com.example.feiaiagent.memory.model.SessionRecord;
import com.example.feiaiagent.memory.model.StoredMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-tier Session Store implementing the Cache-Aside pattern:
 * - Hot Cache: Redis (JSON serialized session & message lists with TTL)
 * - Durable Store: PostgreSQL (agent_session, agent_message, agent_run)
 * - Resilient Fallback: Thread-safe in-memory store when DB/Redis are offline
 */
@Slf4j
@Repository
public class HybridSessionStore implements SessionStore {

    private static final String SESSION_CACHE_PREFIX = "agent:session:meta:";
    private static final String MESSAGES_CACHE_PREFIX = "agent:session:msgs:";

    private final AgentProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    private final Map<String, SessionRecord> memSessions = new ConcurrentHashMap<>();
    private final Map<String, List<StoredMessage>> memMessages = new ConcurrentHashMap<>();
    private final Map<String, List<RunAuditRecord>> memRuns = new ConcurrentHashMap<>();
    private final AtomicLong memMessageSeq = new AtomicLong(1);

    @Autowired
    public HybridSessionStore(AgentProperties properties,
                              ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
                              ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        this.redisTemplate = redisTemplateProvider.getIfAvailable();
        this.objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    /** Standalone constructor for unit tests without external DB/Redis. */
    public HybridSessionStore(AgentProperties properties) {
        this.properties = properties;
        this.jdbcTemplate = null;
        this.redisTemplate = null;
        this.objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    @Override
    public SessionRecord getOrCreateSession(String sessionId, String defaultTitle) {
        Optional<SessionRecord> existing = findSession(sessionId);
        if (existing.isPresent()) {
            return existing.get();
        }
        String title = abbreviateTitle(defaultTitle);
        Instant now = Instant.now();
        SessionRecord created = new SessionRecord(sessionId, title, "", 0, 0L, now, now);

        if (jdbcTemplate != null) {
            try {
                jdbcTemplate.update(
                        "INSERT INTO agent_session (session_id, title, rolling_summary, summary_message_count, total_tokens, created_at, updated_at) " +
                                "VALUES (?, ?, '', 0, 0, ?, ?) ON CONFLICT (session_id) DO NOTHING",
                        sessionId, title, Timestamp.from(now), Timestamp.from(now)
                );
            } catch (Exception e) {
                log.debug("PostgreSQL createSession degraded ({})", e.getClass().getSimpleName());
            }
        }
        memSessions.putIfAbsent(sessionId, created);
        cacheSession(created);
        return memSessions.getOrDefault(sessionId, created);
    }

    @Override
    public Optional<SessionRecord> findSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        // 1. Redis hot read
        SessionRecord cached = readCachedSession(sessionId);
        if (cached != null) return Optional.of(cached);

        // 2. PostgreSQL source of truth
        if (jdbcTemplate != null) {
            try {
                List<SessionRecord> rows = jdbcTemplate.query(
                        "SELECT session_id, title, rolling_summary, summary_message_count, total_tokens, created_at, updated_at " +
                                "FROM agent_session WHERE session_id = ?",
                        (rs, rowNum) -> new SessionRecord(
                                rs.getString("session_id"),
                                rs.getString("title"),
                                rs.getString("rolling_summary"),
                                rs.getInt("summary_message_count"),
                                rs.getLong("total_tokens"),
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getTimestamp("updated_at").toInstant()
                        ),
                        sessionId
                );
                if (!rows.isEmpty()) {
                    SessionRecord found = rows.get(0);
                    memSessions.put(sessionId, found);
                    cacheSession(found);
                    return Optional.of(found);
                }
            } catch (Exception e) {
                log.debug("PostgreSQL findSession degraded ({})", e.getClass().getSimpleName());
            }
        }

        // 3. In-memory fallback
        return Optional.ofNullable(memSessions.get(sessionId));
    }

    @Override
    public List<SessionRecord> listSessions(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        if (jdbcTemplate != null) {
            try {
                return jdbcTemplate.query(
                        "SELECT session_id, title, rolling_summary, summary_message_count, total_tokens, created_at, updated_at " +
                                "FROM agent_session ORDER BY updated_at DESC LIMIT ?",
                        (rs, rowNum) -> new SessionRecord(
                                rs.getString("session_id"),
                                rs.getString("title"),
                                rs.getString("rolling_summary"),
                                rs.getInt("summary_message_count"),
                                rs.getLong("total_tokens"),
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getTimestamp("updated_at").toInstant()
                        ),
                        safeLimit
                );
            } catch (Exception e) {
                log.debug("PostgreSQL listSessions degraded ({})", e.getClass().getSimpleName());
            }
        }
        return memSessions.values().stream()
                .sorted(Comparator.comparing(SessionRecord::updatedAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<StoredMessage> getMessages(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        // 1. Redis hot read
        List<StoredMessage> cached = readCachedMessages(sessionId);
        if (cached != null) return cached;

        // 2. PostgreSQL
        if (jdbcTemplate != null) {
            try {
                List<StoredMessage> rows = jdbcTemplate.query(
                        "SELECT id, session_id, run_id, role, content, estimated_tokens, created_at " +
                                "FROM agent_message WHERE session_id = ? ORDER BY id ASC",
                        (rs, rowNum) -> new StoredMessage(
                                rs.getLong("id"),
                                rs.getString("session_id"),
                                rs.getString("run_id"),
                                rs.getString("role"),
                                rs.getString("content"),
                                rs.getInt("estimated_tokens"),
                                rs.getTimestamp("created_at").toInstant()
                        ),
                        sessionId
                );
                cacheMessages(sessionId, rows);
                memMessages.put(sessionId, new CopyOnWriteArrayList<>(rows));
                return rows;
            } catch (Exception e) {
                log.debug("PostgreSQL getMessages degraded ({})", e.getClass().getSimpleName());
            }
        }
        return List.copyOf(memMessages.getOrDefault(sessionId, List.of()));
    }

    @Override
    public void appendMessage(String sessionId, String runId, String role, String content) {
        if (sessionId == null || sessionId.isBlank() || content == null) return;
        getOrCreateSession(sessionId, "user".equals(role) ? content : "新会话");
        int tokens = TokenEstimator.estimate(content);
        Instant now = Instant.now();

        long id = memMessageSeq.getAndIncrement();
        if (jdbcTemplate != null) {
            try {
                jdbcTemplate.update(
                        "INSERT INTO agent_message (session_id, run_id, role, content, estimated_tokens, created_at) " +
                                "VALUES (?, ?, ?, ?, ?, ?)",
                        sessionId, runId, role, content, tokens, Timestamp.from(now)
                );
                jdbcTemplate.update(
                        "UPDATE agent_session SET total_tokens = total_tokens + ?, updated_at = ? WHERE session_id = ?",
                        tokens, Timestamp.from(now), sessionId
                );
            } catch (Exception e) {
                log.debug("PostgreSQL appendMessage degraded ({})", e.getClass().getSimpleName());
            }
        }

        StoredMessage msg = new StoredMessage(id, sessionId, runId, role, content, tokens, now);
        memMessages.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(msg);
        memSessions.computeIfPresent(sessionId, (k, existing) -> new SessionRecord(
                existing.sessionId(),
                existing.title(),
                existing.rollingSummary(),
                existing.summaryMessageCount(),
                existing.totalTokens() + tokens,
                existing.createdAt(),
                now
        ));

        // Cache-Aside invalidation on write so next read stays consistent
        evictSessionCache(sessionId);
    }

    @Override
    public void updateSummary(String sessionId, String rollingSummary, int summaryMessageCount) {
        Instant now = Instant.now();
        String safeSummary = rollingSummary == null ? "" : rollingSummary;
        if (jdbcTemplate != null) {
            try {
                jdbcTemplate.update(
                        "UPDATE agent_session SET rolling_summary = ?, summary_message_count = ?, updated_at = ? WHERE session_id = ?",
                        safeSummary, summaryMessageCount, Timestamp.from(now), sessionId
                );
            } catch (Exception e) {
                log.debug("PostgreSQL updateSummary degraded ({})", e.getClass().getSimpleName());
            }
        }
        memSessions.computeIfPresent(sessionId, (k, existing) -> new SessionRecord(
                existing.sessionId(),
                existing.title(),
                safeSummary,
                summaryMessageCount,
                existing.totalTokens(),
                existing.createdAt(),
                now
        ));
        evictSessionCache(sessionId);
    }

    @Override
    public boolean deleteSession(String sessionId) {
        boolean existed = memSessions.remove(sessionId) != null;
        memMessages.remove(sessionId);
        memRuns.remove(sessionId);
        if (jdbcTemplate != null) {
            try {
                int updated = jdbcTemplate.update("DELETE FROM agent_session WHERE session_id = ?", sessionId);
                existed = existed || updated > 0;
            } catch (Exception e) {
                log.debug("PostgreSQL deleteSession degraded ({})", e.getClass().getSimpleName());
            }
        }
        evictSessionCache(sessionId);
        return existed;
    }

    @Override
    public void saveRunAudit(RunAuditRecord audit) {
        if (audit == null) return;
        getOrCreateSession(audit.sessionId(), audit.userPrompt());
        if (jdbcTemplate != null) {
            try {
                jdbcTemplate.update(
                        "INSERT INTO agent_run (run_id, session_id, user_prompt, status, plan_json, step_count, " +
                                "tool_call_count, saved_tokens, latency_ms, error_message, created_at, finished_at) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                                "ON CONFLICT (run_id) DO UPDATE SET status = EXCLUDED.status, plan_json = EXCLUDED.plan_json, " +
                                "step_count = EXCLUDED.step_count, tool_call_count = EXCLUDED.tool_call_count, " +
                                "saved_tokens = EXCLUDED.saved_tokens, latency_ms = EXCLUDED.latency_ms, " +
                                "error_message = EXCLUDED.error_message, finished_at = EXCLUDED.finished_at",
                        audit.runId(), audit.sessionId(), audit.userPrompt(), audit.status(), audit.planJson(),
                        audit.stepCount(), audit.toolCallCount(), audit.savedTokens(), audit.latencyMs(),
                        audit.errorMessage(), Timestamp.from(audit.createdAt()),
                        audit.finishedAt() == null ? null : Timestamp.from(audit.finishedAt())
                );
            } catch (Exception e) {
                log.debug("PostgreSQL saveRunAudit degraded ({})", e.getClass().getSimpleName());
            }
        }
        memRuns.computeIfAbsent(audit.sessionId(), k -> new CopyOnWriteArrayList<>()).add(audit);
    }

    @Override
    public List<RunAuditRecord> listRuns(String sessionId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        if (jdbcTemplate != null) {
            try {
                return jdbcTemplate.query(
                        "SELECT run_id, session_id, user_prompt, status, plan_json, step_count, tool_call_count, " +
                                "saved_tokens, latency_ms, error_message, created_at, finished_at " +
                                "FROM agent_run WHERE session_id = ? ORDER BY created_at DESC LIMIT ?",
                        (rs, rowNum) -> new RunAuditRecord(
                                rs.getString("run_id"),
                                rs.getString("session_id"),
                                rs.getString("user_prompt"),
                                rs.getString("status"),
                                rs.getString("plan_json"),
                                rs.getInt("step_count"),
                                rs.getInt("tool_call_count"),
                                rs.getInt("saved_tokens"),
                                rs.getLong("latency_ms"),
                                rs.getString("error_message"),
                                rs.getTimestamp("created_at").toInstant(),
                                rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant()
                        ),
                        sessionId, safeLimit
                );
            } catch (Exception e) {
                log.debug("PostgreSQL listRuns degraded ({})", e.getClass().getSimpleName());
            }
        }
        return memRuns.getOrDefault(sessionId, List.of()).stream()
                .sorted(Comparator.comparing(RunAuditRecord::createdAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    private Duration cacheTtl() {
        return Duration.ofMinutes(Math.max(1, properties.getMemory().getRedisTtlMinutes()));
    }

    private void cacheSession(SessionRecord session) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.opsForValue().set(
                    SESSION_CACHE_PREFIX + session.sessionId(),
                    objectMapper.writeValueAsString(session),
                    cacheTtl()
            );
        } catch (Exception e) {
            log.debug("Redis cacheSession skipped ({})", e.getClass().getSimpleName());
        }
    }

    private SessionRecord readCachedSession(String sessionId) {
        if (redisTemplate == null) return null;
        try {
            String raw = redisTemplate.opsForValue().get(SESSION_CACHE_PREFIX + sessionId);
            return raw == null ? null : objectMapper.readValue(raw, SessionRecord.class);
        } catch (Exception e) {
            return null;
        }
    }

    private void cacheMessages(String sessionId, List<StoredMessage> messages) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.opsForValue().set(
                    MESSAGES_CACHE_PREFIX + sessionId,
                    objectMapper.writeValueAsString(messages),
                    cacheTtl()
            );
        } catch (Exception e) {
            log.debug("Redis cacheMessages skipped ({})", e.getClass().getSimpleName());
        }
    }

    private List<StoredMessage> readCachedMessages(String sessionId) {
        if (redisTemplate == null) return null;
        try {
            String raw = redisTemplate.opsForValue().get(MESSAGES_CACHE_PREFIX + sessionId);
            return raw == null ? null : objectMapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private void evictSessionCache(String sessionId) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.delete(List.of(SESSION_CACHE_PREFIX + sessionId, MESSAGES_CACHE_PREFIX + sessionId));
        } catch (Exception e) {
            log.debug("Redis evict skipped ({})", e.getClass().getSimpleName());
        }
    }

    private String abbreviateTitle(String raw) {
        if (raw == null || raw.isBlank()) return "新会话";
        String clean = raw.replaceAll("\\s+", " ").trim();
        return clean.length() <= 36 ? clean : clean.substring(0, 36) + "…";
    }
}
