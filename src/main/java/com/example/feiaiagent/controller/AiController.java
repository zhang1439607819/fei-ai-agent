package com.example.feiaiagent.controller;

import com.example.feiaiagent.agent.FeiManus;
import com.example.feiaiagent.agent.RunCoordinator;
import com.example.feiaiagent.config.AgentProperties;
import com.example.feiaiagent.memory.ContextCompactionService;
import com.example.feiaiagent.memory.SessionStore;
import com.example.feiaiagent.rag.KnowledgeBaseService;
import com.example.feiaiagent.tools.OptionalMcpTools;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * Primary Enterprise Agent API:
 * - Multi-turn SSE streaming with Plan-and-Execute, Parallel Tools, and Agentic RAG
 * - Real cooperative task cancellation (local + Redis cross-instance)
 * - Runtime capacity and capability diagnostics
 */
@RestController
@RequestMapping("/ai")
public class AiController {

    private final OptionalMcpTools optionalMcpTools;
    private final ChatModel dashscopeChatModel;
    private final AgentProperties properties;
    private final ExecutorService agentTaskExecutor;
    private final ExecutorService toolCallExecutor;
    private final RunCoordinator runCoordinator;
    private final SessionStore sessionStore;
    private final ContextCompactionService contextCompactionService;
    private final KnowledgeBaseService knowledgeBaseService;

    public AiController(OptionalMcpTools optionalMcpTools,
                        ChatModel dashscopeChatModel,
                        AgentProperties properties,
                        @Qualifier("agentTaskExecutor") ExecutorService agentTaskExecutor,
                        @Qualifier("toolCallExecutor") ExecutorService toolCallExecutor,
                        RunCoordinator runCoordinator,
                        SessionStore sessionStore,
                        ContextCompactionService contextCompactionService,
                        KnowledgeBaseService knowledgeBaseService) {
        this.optionalMcpTools = optionalMcpTools;
        this.dashscopeChatModel = dashscopeChatModel;
        this.properties = properties;
        this.agentTaskExecutor = agentTaskExecutor;
        this.toolCallExecutor = toolCallExecutor;
        this.runCoordinator = runCoordinator;
        this.sessionStore = sessionStore;
        this.contextCompactionService = contextCompactionService;
        this.knowledgeBaseService = knowledgeBaseService;
    }

    /**
     * Multi-turn streaming Agent endpoint (also aliased at /manus/chat for compatibility).
     */
    @GetMapping(value = {"/agent/chat", "/manus/chat"}, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatWithAgent(@RequestParam String message,
                                    @RequestParam(required = false) String sessionId) {
        String effectiveSessionId = (sessionId == null || sessionId.isBlank())
                ? UUID.randomUUID().toString()
                : sessionId.trim();

        FeiManus agent = new FeiManus(
                optionalMcpTools.getToolCallbacks(),
                dashscopeChatModel,
                properties,
                effectiveSessionId,
                agentTaskExecutor,
                toolCallExecutor,
                runCoordinator,
                sessionStore,
                contextCompactionService
        );
        return agent.runStream(message);
    }

    /**
     * Explicitly cancels a running Agent execution by runId (local + Redis cross-instance).
     */
    @PostMapping("/agent/cancel/{runId}")
    public ResponseEntity<Map<String, Object>> cancelRun(@PathVariable String runId) {
        boolean activeCancelled = runCoordinator.cancel(runId);
        return ResponseEntity.ok(Map.of(
                "runId", runId,
                "cancelled", true,
                "wasActiveLocally", activeCancelled
        ));
    }

    /**
     * Runtime diagnostics for concurrency, registered tools, and indexed knowledge chunks.
     */
    @GetMapping("/agent/status")
    public Map<String, Object> runtimeStatus() {
        return Map.of(
                "activeRuns", runCoordinator.activeCount(),
                "maxConcurrentRuns", properties.getOrchestrator().getMaxConcurrentRuns(),
                "registeredTools", optionalMcpTools.getToolCallbacks().length,
                "knowledgeDocuments", knowledgeBaseService.listDocuments().size(),
                "knowledgeChunks", knowledgeBaseService.totalChunkCount(),
                "planningEnabled", properties.getOrchestrator().isPlanningEnabled(),
                "parallelToolExecution", properties.getOrchestrator().isParallelToolExecution()
        );
    }
}
