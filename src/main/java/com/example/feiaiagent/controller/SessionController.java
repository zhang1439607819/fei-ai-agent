package com.example.feiaiagent.controller;

import com.example.feiaiagent.memory.SessionStore;
import com.example.feiaiagent.memory.model.RunAuditRecord;
import com.example.feiaiagent.memory.model.SessionRecord;
import com.example.feiaiagent.memory.model.StoredMessage;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Multi-turn session management & execution audit API.
 */
@RestController
@RequestMapping("/sessions")
public class SessionController {

    private final SessionStore sessionStore;

    public SessionController(SessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }

    @GetMapping
    public List<SessionRecord> listSessions(@RequestParam(defaultValue = "30") int limit) {
        return sessionStore.listSessions(limit);
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<Map<String, Object>> getSessionDetail(@PathVariable String sessionId) {
        return sessionStore.findSession(sessionId)
                .map(session -> {
                    List<StoredMessage> messages = sessionStore.getMessages(sessionId);
                    List<RunAuditRecord> runs = sessionStore.listRuns(sessionId, 20);
                    return ResponseEntity.ok(Map.<String, Object>of(
                            "session", session,
                            "messages", messages,
                            "runs", runs
                    ));
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Map<String, Object>> deleteSession(@PathVariable String sessionId) {
        boolean deleted = sessionStore.deleteSession(sessionId);
        return ResponseEntity.ok(Map.of("sessionId", sessionId, "deleted", deleted));
    }
}
