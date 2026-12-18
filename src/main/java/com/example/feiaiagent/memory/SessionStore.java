package com.example.feiaiagent.memory;

import com.example.feiaiagent.memory.model.RunAuditRecord;
import com.example.feiaiagent.memory.model.SessionRecord;
import com.example.feiaiagent.memory.model.StoredMessage;

import java.util.List;
import java.util.Optional;

public interface SessionStore {

    SessionRecord getOrCreateSession(String sessionId, String defaultTitle);

    Optional<SessionRecord> findSession(String sessionId);

    List<SessionRecord> listSessions(int limit);

    List<StoredMessage> getMessages(String sessionId);

    void appendMessage(String sessionId, String runId, String role, String content);

    void updateSummary(String sessionId, String rollingSummary, int summaryMessageCount);

    boolean deleteSession(String sessionId);

    void saveRunAudit(RunAuditRecord audit);

    List<RunAuditRecord> listRuns(String sessionId, int limit);
}
